package tech.wetech.admin3.ocrApi.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 分片上传（小程序云通道用）。
 *
 * <p>背景：体验版里 callContainer 对二进制（ArrayBuffer）请求体在发请求前就被 SDK 拒绝
 * （错误对象为空，无 errMsg），而 JSON 文本请求体 ≤ 100KiB 是稳定可用的。
 * 因此客户端把文件切成 64KB 原始字节的片，base64 后约 87KB 放进 JSON body 逐片上传，
 * 服务端按 uploadId 暂存为临时分片文件，合并后走与多部分上传完全一致的导入链路。
 *
 * <p>会话与分片都在临时目录，30 分钟未完成自动清理；实例重启会丢失未完成分片
 * （客户端提示重新上传）。
 */
@Service
public class ChunkedUploadService {

  private static final Logger log = LoggerFactory.getLogger(ChunkedUploadService.class);

  /** 与 multipart max-file-size 一致 */
  private static final int MAX_BYTES = 50 * 1024 * 1024;
  /** 64KB/片时 50MB 需要 800 片，这里留足余量 */
  private static final int MAX_CHUNKS = 1024;
  /** 同时存在的上传会话上限 */
  private static final int MAX_SESSIONS = 50;
  private static final long KEEP_MINUTES = 30;

  public record Completed(byte[] bytes, String fileName, String bankCode, boolean forceOcr,
                          String password) {
  }

  private static final class Session {
    private final Path dir;
    private final String fileName;
    private final String bankCode;
    private final boolean forceOcr;
    private final String password;
    private final int totalChunks;
    private final long totalSize;
    private final boolean[] received;
    private int receivedCount;
    private long receivedBytes;
    private LocalDateTime updatedAt = LocalDateTime.now();

    private Session(Path dir, String fileName, String bankCode, boolean forceOcr, String password,
                    int totalChunks, long totalSize) {
      this.dir = dir;
      this.fileName = fileName;
      this.bankCode = bankCode;
      this.forceOcr = forceOcr;
      this.password = password;
      this.totalChunks = totalChunks;
      this.totalSize = totalSize;
      this.received = new boolean[totalChunks];
    }
  }

  private final Map<String, Session> sessions = new ConcurrentHashMap<>();

  /**
   * 初始化分片上传。
   *
   * @param totalChunks 分片总数（1..1024）
   * @param totalSize   文件总字节数（≤50MB）
   */
  public String init(String fileName, int totalChunks, long totalSize,
                     String bankCode, boolean forceOcr, String password) {
    if (fileName == null || fileName.isBlank()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "文件名不能为空");
    }
    if (totalChunks < 1 || totalChunks > MAX_CHUNKS) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "分片数量不合法（1~" + MAX_CHUNKS + "）");
    }
    if (totalSize < 1 || totalSize > MAX_BYTES) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "单个文件不能超过 50MB，请压缩或拆分后再上传");
    }
    sweepStaleSessions();
    if (sessions.size() >= MAX_SESSIONS) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "当前上传任务过多，请稍后重试");
    }
    try {
      Path dir = Files.createTempDirectory("stmt-chunk-");
      String uploadId = UUID.randomUUID().toString().replace("-", "");
      sessions.put(uploadId, new Session(dir, fileName, bankCode, forceOcr, password,
        totalChunks, totalSize));
      // 请求是否到达后端，直接看这条日志即可（客户端卡住时优先确认它）
      log.info("分片上传初始化 uploadId={} fileName={} totalChunks={} totalSize={}",
        uploadId, fileName, totalChunks, totalSize);
      return uploadId;
    } catch (IOException e) {
      throw new BusinessException(CommonResultStatus.FAIL, "无法创建分片临时目录：" + e.getMessage());
    }
  }

  /** 写入一片（同一片重复上传会覆盖，客户端可安全重试），返回已接收片数 */
  public synchronized int put(String uploadId, int index, byte[] data) {
    Session session = requireSession(uploadId);
    if (index < 0 || index >= session.totalChunks) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "分片序号越界（0~" + (session.totalChunks - 1) + "）");
    }
    if (data == null || data.length == 0) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "第 " + (index + 1) + " 片内容为空");
    }
    long delta = session.received[index]
      ? data.length - fileSize(session, index)
      : data.length;
    if (session.receivedBytes + delta > MAX_BYTES) {
      cleanup(session);
      sessions.remove(uploadId);
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "单个文件不能超过 50MB，请压缩或拆分后再上传");
    }
    try {
      Files.write(session.dir.resolve(index + ".part"), data);
    } catch (IOException e) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "第 " + (index + 1) + " 片写入失败：" + e.getMessage());
    }
    session.receivedBytes += delta;
    if (!session.received[index]) {
      session.received[index] = true;
      session.receivedCount++;
    }
    session.updatedAt = LocalDateTime.now();
    log.info("分片写入 uploadId={} index={}/{} size={} received={}",
      uploadId, index + 1, session.totalChunks, data.length, session.receivedCount);
    return session.receivedCount;
  }

  /** 合并分片；校验完整性与总大小后返回文件字节与元信息 */
  public synchronized Completed complete(String uploadId) {
    Session session = requireSession(uploadId);
    if (session.receivedCount != session.totalChunks) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "分片未上传完整（已收 " + session.receivedCount + "/" + session.totalChunks + " 片），请重新上传");
    }
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(session.totalSize, MAX_BYTES));
      for (int i = 0; i < session.totalChunks; i++) {
        byte[] part = Files.readAllBytes(session.dir.resolve(i + ".part"));
        out.writeBytes(part);
      }
      byte[] bytes = out.toByteArray();
      if (bytes.length != session.totalSize) {
        throw new BusinessException(CommonResultStatus.PARAM_ERROR,
          "分片总大小与声明不一致（" + bytes.length + " ≠ " + session.totalSize + "），请重新上传");
      }
      sessions.remove(uploadId);
      cleanup(session);
      log.info("分片合并完成 uploadId={} chunks={} size={}", uploadId, session.totalChunks, bytes.length);
      return new Completed(bytes, session.fileName, session.bankCode, session.forceOcr,
        session.password);
    } catch (IOException e) {
      throw new BusinessException(CommonResultStatus.FAIL, "合并分片失败：" + e.getMessage());
    }
  }

  private Session requireSession(String uploadId) {
    Session session = uploadId == null ? null : sessions.get(uploadId);
    if (session == null) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "上传任务不存在或已过期，请重新上传");
    }
    return session;
  }

  private static long fileSize(Session session, int index) {
    try {
      return Files.size(session.dir.resolve(index + ".part"));
    } catch (IOException e) {
      return 0;
    }
  }

  private static void cleanup(Session session) {
    try (var paths = Files.walk(session.dir)) {
      paths.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // 清理失败不影响主流程，交给系统临时目录回收
        }
      });
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void sweepStaleSessions() {
    LocalDateTime deadline = LocalDateTime.now().minusMinutes(KEEP_MINUTES);
    sessions.entrySet().removeIf(entry -> {
      boolean stale = entry.getValue().updatedAt.isBefore(deadline);
      if (stale) {
        cleanup(entry.getValue());
        log.info("清理超时未完成的分片上传 uploadId={}", entry.getKey());
      }
      return stale;
    });
  }
}
