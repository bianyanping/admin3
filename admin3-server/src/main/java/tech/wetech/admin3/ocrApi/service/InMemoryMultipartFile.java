package tech.wetech.admin3.ocrApi.service;

import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

/**
 * 内存中的 {@link MultipartFile} 实现。
 *
 * <p>小程序通过云开发 AnyService 上传时，请求体是二进制字节流（application/octet-stream），
 * 不是 multipart/form-data；这里把字节包装成 MultipartFile，直接复用现有导入链路
 * （大小校验、版式识别、存储分类、户名校验等全部不变）。
 */
public class InMemoryMultipartFile implements MultipartFile {

  private final String name;
  private final String originalFilename;
  private final String contentType;
  private final byte[] content;

  public InMemoryMultipartFile(String name, String originalFilename, String contentType, byte[] content) {
    this.name = name;
    this.originalFilename = originalFilename;
    this.contentType = contentType;
    this.content = content == null ? new byte[0] : content;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public String getOriginalFilename() {
    return originalFilename;
  }

  @Override
  public String getContentType() {
    return contentType;
  }

  @Override
  public boolean isEmpty() {
    return content.length == 0;
  }

  @Override
  public long getSize() {
    return content.length;
  }

  @Override
  public byte[] getBytes() {
    return content;
  }

  @Override
  public InputStream getInputStream() {
    return new ByteArrayInputStream(content);
  }

  @Override
  public void transferTo(File dest) throws IOException {
    Files.write(dest.toPath(), content);
  }
}
