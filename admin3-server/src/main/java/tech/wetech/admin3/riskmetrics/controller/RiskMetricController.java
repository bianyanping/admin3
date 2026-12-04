package tech.wetech.admin3.riskmetrics.controller;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.common.authz.RequiresPermissions;
import tech.wetech.admin3.common.scope.OrgScopeService;
import tech.wetech.admin3.riskmetrics.model.RelatedParty;
import tech.wetech.admin3.riskmetrics.service.RelatedPartyService;
import tech.wetech.admin3.riskmetrics.service.RiskCounterpartyCategoryService;
import tech.wetech.admin3.riskmetrics.service.RiskMetricConfigService;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.RiskMetricsResponse;
import tech.wetech.admin3.riskmetrics.service.RiskMetricService;
import tech.wetech.admin3.riskmetrics.service.RiskReportExportService;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 风控指标接口：指标快照、下钻、阈值配置、对手分类、关联方与报告导出。
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/bank-statements")
public class RiskMetricController {

  private static final String PERM_ANALYSIS = "bankStatement:analysis";
  private static final String PERM_REPORT_EXPORT = "bankStatement:riskReport:export";
  private static final String PERM_MANAGE = "risk:counterparty:manage";
  private static final String PERM_VIEW = "risk:counterparty:view";

  private final RiskMetricService metricService;
  private final RiskMetricConfigService configService;
  private final RiskCounterpartyCategoryService categoryService;
  private final RelatedPartyService relatedPartyService;
  private final RiskReportExportService exportService;
  private final OrgScopeService orgScope;

  public RiskMetricController(RiskMetricService metricService,
                              RiskMetricConfigService configService,
                              RiskCounterpartyCategoryService categoryService,
                              RelatedPartyService relatedPartyService,
                              RiskReportExportService exportService,
                              OrgScopeService orgScope) {
    this.metricService = metricService;
    this.configService = configService;
    this.categoryService = categoryService;
    this.relatedPartyService = relatedPartyService;
    this.exportService = exportService;
    this.orgScope = orgScope;
  }

  @GetMapping("/metrics")
  @RequiresPermissions(PERM_ANALYSIS)
  public ResponseEntity<RiskMetricsResponse> metrics(
    @RequestParam("accountHolder") String accountHolder,
    @RequestParam(value = "startDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
    @RequestParam(value = "endDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
    @RequestParam(value = "productCode", required = false) String productCode) {
    return ResponseEntity.ok(metricService.metrics(currentUserId(), currentUsername(), accountHolder,
      startDate, endDate, productCode));
  }

  @GetMapping("/metrics/details")
  @RequiresPermissions(PERM_ANALYSIS)
  public ResponseEntity<Map<String, Object>> details(
    @RequestParam("accountHolder") String accountHolder,
    @RequestParam("type") String type,
    @RequestParam(value = "startDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
    @RequestParam(value = "endDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
    @RequestParam(value = "productCode", required = false) String productCode,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "20") int size) {
    return ResponseEntity.ok(metricService.details(currentUserId(), accountHolder, startDate, endDate,
      productCode, type, page, size));
  }

  @GetMapping("/metrics/config")
  @RequiresPermissions(PERM_ANALYSIS)
  public ResponseEntity<Map<String, Object>> config(
    @RequestParam(value = "productCode", required = false) String productCode) {
    Long orgId = orgScope.dataOrgId(currentUserId());
    return ResponseEntity.ok(Map.of(
      "orgId", orgId == null ? 0L : orgId,
      "productCode", productCode == null ? "" : productCode,
      "params", configService.list(orgId, productCode)));
  }

  @PutMapping("/metrics/config")
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<Map<String, Object>> saveConfig(@RequestBody @Valid ConfigRequest request) {
    Long orgId = orgScope.dataOrgId(currentUserId());
    configService.save(orgId, request.productCode(), request.values(), currentUserId(),
      currentUsername());
    return ResponseEntity.ok(Map.of(
      "orgId", orgId == null ? 0L : orgId,
      "productCode", request.productCode() == null ? "" : request.productCode(),
      "params", configService.list(orgId, request.productCode())));
  }

  @GetMapping("/metrics/counterparty-categories")
  @RequiresPermissions(PERM_ANALYSIS)
  public ResponseEntity<Map<String, Object>> counterpartyCategories(
    @RequestParam("accountHolder") String accountHolder,
    @RequestParam(value = "category", required = false) String category,
    @RequestParam(value = "keyword", required = false) String keyword,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "20") int size) {
    RiskCounterpartyCategoryService.CategoryPage result =
      categoryService.page(currentUserId(), accountHolder, category, keyword, page, size);
    return ResponseEntity.ok(Map.of(
      "categories", RiskCounterpartyCategoryService.CATEGORY_LABELS,
      "rows", result.rows(),
      "total", result.total(),
      "page", result.page(),
      "size", result.size()));
  }

  @PutMapping("/metrics/counterparty-categories/{nameKey}")
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<Map<String, Object>> updateCounterpartyCategory(
    @PathVariable("nameKey") String nameKey, @RequestBody @Valid CategoryRequest request) {
    Long orgId = orgScope.dataOrgId(currentUserId());
    categoryService.manualUpdate(orgId, nameKey, request.displayName(), request.category(),
      currentUsername(), request.accountHolder());
    return ResponseEntity.ok(Map.of("nameKey", nameKey, "category", request.category()));
  }

  @GetMapping("/related-parties")
  @RequiresPermissions(PERM_ANALYSIS)
  public ResponseEntity<List<RelatedParty>> relatedParties(
    @RequestParam(value = "subjectHolder", required = false) String subjectHolder) {
    return ResponseEntity.ok(relatedPartyService.list(currentUserId(), subjectHolder));
  }

  @PostMapping("/related-parties")
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<RelatedParty> createRelatedParty(
    @RequestBody @Valid RelatedPartyRequest request) {
    return ResponseEntity.ok(relatedPartyService.create(currentUserId(), currentUsername(),
      request.subjectHolder(), request.partyName(), request.relationType(), request.idNo(),
      request.accountNo(), request.remark()));
  }

  @PutMapping("/related-parties/{id}")
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<RelatedParty> updateRelatedParty(@PathVariable("id") Long id,
                                                         @RequestBody @Valid RelatedPartyRequest request) {
    return ResponseEntity.ok(relatedPartyService.update(currentUserId(), currentUsername(), id,
      request.partyName(), request.relationType(), request.idNo(), request.accountNo(),
      request.active(), request.remark()));
  }

  @DeleteMapping("/related-parties/{id}")
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<Void> deleteRelatedParty(@PathVariable("id") Long id) {
    relatedPartyService.delete(currentUserId(), currentUsername(), id);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/metrics/report.pdf")
  @RequiresPermissions(PERM_REPORT_EXPORT)
  public ResponseEntity<byte[]> exportReportPdf(
    @RequestParam("accountHolder") String accountHolder,
    @RequestParam(value = "startDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
    @RequestParam(value = "endDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
    @RequestParam(value = "productCode", required = false) String productCode) throws IOException {
    Long userId = currentUserId();
    String username = currentUsername();
    RiskMetricsResponse response = metricService.metrics(userId, username, accountHolder,
      startDate, endDate, productCode);
    var result = exportService.exportPdf(orgScope.dataOrgId(userId), userId, username, response);
    String encoded = URLEncoder.encode(result.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
    return ResponseEntity.ok()
      .header(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"risk-report.pdf\"; filename*=UTF-8''" + encoded)
      .contentType(MediaType.APPLICATION_PDF)
      .body(result.content());
  }

  @GetMapping("/metrics/report.xlsx")
  @RequiresPermissions(PERM_REPORT_EXPORT)
  public ResponseEntity<byte[]> exportReport(
    @RequestParam("accountHolder") String accountHolder,
    @RequestParam(value = "startDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
    @RequestParam(value = "endDate", required = false)
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
    @RequestParam(value = "productCode", required = false) String productCode) throws IOException {
    Long userId = currentUserId();
    String username = currentUsername();
    RiskMetricsResponse response = metricService.metrics(userId, username, accountHolder,
      startDate, endDate, productCode);
    var result = exportService.export(orgScope.dataOrgId(userId), userId, username, response);
    String encoded = URLEncoder.encode(result.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
    return ResponseEntity.ok()
      .header(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"risk-report.xlsx\"; filename*=UTF-8''" + encoded)
      .contentType(MediaType.parseMediaType(
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
      .body(result.content());
  }

  private Long currentUserId() {
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    return currentUser == null ? null : currentUser.userId();
  }

  private String currentUsername() {
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    return currentUser == null ? null : currentUser.username();
  }

  public record ConfigRequest(String productCode, Map<String, String> values) {
  }

  public record CategoryRequest(String displayName, String category, String accountHolder) {
  }

  public record RelatedPartyRequest(String subjectHolder, String partyName, String relationType,
                                    String idNo, String accountNo, Boolean active, String remark) {
  }
}
