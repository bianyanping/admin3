package tech.wetech.admin3.ocrApi.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.PasswordRequiredException;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.ocrApi.service.StatementImportService.ImportResult;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 流水导入的异步任务。
 *
 * <p>为什么需要异步：小程序云开发 AnyService 的 callContainer 超时上限为 15 秒，
 * 而扫描件 OCR 可能远超 15 秒。因此二进制上传接口只负责把文件收下并提交任务，
 * 立即返回 taskId；客户端再轮询任务结果（JSON 很小，不受 100KiB 文本限制）。
 *
 * <p>任务只在内存中保存，适用于单实例部署；实例重启后未完成的任务会丢失（客户端提示重试）。
 */
@Service
public class StatementImportTaskService {

  private static final Logger log = LoggerFactory.getLogger(StatementImportTaskService.class);

  /** 与 multipart max-file-size 保持一致 */
  private static final int MAX_BYTES = 50 * 1024 * 1024;
  /** 已完成任务保留时长（便于客户端短暂断线后仍可查询） */
  private static final long KEEP_MINUTES = 30;

  public enum Status {
    PENDING, RUNNING, DONE, FAILED
  }

  /** 对外返回的任务视图；result 仅 DONE 时非空，message 仅 FAILED 时非空，code 为失败时的稳定错误码 */
  public record TaskView(String taskId, String status, String code, ImportResult result,
                         String message) {
  }

  private static final class Task {
    private final String fileName;
    private final String bankCode;
    private final boolean forceOcr;
    private final String password;
    private final String sourceUrl;
    /** 提交任务的登录用户：异步线程没有请求上下文，必须在任务里显式携带 */
    private final UserinfoDTO userInfo;
    private volatile byte[] bytes;
    private volatile Status status = Status.PENDING;
    private volatile ImportResult result;
    private volatile String message;
    /** 失败错误码：PASSWORD_REQUIRED / PASSWORD_INVALID / IMPORT_FAILED；前端优先按它分流 */
    private volatile String code;
    private volatile LocalDateTime finishedAt;

    private Task(byte[] bytes, String sourceUrl, String fileName, String bankCode, boolean forceOcr,
                 String password, UserinfoDTO userInfo) {
      this.bytes = bytes;
      this.sourceUrl = sourceUrl;
      this.fileName = fileName;
      this.bankCode = bankCode;
      this.forceOcr = forceOcr;
      this.password = password;
      this.userInfo = userInfo;
    }
  }

  private final StatementImportService importService;
  private final Map<String, Task> tasks = new ConcurrentHashMap<>();
  /**
   * 解析任务线程池：大小由 {@code admin3.import.task-pool-size} 配置，默认 3。
   *
   * <p>4 核 4G 场景取「核数 - 1」：留 1 个核给 Tomcat/GC，避免解析与请求处理互相抢核；
   * 每个任务会持有一份文件字节（≤50MB）以及 PDFBox 渲染/OCR 的临时缓冲，
   * 并发再高会显著抬高峰值内存，4G 机器不适合按吞吐量盲目放大。
   */
  private final ExecutorService executor;

  public StatementImportTaskService(StatementImportService importService,
                                    @Value("${admin3.import.task-pool-size:3}") int taskPoolSize) {
    this.importService = importService;
    int poolSize = Math.max(1, taskPoolSize);
    this.executor = Executors.newFixedThreadPool(poolSize, runnable -> {
      Thread thread = new Thread(runnable, "statement-import");
      thread.setDaemon(true);
      return thread;
    });
    log.info("流水解析任务线程池初始化 size={}", poolSize);
  }

  /**
   * 提交导入任务（立即返回 taskId）。
   *
   * @throws BusinessException 文件为空或超过 50MB 时同步抛出，避免创建一个注定失败的任务
   */
  public String submit(byte[] bytes, String fileName, String bankCode, boolean forceOcr,
                       String password, UserinfoDTO userInfo) {
    if (bytes == null || bytes.length == 0) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "上传文件为空");
    }
    if (bytes.length > MAX_BYTES) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "单个文件不能超过 50MB，请压缩或拆分后再上传");
    }
    sweepFinishedTasks();

    String taskId = UUID.randomUUID().toString().replace("-", "");
    Task task = new Task(bytes, null, fileName, bankCode, forceOcr, password, userInfo);
    tasks.put(taskId, task);
    executor.submit(() -> run(taskId, task));
    return taskId;
  }

  /**
   * 提交“先下载再导入”的任务（小程序云存储中转）。
   *
   * <p>体验版下 callContainer 的二进制请求体/超时可能受限，客户端可先把文件上传到
   * 微信云存储，再把临时直链交给服务端下载。只允许 https + 腾讯云存储域名，避免 SSRF。
   */
  public String submitUrl(String url, String fileName, String bankCode, boolean forceOcr,
                          String password, UserinfoDTO userInfo) {
    if (url == null || url.isBlank()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "文件地址为空");
    }
    if (!url.startsWith("https://")) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "文件地址必须是 https");
    }
    String host = url.toLowerCase(Locale.ROOT);
    // 微信云存储临时直链的域名随环境/版本不同：腾讯云 COS、云开发存储、静态托管 CDN 都出现过
    if (!(host.contains(".tcb.qcloud.la") || host.contains(".myqcloud.com")
      || host.contains(".qcloud.com") || host.contains(".tencent-cloud.com")
      || host.contains(".tcloudbaseapp.com") || host.contains(".cloudbaseapp.com"))) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "仅支持微信云存储/腾讯云存储的临时文件地址");
    }
    sweepFinishedTasks();

    String taskId = UUID.randomUUID().toString().replace("-", "");
    Task task = new Task(null, url, fileName, bankCode, forceOcr, password, userInfo);
    tasks.put(taskId, task);
    executor.submit(() -> run(taskId, task));
    return taskId;
  }

  /** 查询任务；未知或已过期返回 null */
  public TaskView get(String taskId) {
    Task task = tasks.get(taskId);
    if (task == null) {
      return null;
    }
    return new TaskView(taskId, task.status.name(), task.code, task.result, task.message);
  }

  private void run(String taskId, Task task) {
    task.status = Status.RUNNING;
    // 异步线程没有请求上下文（ThreadLocal 不跨线程），这里显式绑定提交者的用户信息，
    // 否则入库时的 org/createUser、存储归档会取到 null 并抛 NPE。
    if (task.userInfo != null) {
      SessionItemHolder.setItem(Constants.SESSION_CURRENT_USER, task.userInfo);
    }
    log.info("异步导入开始 taskId={} 提交用户={}", taskId,
      task.userInfo == null ? "<匿名>" : task.userInfo.username());
    try {
      byte[] bytes = task.bytes != null ? task.bytes : download(task.sourceUrl);
      if (bytes.length == 0) {
        throw new BusinessException(CommonResultStatus.PARAM_ERROR, "上传文件为空");
      }
      if (bytes.length > MAX_BYTES) {
        throw new BusinessException(CommonResultStatus.PARAM_ERROR,
          "单个文件不能超过 50MB，请压缩或拆分后再上传");
      }
      ImportResult result = importService.importStatement(
        new InMemoryMultipartFile("file", task.fileName, contentTypeOf(task.fileName), bytes),
        task.bankCode, task.forceOcr, task.password);
      task.result = result;
      task.status = Status.DONE;
      log.info("异步导入完成 taskId={} 笔数={} 户名={}", taskId,
        result.transactionCount(), result.accountHolder());
    } catch (BusinessException e) {
      task.message = e.getMessage();
      // 加密 PDF 用稳定错误码返回，前端据此弹密码层并带密码重传（不依赖文案匹配）
      if (e instanceof PasswordRequiredException passwordException) {
        task.code = passwordException.isInvalidPassword() ? "PASSWORD_INVALID" : "PASSWORD_REQUIRED";
      } else {
        task.code = "IMPORT_FAILED";
      }
      task.status = Status.FAILED;
      log.warn("异步导入失败 taskId={} code={} 原因={}", taskId, task.code, e.getMessage());
    } catch (Exception e) {
      task.message = "导入失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
      task.code = "IMPORT_FAILED";
      task.status = Status.FAILED;
      log.error("异步导入异常 taskId={}", taskId, e);
    } finally {
      // 及时释放 50MB 级字节数组
      task.bytes = null;
      task.finishedAt = LocalDateTime.now();
      // 线程池复用线程，必须清理用户上下文，避免身份串到下一个任务
      SessionItemHolder.clear();
    }
  }

  /** 下载云存储临时文件（边读边校验大小，避免恶意大文件占满内存） */
  private static byte[] download(String url) throws IOException, InterruptedException {
    HttpClient client = HttpClient.newBuilder()
      .followRedirects(HttpClient.Redirect.NORMAL)
      .connectTimeout(Duration.ofSeconds(10))
      .build();
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
      .timeout(Duration.ofSeconds(90))
      .GET()
      .build();
    HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() >= 400) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "云存储文件下载失败（HTTP " + response.statusCode() + "），请重新上传");
    }
    try (InputStream in = response.body(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] buffer = new byte[8192];
      long total = 0;
      int read;
      while ((read = in.read(buffer)) > 0) {
        total += read;
        if (total > MAX_BYTES) {
          throw new BusinessException(CommonResultStatus.PARAM_ERROR,
            "单个文件不能超过 50MB，请压缩或拆分后再上传");
        }
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  /** 清理超过保留时长的已完成任务，避免内存无限增长 */
  private void sweepFinishedTasks() {
    LocalDateTime deadline = LocalDateTime.now().minusMinutes(KEEP_MINUTES);
    tasks.entrySet().removeIf(entry -> {
      Task task = entry.getValue();
      return task.finishedAt != null && task.finishedAt.isBefore(deadline);
    });
  }

  private static String contentTypeOf(String fileName) {
    String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
    if (name.endsWith(".pdf")) {
      return "application/pdf";
    }
    if (name.endsWith(".xlsx")) {
      return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    }
    if (name.endsWith(".xls")) {
      return "application/vnd.ms-excel";
    }
    if (name.endsWith(".csv")) {
      return "text/csv";
    }
    if (name.endsWith(".png")) {
      return "image/png";
    }
    if (name.endsWith(".bmp")) {
      return "image/bmp";
    }
    if (name.endsWith(".tif") || name.endsWith(".tiff")) {
      return "image/tiff";
    }
    return "image/jpeg";
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
    try {
      executor.awaitTermination(3, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
