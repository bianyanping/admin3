package tech.wetech.admin3.sys.service;

import org.springframework.core.io.Resource;
import tech.wetech.admin3.sys.model.StorageConfig;
import tech.wetech.admin3.sys.model.StorageFile;
import tech.wetech.admin3.sys.service.dto.StorageFileDTO;

import java.io.InputStream;
import java.util.List;

/**
 * @author cjbi
 */
public interface StorageService {

  /** 流水原件：原生 PDF（文本层直接解析） */
  String CATEGORY_STATEMENT_NATIVE = "statements/native-pdf";
  /** 流水原件：OCR（扫描件/图片转 PDF 后识别） */
  String CATEGORY_STATEMENT_OCR = "statements/ocr";
  /** 流水原件：Excel 明细 */
  String CATEGORY_STATEMENT_EXCEL = "statements/excel";
  /** 头像 */
  String CATEGORY_AVATAR = "avatars";

  List<StorageConfig> findConfigList();

  StorageConfig getConfig(Long id);

  StorageConfig createConfig(String name, StorageConfig.Type type, String endpoint, String accessKey, String secretKey, String bucketName, String address, String storagePath);

  StorageConfig updateConfig(Long id, String name, StorageConfig.Type type, String endpoint, String bucketName, String accessKey, String secretKey, String address, String storagePath);

  void deleteConfig(StorageConfig storageConfig);

  void markAsDefault(StorageConfig storageConfig);

  /**
   * 通用上传（历史行为）：key 形如 {@code abcde_文件名}，不带目录。
   */
  StorageFileDTO store(String storageId, InputStream inputStream, long contentLength, String contentType, String filename);

  /**
   * 按业务分类 + 上传日期分目录存储。
   *
   * @param category 分类目录，如 {@link #CATEGORY_STATEMENT_NATIVE}；为空时退回历史 key 规则
   * @param keyHint  文件名前缀（如银行编码 + 账号尾号），可为空
   * @return 存储记录（{@code key} 为相对路径，同时写入数据库）
   */
  StorageFileDTO store(String storageId, String category, String keyHint, InputStream inputStream,
                       long contentLength, String contentType, String filename);

  void delete(String key);

  StorageFile getByKey(String key);

  Resource loadAsResource(String key);
}
