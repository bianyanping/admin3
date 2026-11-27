package tech.wetech.admin3.infra.storage;

import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import tech.wetech.admin3.sys.model.StorageConfig;

import java.io.*;
import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * @author cjbi
 */
public class LocalStorage implements Storage {

  private final StorageConfig config;

  private final Path rootLocation;

  public LocalStorage(StorageConfig config) {
    this.config = config;

    this.rootLocation = Paths.get(config.getStoragePathWithEnv());
    try {
      Files.createDirectories(rootLocation);
    } catch (IOException e) {
      e.printStackTrace();
    }
  }


  @Override
  public String getId() {
    return config.getStorageId();
  }

  @Override
  public void store(InputStream inputStream, long contentLength, String contentType, String keyName) {
    try {
      Path target = resolve(keyName);
      // 分类存储会带 yyyy/MM/dd 子目录，local 存储需要先建父目录
      Files.createDirectories(target.getParent());
      Files.copy(inputStream, target, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new RuntimeException("Failed to store file " + keyName, e);
    }
  }

  /**
   * 把 key 解析为根目录下的路径，并防止 ../ 越权。
   * <p>兼容历史 key（{@code abcde_文件.pdf}）与新的分类 key（{@code statements/native-pdf/2026/11/25/...}）。
   */
  private Path resolve(String keyName) {
    Path root = rootLocation.toAbsolutePath().normalize();
    Path path = root.resolve(keyName).normalize();
    if (!path.startsWith(root)) {
      throw new IllegalArgumentException("非法文件路径: " + keyName);
    }
    return path;
  }

  private Path get(String filename) {
    return resolve(filename);
  }

  public InputStream getFileContent(String filename) {
    try {
      Path path = get(filename);
      File file = path.toFile();
      if (!file.exists()) {
        return null;
      }
      return new FileInputStream(path.toFile());
    } catch (FileNotFoundException e) {
      return null;
    }
  }

  @Override
  public void delete(String filename) {
    Path file = get(filename);
    try {
      Files.delete(file);
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  @Override
  public String getUrl(String keyName) {
    return config.getAddressWithEnv() + keyName;
  }
}
