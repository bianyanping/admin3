package tech.wetech.admin3.controller;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.authz.RequiresPermissions;
import tech.wetech.admin3.ocrApi.service.ChunkedUploadService;
import tech.wetech.admin3.sys.model.StorageConfig;
import tech.wetech.admin3.sys.model.StorageConfig.Type;
import tech.wetech.admin3.sys.model.StorageFile;
import tech.wetech.admin3.sys.service.StorageService;
import tech.wetech.admin3.sys.service.dto.StorageFileDTO;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * @author cjbi
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/storage")
public class StorageController {

  /** 二进制上传体积上限（与 multipart max-file-size 统一为 50MB） */
  private static final int MAX_BINARY_UPLOAD_BYTES = 50 * 1024 * 1024;

  private final StorageService storageService;
  private final ChunkedUploadService chunkedUploadService;

  public StorageController(StorageService storageService, ChunkedUploadService chunkedUploadService) {
    this.storageService = storageService;
    this.chunkedUploadService = chunkedUploadService;
  }

  @GetMapping("/configs")
  @RequiresPermissions("storage:view")
  public ResponseEntity<List<StorageConfig>> findConfigList() {
    List<StorageConfig> configList = storageService.findConfigList();
    return ResponseEntity.ok(configList);
  }

  @PostMapping("/configs")
  @RequiresPermissions("storage:create")
  public ResponseEntity<StorageConfig> createStorageConfig(@RequestBody StorageConfigRequest request) {
    StorageConfig config = storageService.createConfig(
      request.name(),
      request.type(),
      request.endpoint(),
      request.accessKey(),
      request.secretKey(),
      request.bucketName(),
      request.address(),
      request.storagePath()
    );
    return new ResponseEntity<>(config, HttpStatus.CREATED);
  }

  @PutMapping("/configs/{id}")
  @RequiresPermissions("storage:update")
  public ResponseEntity<StorageConfig> updateStorageConfig(@PathVariable("id") Long id, @RequestBody StorageConfigRequest request) {
    StorageConfig config = storageService.updateConfig(
      id,
      request.name(),
      request.type(),
      request.endpoint(),
      request.accessKey(),
      request.secretKey(),
      request.bucketName(),
      request.address(),
      request.storagePath()
    );
    return ResponseEntity.ok(config);
  }

  @DeleteMapping("/configs/{id}")
  @RequiresPermissions("storage:delete")
  public ResponseEntity<Void> deleteStorageConfig(@PathVariable Long id) {
    StorageConfig config = storageService.getConfig(id);
    storageService.deleteConfig(config);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/configs/{id}:markAsDefault")
  @RequiresPermissions("storage:markAsDefault")
  public ResponseEntity<Void> markAsDefaultStorageConfig(@PathVariable Long id) {
    StorageConfig config = storageService.getConfig(id);
    storageService.markAsDefault(config);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/upload")
  public ResponseEntity<List<StorageFileDTO>> upload(@RequestParam(value = "storageId", required = false) String storageId,
                                                     @RequestParam(value = "category", required = false) String category,
                                                     @RequestParam("files") MultipartFile[] files) throws IOException {
    List<StorageFileDTO> responses = new ArrayList<>();
    String resolvedCategory = resolveUploadCategory(category);
    for (MultipartFile file : files) {
      String originalFilename = file.getOriginalFilename();
      StorageFileDTO storageFile = storageService.store(storageId, resolvedCategory, null,
        file.getInputStream(), file.getSize(), file.getContentType(), originalFilename);
      responses.add(storageFile);
    }
    return ResponseEntity.ok(responses);
  }

  /**
   * 二进制上传（小程序云开发 AnyService 通道）。
   *
   * <p>请求体为文件原始字节（application/octet-stream），元信息走 query：
   * category、fileName、contentType。走 callContainer 与其它业务接口同一条鉴权链路，
   * 避免小程序直连公网域名时 multipart 请求头丢失导致「未授权」。
   */
  @PostMapping(path = "/upload-binary", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  public ResponseEntity<List<StorageFileDTO>> uploadBinary(
    @RequestParam(value = "category", required = false) String category,
    @RequestParam(value = "fileName", required = false) String fileName,
    @RequestParam(value = "contentType", required = false) String contentType,
    @RequestBody byte[] body) {
    if (body == null || body.length == 0) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "上传内容不能为空");
    }
    if (body.length > MAX_BINARY_UPLOAD_BYTES) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "文件不能超过 50MB");
    }
    String name = fileName == null || fileName.isBlank() ? "upload" : fileName;
    String type = contentType == null || contentType.isBlank()
      ? MediaType.APPLICATION_OCTET_STREAM_VALUE : contentType;
    StorageFileDTO storageFile = storageService.store(null, resolveUploadCategory(category), null,
      new ByteArrayInputStream(body), body.length, type, name);
    return ResponseEntity.ok(List.of(storageFile));
  }

  /**
   * 分片上传 - 初始化（小程序云通道用）。
   *
   * <p>云通道对二进制 ArrayBuffer 请求体不稳定（体验版会在发请求前被 SDK 拒绝），
   * 改为客户端把文件切成 64KB 原始字节、base64 后放进 JSON 逐片上传，单片文本约 87KB，
   * 低于 callContainer 的 100KiB JSON 上限。分片暂存与合并复用 {@link ChunkedUploadService}。
   */
  @PostMapping(path = "/upload-chunk/init", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> initUploadChunk(@RequestBody UploadChunkInitRequest request) {
    if (request.fileName() == null || request.totalChunks() == null || request.totalSize() == null) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "fileName、totalChunks、totalSize 不能为空");
    }
    String uploadId = chunkedUploadService.init(request.fileName(), request.totalChunks(),
      request.totalSize(), null, false, null);
    return ResponseEntity.ok(Map.of("uploadId", uploadId, "totalChunks", request.totalChunks()));
  }

  /** 分片上传 - 写入第 index 片（0 开始），同一片重复上传会覆盖 */
  @PostMapping(path = "/upload-chunk/{uploadId}/{index}", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> putUploadChunk(@PathVariable("uploadId") String uploadId,
                                                            @PathVariable("index") int index,
                                                            @RequestBody UploadChunkDataRequest request) {
    if (request.data() == null || request.data().isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "第 " + (index + 1) + " 片内容为空");
    }
    byte[] data;
    try {
      data = Base64.getDecoder().decode(request.data());
    } catch (IllegalArgumentException e) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "第 " + (index + 1) + " 片 base64 解码失败");
    }
    return ResponseEntity.ok(Map.of("received", chunkedUploadService.put(uploadId, index, data)));
  }

  /** 分片上传 - 合并并落库，返回与 /storage/upload 一致的文件信息 */
  @PostMapping("/upload-chunk/{uploadId}/complete")
  public ResponseEntity<List<StorageFileDTO>> completeUploadChunk(@PathVariable("uploadId") String uploadId,
                                                                  @RequestBody(required = false) UploadChunkCompleteRequest request) {
    ChunkedUploadService.Completed completed = chunkedUploadService.complete(uploadId);
    byte[] bytes = completed.bytes();
    if (bytes.length == 0) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "上传内容不能为空");
    }
    if (bytes.length > MAX_BINARY_UPLOAD_BYTES) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "文件不能超过 50MB");
    }
    String name = request != null && request.fileName() != null && !request.fileName().isBlank()
      ? request.fileName() : completed.fileName();
    String type = request != null && request.contentType() != null && !request.contentType().isBlank()
      ? request.contentType() : MediaType.APPLICATION_OCTET_STREAM_VALUE;
    String category = request == null ? null : request.category();
    StorageFileDTO storageFile = storageService.store(null, resolveUploadCategory(category), null,
      new ByteArrayInputStream(bytes), bytes.length, type, name);
    return ResponseEntity.ok(List.of(storageFile));
  }

  /** 分片上传初始化请求体 */
  public record UploadChunkInitRequest(String fileName, Integer totalChunks, Long totalSize) {
  }

  /** 分片上传请求体：data 为分片原始字节的 base64（64KB 原文 ≈ 87KB） */
  public record UploadChunkDataRequest(String data) {
  }

  /** 分片上传完成请求体：落库时使用的文件名、MIME 与分类 */
  public record UploadChunkCompleteRequest(String fileName, String contentType, String category) {
  }

  /** 目前只允许客户端声明「头像」分类，其余上传保持历史 key 规则 */
  private String resolveUploadCategory(String category) {
    return "avatar".equalsIgnoreCase(category) || "avatars".equalsIgnoreCase(category)
      ? StorageService.CATEGORY_AVATAR : null;
  }

  @GetMapping("/fetch/{*key}")
  public ResponseEntity<Resource> fetch(@PathVariable("key") String key) {
    key = normalizeKey(key);
    if (key.isEmpty()) {
      return ResponseEntity.notFound().build();
    }
    if (key.contains("../")) {
      return ResponseEntity.badRequest().build();
    }
    StorageFile storageFile = storageService.getByKey(key);
    if (storageFile == null) {
      return ResponseEntity.notFound().build();
    }
    String type = storageFile.getType();
    MediaType mediaType = MediaType.parseMediaType(type);
    Resource resource = storageService.loadAsResource(key);
    if (resource == null) {
      return ResponseEntity.notFound().build();
    }
    return ResponseEntity.ok().contentType(mediaType).body(resource);
  }

  @GetMapping("/download/{*key}")
  public ResponseEntity<Resource> download(@PathVariable("key") String key) {
    key = normalizeKey(key);
    if (key.isEmpty()) {
      return ResponseEntity.notFound().build();
    }
    if (key.contains("../")) {
      return ResponseEntity.badRequest().build();
    }
    StorageFile storageFile = storageService.getByKey(key);
    if (storageFile == null) {
      return ResponseEntity.notFound().build();
    }
    String type = storageFile.getType();
    MediaType mediaType = MediaType.parseMediaType(type);
    Resource file = storageService.loadAsResource(key);
    if (file == null) {
      return ResponseEntity.notFound().build();
    }
    return ResponseEntity.ok().contentType(mediaType)
      .header(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"" + storageFile.getName() + "\"")
      .body(file);
  }


  @DeleteMapping("/files/{*key}")
  public ResponseEntity<Void> delete(@PathVariable("key") String key) {
    key = normalizeKey(key);
    if (key.isEmpty() || key.contains("../")) {
      return ResponseEntity.badRequest().build();
    }
    storageService.delete(key);
    return ResponseEntity.noContent().build();
  }

  /** {*key} 会携带前导斜杠，统一去掉；兼容历史无目录 key 与新分类 key */
  private String normalizeKey(String key) {
    if (key == null) {
      return "";
    }
    String normalized = key.startsWith("/") ? key.substring(1) : key;
    while (normalized.startsWith("/")) {
      normalized = normalized.substring(1);
    }
    return normalized;
  }

  record StorageConfigRequest(String name,
                              Type type,
                              String endpoint,
                              String accessKey,
                              String secretKey,
                              String bucketName,
                              String address,
                              String storagePath
  ) {

  }

}
