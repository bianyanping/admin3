package tech.wetech.admin3.riskmetrics.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 风控指标接口的响应模型：Web、小程序与报告导出共用同一结构。
 */
public final class RiskMetricModels {

  private RiskMetricModels() {
  }

  public static final String LEVEL_NORMAL = "NORMAL";
  public static final String LEVEL_WARN = "WARN";
  public static final String LEVEL_DANGER = "DANGER";
  public static final String LEVEL_UNKNOWN = "UNKNOWN";

  public record MetricItem(String name, BigDecimal income, BigDecimal expense, Long count,
                           BigDecimal amount, String extra) {
  }

  public record RiskMetricView(String code, String name, String dimension, String dimensionName,
                               String unit, BigDecimal value, String valueText, String level,
                               String note, Long count, BigDecimal amount, List<MetricItem> items) {
  }

  public record MetricGroup(String code, String name, List<RiskMetricView> metrics) {
  }

  public record RiskMetricsResponse(String accountHolder, String holderNorm, LocalDate periodStart,
                                    LocalDate periodEnd, int completeMonths, String periodNote,
                                    long dataVersion, LocalDateTime generatedAt,
                                    List<MetricGroup> groups, List<String> warnings) {
  }
}
