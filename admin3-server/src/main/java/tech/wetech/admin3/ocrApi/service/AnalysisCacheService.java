package tech.wetech.admin3.ocrApi.service;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 分析类接口的结果缓存（DTO 级，单机内存）。
 *
 * <p>key 必须包含「接口 + 用户 + 可见范围 + 业务参数 + 数据版本」，其中数据版本在导入/改单/删单/
 * 回填/风险库重建后自增，因此不需要按 key 精确失效，也不会把旧范围或旧口径的结果串给其他用户。
 * 多实例部署时应改为「版本号存库 + 本机缓存」或 Redis，本类只适用于当前单 JVM 部署。
 */
@Service
public class AnalysisCacheService {

  /**
   * 缓存条数上限，防止大 DTO 长期占内存。
   */
  private static final int MAX_ENTRIES = 300;

  private final AtomicLong dataVersion = new AtomicLong(System.currentTimeMillis());
  private final Map<String, Entry> cache = new ConcurrentHashMap<>();

  /**
   * 全局数据版本：任何写操作后自增，旧版本的 key 自然失效。
   */
  public long dataVersion() {
    return dataVersion.get();
  }

  /**
   * 写操作后调用：旧结果立即不可见。
   */
  public void invalidate() {
    dataVersion.incrementAndGet();
    cache.clear();
  }

  /**
   * 取缓存，未命中则加载并写入。
   */
  @SuppressWarnings("unchecked")
  public <T> T get(String key, long ttlMillis, Supplier<T> loader) {
    long now = System.currentTimeMillis();
    Entry entry = cache.get(key);
    if (entry != null && entry.expireAt() > now) {
      return (T) entry.value();
    }
    T value = loader.get();
    if (cache.size() >= MAX_ENTRIES) {
      cache.clear();
    }
    cache.put(key, new Entry(now + ttlMillis, value));
    return value;
  }

  /**
   * 拼装 key：所有影响结果的参数都必须带上，否则调阈值/翻页会读到旧结果。
   */
  public String key(String endpoint, Long userId, long scopeHash, Object... params) {
    StringBuilder sb = new StringBuilder(endpoint).append('|').append(userId).append('|')
      .append(scopeHash).append('|').append(dataVersion.get());
    for (Object param : params) {
      sb.append('|').append(param == null ? "" : param);
    }
    return sb.toString();
  }

  private record Entry(long expireAt, Object value) {
  }
}
