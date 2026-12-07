package tech.wetech.admin3.controller;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.ocrApi.service.ChunkedUploadService;
import tech.wetech.admin3.ocrApi.service.StatementImportService;
import tech.wetech.admin3.ocrApi.service.StatementImportTaskService;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import java.io.IOException;
import java.util.Base64;
import java.util.Map;

/**
 * 银行流水文件上传导入接口。
 *
 * <p>支持 PDF、Excel(.xlsx) 与图片（jpg/jpeg/png/bmp/tif/tiff）：
 * PDF 自动判断原生文本层还是扫描件（扫描件先走百度 OCR）；
 * 图片统一转成单页 PDF 后走 OCR；
 * Excel 自动识别表头行与列名，最终统一走同一套校验与入库逻辑。
 *
 * <p>两种上传方式（解析、校验、入库完全一致）：
 * <ul>
 *   <li>multipart/form-data（{@code /import}）：Web 端与域名直连用；</li>
 *   <li>二进制 body（{@code /import-binary} + 轮询 {@code /import-tasks/{id}}）：
 *       小程序云开发 AnyService 用。callContainer 的 JSON 文本上限仅 100KiB，
 *       二进制（ArrayBuffer）上限 20MiB，且单次调用超时上限 15 秒，
 *       所以这里收下文件后立即返回 taskId，由客户端轮询结果，避免 OCR 超过 15 秒。</li>
 * </ul>
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/bank-statements")
public class BankStatementImportController {

  private final StatementImportService statementImportService;
  private final StatementImportTaskService statementImportTaskService;
  private final ChunkedUploadService chunkedUploadService;

  public BankStatementImportController(StatementImportService statementImportService,
                                       StatementImportTaskService statementImportTaskService,
                                       ChunkedUploadService chunkedUploadService) {
    this.statementImportService = statementImportService;
    this.statementImportTaskService = statementImportTaskService;
    this.chunkedUploadService = chunkedUploadService;
  }

  /**
   * 上传流水文件（PDF / Excel / 图片）并解析入库。
   *
   * @param file     银行流水 PDF、Excel(.xlsx) 或图片（jpg/jpeg/png/bmp/tif/tiff）
   * @param bankCode 可选，银行编码（ICBC/PSBC/GXRCB/ABCHX/CCB/BOC/GLGMCZYH/GLYH/GBB/LZYH/CMBC/CIB/CEB/CMB/PAB/WECHAT），不传则自动识别
   * @param forceOcr 可选，仅对扫描件/图片有效（绕过 OCR 结果缓存重跑）；原生文本 PDF 永不调用 OCR
   * @param password 可选，加密 PDF 的打开密码；不传且文件已加密时返回「请输入打开密码」，密码错误时返回「密码错误」
   */
  @PostMapping(path = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<StatementImportService.ImportResult> importStatement(
    @RequestParam("file") MultipartFile file,
    @RequestParam(value = "bankCode", required = false) String bankCode,
    @RequestParam(value = "forceOcr", defaultValue = "false") boolean forceOcr,
    @RequestParam(value = "password", required = false) String password) throws IOException {
    return ResponseEntity.ok(statementImportService.importStatement(file, bankCode, forceOcr, password));
  }

  /**
   * 二进制上传（小程序云开发 AnyService 通道）。
   *
   * <p>请求体为文件原始字节（application/octet-stream），元信息走 query：
   * fileName（必填，含扩展名，决定解析器）、bankCode、forceOcr、password。
   * 上传大小上限 50MiB（与 multipart 一致），超出直接返回业务错误。
   *
   * <p>立即返回 202 + taskId，实际解析在后台线程执行；客户端轮询
   * {@code GET /bank-statements/import-tasks/{taskId}} 获取结果。
   */
  @PostMapping(path = "/import-binary", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  public ResponseEntity<Map<String, String>> importBinary(
    @RequestParam("fileName") String fileName,
    @RequestParam(value = "bankCode", required = false) String bankCode,
    @RequestParam(value = "forceOcr", defaultValue = "false") boolean forceOcr,
    @RequestParam(value = "password", required = false) String password,
    @RequestBody byte[] body) {
    String taskId = statementImportTaskService.submit(body, fileName, bankCode, forceOcr, password,
      currentUser());
    return ResponseEntity.status(HttpStatus.ACCEPTED)
      .body(Map.of("taskId", taskId, "status", "PENDING"));
  }

  /** 查询异步导入任务：PENDING / RUNNING / DONE（带 result）/ FAILED（带 message） */
  @GetMapping("/import-tasks/{taskId}")
  public ResponseEntity<StatementImportTaskService.TaskView> importTask(@PathVariable("taskId") String taskId) {
    StatementImportTaskService.TaskView view = statementImportTaskService.get(taskId);
    if (view == null) {
      return ResponseEntity.notFound().build();
    }
    return ResponseEntity.ok(view);
  }

  /**
   * 云存储中转导入（体验版兜底）。
   *
   * <p>客户端先把文件上传到微信云存储，再把临时直链（https + 腾讯云域名）交给服务端下载后解析。
   * 适用于 callContainer 二进制上传在真机受限/超时的场景；JSON 请求体很小，不受 100KiB 限制影响。
   */
  @PostMapping(path = "/import-url", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, String>> importUrl(@RequestBody ImportUrlRequest request) {
    String taskId = statementImportTaskService.submitUrl(request.url(), request.fileName(),
      request.bankCode(), Boolean.TRUE.equals(request.forceOcr()), request.password(), currentUser());
    return ResponseEntity.status(HttpStatus.ACCEPTED)
      .body(Map.of("taskId", taskId, "status", "PENDING"));
  }

  /** 云存储中转请求体 */
  public record ImportUrlRequest(String url, String fileName, String bankCode,
                                 Boolean forceOcr, String password) {
  }

  /**
   * 分片上传 - 初始化。
   *
   * <p>移动网络下单次 callContainer 请求容易受 15 秒超时限制，客户端把文件切成
   * 512KB 左右的片逐片上传，这里先登记文件名、总分片数与总大小。
   */
  @PostMapping(path = "/import-chunk/init", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> initChunk(@RequestBody ChunkInitRequest request) {
    if (request.fileName() == null || request.totalChunks() == null || request.totalSize() == null) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "fileName、totalChunks、totalSize 不能为空");
    }
    String uploadId = chunkedUploadService.init(request.fileName(), request.totalChunks(),
      request.totalSize(), request.bankCode(), Boolean.TRUE.equals(request.forceOcr()), request.password());
    return ResponseEntity.ok(Map.of("uploadId", uploadId, "totalChunks", request.totalChunks()));
  }

  /**
   * 分片上传 - 写入第 index 片（0 开始）。
   *
   * <p>请求体是 JSON（base64 后的分片），便于小程序 / 网页端统一走普通 HTTP 接口。
   * 分片原始大小 1MB，base64 后单请求约 1.4MB，未触及 multipart 限制，也在 wx.request
   * 与 Tomcat JSON 请求的常规上限内。同一片重复上传会覆盖，客户端可安全重试。
   */
  @PostMapping(path = "/import-chunk/{uploadId}/{index}", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> putChunk(@PathVariable("uploadId") String uploadId,
                                                      @PathVariable("index") int index,
                                                      @RequestBody ChunkAppendRequest request) {
    if (request.data() == null || request.data().isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "第 " + (index + 1) + " 片内容为空");
    }
    byte[] data;
    try {
      data = Base64.getDecoder().decode(request.data());
    } catch (IllegalArgumentException e) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "第 " + (index + 1) + " 片 base64 解码失败");
    }
    int received = chunkedUploadService.put(uploadId, index, data);
    return ResponseEntity.ok(Map.of("received", received));
  }

  /** 分片上传 - 合并并提交解析任务，返回 taskId（客户端随后轮询 tasks 接口） */
  @PostMapping(path = "/import-chunk/{uploadId}/complete")
  public ResponseEntity<Map<String, String>> completeChunk(@PathVariable("uploadId") String uploadId) {
    ChunkedUploadService.Completed completed = chunkedUploadService.complete(uploadId);
    String taskId = statementImportTaskService.submit(completed.bytes(), completed.fileName(),
      completed.bankCode(), completed.forceOcr(), completed.password(), currentUser());
    return ResponseEntity.status(HttpStatus.ACCEPTED)
      .body(Map.of("taskId", taskId, "status", "PENDING"));
  }

  /** 分片上传初始化请求体 */
  public record ChunkInitRequest(String fileName, Integer totalChunks, Long totalSize,
                                 String bankCode, Boolean forceOcr, String password) {
  }

  /** 分片上传请求体：data 为分片原始字节的 base64（1MB 原文 ≈ 1.4MB JSON） */
  public record ChunkAppendRequest(String data) {
  }

  /**
   * 取当前登录用户（请求线程内）。
   *
   * <p>异步导入任务跑在线程池里，ThreadLocal 不会自动传递，所以必须在 controller
   * 线程里取出再交给任务，由任务线程重新绑定。
   */
  private static UserinfoDTO currentUser() {
    return (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
  }
}
