package tech.wetech.admin3.riskmetrics.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.riskmetrics.model.RiskMetricConfig;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricConfigRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 风控指标阈值配置：默认值 → 组织默认 → 产品覆盖，逐项合并。
 */
@Service
public class RiskMetricConfigService {

  /** 参数定义（顺序即前端展示顺序）。 */
  public static final List<ParamDef> DEFINITIONS = List.of(
    new ParamDef("largeAmountThreshold", "大额交易阈值", "NUMBER", "50000", "元",
      "单笔金额 ≥ 该值视为大额，用于大额交易、大额入账占比等指标"),
    new ParamDef("integralBase", "整额基数", "INT", "1000", "元",
      "金额为该基数的整数倍视为整额交易"),
    new ParamDef("integralMinAmount", "整额最小金额", "NUMBER", "10000", "元",
      "整额交易的最低金额，低于该值不计入"),
    new ParamDef("nightStart", "夜间开始小时", "INT", "22", "点",
      "非营业时间交易统计起点（含）"),
    new ParamDef("nightEnd", "夜间结束小时", "INT", "6", "点",
      "非营业时间交易统计终点（不含）"),
    new ParamDef("fastOutRatio", "快进快出转出比例", "NUMBER", "0.8", "比例",
      "大额入账后 T+N 内转出金额 ≥ 入账金额 × 该比例即命中"),
    new ParamDef("fastOutDays", "快进快出观察天数", "INT", "1", "天",
      "大额入账后观察转出的天数（T+N）"),
    new ParamDef("poolingWindowDays", "归集/分拆窗口天数", "INT", "7", "天",
      "分散转入集中转出、集中转入分散转出的观察窗口"),
    new ParamDef("poolingRatio", "归集/分拆金额比例", "NUMBER", "0.7", "比例",
      "转出金额占窗口转入金额的比例阈值"),
    new ParamDef("dtiWarn", "DTI 预警", "NUMBER", "0.5", "比例",
      "月债务支出 ÷ 月收入 达到该值提示关注"),
    new ParamDef("dtiDanger", "DTI 严重", "NUMBER", "0.7", "比例",
      "月债务支出 ÷ 月收入 达到该值提示高风险"),
    new ParamDef("top1Warn", "收入集中度 TOP1 预警", "NUMBER", "0.5", "比例",
      "单一对手收入占比达到该值提示关注"),
    new ParamDef("top3Warn", "收入集中度 TOP3 预警", "NUMBER", "0.8", "比例",
      "前三大对手收入合计占比达到该值提示关注"),
    new ParamDef("incomeGapRatio", "收入断档比例", "NUMBER", "0.5", "比例",
      "月度收入低于区间月均 × 该比例视为断档月"),
    new ParamDef("creditMultiplierMin", "额度测算倍数下限", "NUMBER", "6", "倍",
      "月均可支配现金流 × 倍数 − 存量负债，测算授信额度"),
    new ParamDef("creditMultiplierMax", "额度测算倍数上限", "NUMBER", "12", "倍",
      "月均可支配现金流 × 倍数 − 存量负债，测算授信额度"),
    new ParamDef("feeRatioWarn", "费用占比预警", "NUMBER", "0.05", "比例",
      "手续费类支出 ÷ 总支出 达到该值提示关注"),
    new ParamDef("dormantMonths", "休眠月数", "INT", "6", "月",
      "连续无交易达到该月数后突增视为休眠账户突增"),
    new ParamDef("zeroBalanceThreshold", "零余额阈值", "NUMBER", "1000", "元",
      "日终余额低于该值视为零余额"),
    new ParamDef("seasonalMinMonths", "季节性最少月数", "INT", "24", "月",
      "月度收入样本达到该月数才计算季节性指数"),
    new ParamDef("relatedFlowRatioWarn", "关联方往来占比预警", "NUMBER", "0.3", "比例",
      "关联方收支金额占比达到该值提示关注"),
    new ParamDef("relatedPartyKeywords", "关联方特征词", "TEXT",
      "股东,法人,实际控制人,控股,关联公司", "",
      "逗号分隔，对手名包含特征词时自动标记为关联方并沉淀关联方记录；留空则仅按已维护的关联方名单匹配"),
    new ParamDef("riskKeywords", "风险关键词", "TEXT",
      "赌博,博彩,彩票,虚拟币,USDT,比特币,洗钱,诈骗,刷单,套现,投资平台,配资", "",
      "逗号分隔，命中摘要/备注/对手名即计入风险关键词")
  );

  private final RiskMetricConfigRepository configRepository;
  private final AnalysisCacheService cacheService;

  public RiskMetricConfigService(RiskMetricConfigRepository configRepository,
                                 AnalysisCacheService cacheService) {
    this.configRepository = configRepository;
    this.cacheService = cacheService;
  }

  /**
   * 合并后的生效参数。
   */
  @Transactional(readOnly = true)
  public EffectiveConfig resolve(Long orgId, String productCode) {
    Map<String, String> values = new LinkedHashMap<>();
    for (ParamDef def : DEFINITIONS) {
      values.put(def.key(), def.defaultValue());
    }
    if (orgId != null) {
      for (RiskMetricConfig row : configRepository.findByOrgIdOrderByIdAsc(orgId)) {
        String product = row.getProductCode() == null ? "" : row.getProductCode();
        if (product.isEmpty()) {
          values.put(row.getParamKey(), row.getParamValue());
        }
      }
      if (productCode != null && !productCode.isBlank()) {
        for (RiskMetricConfig row : configRepository.findByOrgIdAndProductCodeOrderByIdAsc(
          orgId, productCode)) {
          values.put(row.getParamKey(), row.getParamValue());
        }
      }
    }
    return new EffectiveConfig(orgId, productCode, values);
  }

  /**
   * 配置清单：定义 + 组织默认值 + 当前产品覆盖值。
   */
  @Transactional(readOnly = true)
  public List<ParamView> list(Long orgId, String productCode) {
    Map<String, String> orgValues = new LinkedHashMap<>();
    Map<String, String> productValues = new LinkedHashMap<>();
    if (orgId != null) {
      for (RiskMetricConfig row : configRepository.findByOrgIdOrderByIdAsc(orgId)) {
        String product = row.getProductCode() == null ? "" : row.getProductCode();
        if (product.isEmpty()) {
          orgValues.put(row.getParamKey(), row.getParamValue());
        } else if (product.equals(productCode)) {
          productValues.put(row.getParamKey(), row.getParamValue());
        }
      }
    }
    List<ParamView> result = new ArrayList<>();
    for (ParamDef def : DEFINITIONS) {
      String orgValue = orgValues.getOrDefault(def.key(), def.defaultValue());
      String productValue = productValues.get(def.key());
      result.add(new ParamView(def.key(), def.label(), def.type(), def.unit(), def.description(),
        def.defaultValue(), orgValue, productValue,
        productValue != null ? productValue : orgValue));
    }
    return result;
  }

  /**
   * 批量保存：值为空表示删除该覆盖，回落默认值。
   */
  @Transactional
  public void save(Long orgId, String productCode, Map<String, String> values, Long userId,
                   String username) {
    if (orgId == null) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "缺少组织信息");
    }
    if (values == null || values.isEmpty()) {
      return;
    }
    String product = productCode == null ? "" : productCode.trim();
    Map<String, RiskMetricConfig> existing = new LinkedHashMap<>();
    for (RiskMetricConfig row : configRepository.findByOrgIdOrderByIdAsc(orgId)) {
      String rowProduct = row.getProductCode() == null ? "" : row.getProductCode();
      if (rowProduct.equals(product)) {
        existing.put(row.getParamKey(), row);
      }
    }
    Set<String> known = new LinkedHashSet<>();
    for (ParamDef def : DEFINITIONS) {
      known.add(def.key());
    }
    for (Map.Entry<String, String> entry : values.entrySet()) {
      if (!known.contains(entry.getKey())) {
        continue;
      }
      String value = entry.getValue() == null ? null : entry.getValue().trim();
      RiskMetricConfig row = existing.remove(entry.getKey());
      if (value == null || value.isEmpty()) {
        if (row != null) {
          configRepository.delete(row);
        }
        continue;
      }
      if (row == null) {
        row = new RiskMetricConfig();
        row.setOrgId(orgId);
        row.setProductCode(product);
        row.setParamKey(entry.getKey());
        row.setCreatedAt(LocalDateTime.now());
      }
      row.setParamValue(value);
      row.setUpdatedBy(username);
      row.setUpdatedAt(LocalDateTime.now());
      configRepository.save(row);
    }
    configRepository.deleteAll(existing.values());
    cacheService.invalidate();
  }

  public record ParamDef(String key, String label, String type, String defaultValue, String unit,
                         String description) {
  }

  public record ParamView(String key, String label, String type, String unit, String description,
                          String defaultValue, String orgValue, String productValue,
                          String effectiveValue) {
  }

  /**
   * 生效参数读取器：解析失败回落默认值，避免一处配置错误导致整个指标接口不可用。
   */
  public static final class EffectiveConfig {
    private final Long orgId;
    private final String productCode;
    private final Map<String, String> values;

    EffectiveConfig(Long orgId, String productCode, Map<String, String> values) {
      this.orgId = orgId;
      this.productCode = productCode;
      this.values = values;
    }

    public Long orgId() {
      return orgId;
    }

    public String productCode() {
      return productCode;
    }

    public String raw(String key) {
      return values.get(key);
    }

    public BigDecimal decimal(String key) {
      ParamDef def = defOf(key);
      String raw = values.get(key);
      try {
        return raw == null ? new BigDecimal(def.defaultValue()) : new BigDecimal(raw.trim());
      } catch (RuntimeException e) {
        return new BigDecimal(def.defaultValue());
      }
    }

    public int integer(String key) {
      ParamDef def = defOf(key);
      String raw = values.get(key);
      try {
        return raw == null ? Integer.parseInt(def.defaultValue()) : Integer.parseInt(raw.trim());
      } catch (RuntimeException e) {
        return Integer.parseInt(def.defaultValue());
      }
    }

    public boolean bool(String key) {
      String raw = values.get(key);
      return raw != null && ("true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim()));
    }

    public List<String> keywords(String key) {
      String raw = values.get(key);
      if (raw == null || raw.isBlank()) {
        return List.of();
      }
      List<String> result = new ArrayList<>();
      for (String item : raw.split("[,，\\s]+")) {
        String trimmed = item.trim();
        if (!trimmed.isEmpty()) {
          result.add(trimmed);
        }
      }
      return result;
    }

    private static ParamDef defOf(String key) {
      for (ParamDef def : DEFINITIONS) {
        if (def.key().equals(key)) {
          return def;
        }
      }
      throw new IllegalArgumentException("未知参数：" + key);
    }
  }
}
