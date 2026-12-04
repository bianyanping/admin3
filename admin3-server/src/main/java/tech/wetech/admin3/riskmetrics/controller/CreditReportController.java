package tech.wetech.admin3.riskmetrics.controller;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.common.authz.Logical;
import tech.wetech.admin3.common.authz.PermissionHelper;
import tech.wetech.admin3.common.authz.RequiresPermissions;
import tech.wetech.admin3.common.scope.OrgScopeService;
import tech.wetech.admin3.ocrApi.model.CreditReport;
import tech.wetech.admin3.ocrApi.model.CreditReportItem;
import tech.wetech.admin3.ocrApi.repository.CreditReportRepository;
import tech.wetech.admin3.ocrApi.service.CreditReportService;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.CreditSummary;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 征信报告接口：上传解析、列表、明细与指标摘要。
 *
 * <p>上传与维护复用「往来对象维护」权限，查看复用「往来对象查看」；
 * 无维护权限时证件号按掩码返回。
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/credit-reports")
public class CreditReportController {

  private static final String PERM_VIEW = "risk:counterparty:view";
  private static final String PERM_MANAGE = "risk:counterparty:manage";

  private final CreditReportService creditReportService;
  private final CreditReportRepository creditReportRepository;
  private final RiskMetricAggregationRepository aggregation;
  private final OrgScopeService orgScope;

  public CreditReportController(CreditReportService creditReportService,
                                CreditReportRepository creditReportRepository,
                                RiskMetricAggregationRepository aggregation,
                                OrgScopeService orgScope) {
    this.creditReportService = creditReportService;
    this.creditReportRepository = creditReportRepository;
    this.aggregation = aggregation;
    this.orgScope = orgScope;
  }

  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<Map<String, Object>> upload(
    @RequestParam("file") MultipartFile file,
    @RequestParam(value = "password", required = false) String password) throws IOException {
    if (file == null || file.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "请选择征信 PDF 文件");
    }
    CreditReport report = creditReportService.parseUploadedPdf(
      file.getBytes(), file.getOriginalFilename(), password);
    if (report == null) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "征信报告解析失败，请确认文件为标准个人或企业信用报告");
    }
    // 报告归属上传人所在组织，列表/明细按该组织范围隔离
    report.setOrgId(orgScope.writeOrgId());
    CreditReport saved = creditReportService.importReport(report);
    if (saved == null) {
      return ResponseEntity.ok(Map.of(
        "duplicated", true,
        "message", "该报告编号已存在，未重复入库",
        "reportNo", report.getReportNo()));
    }
    return ResponseEntity.ok(Map.of(
      "duplicated", false,
      "id", saved.getId(),
      "reportNo", saved.getReportNo(),
      "reportType", saved.getReportType() == null ? "PERSONAL" : saved.getReportType(),
      "name", saved.getName(),
      "idNo", canManage() ? saved.getIdNo() : maskIdNo(saved.getIdNo()),
      "itemCount", saved.getItems().size(),
      "summary", summaryOf(saved.getId(), saved.getName())));
  }

  @GetMapping
  @RequiresPermissions(PERM_VIEW)
  @org.springframework.transaction.annotation.Transactional(readOnly = true)
  public ResponseEntity<Map<String, Object>> list(
    @RequestParam(value = "name", required = false) String name,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "20") int size) {
    int currentPage = Math.max(page, 1);
    int pageSize = Math.min(Math.max(size, 1), 200);
    Pageable pageable = PageRequest.of(currentPage - 1, pageSize, Sort.by(Sort.Direction.DESC, "id"));
    // 数据隔离：仅返回当前用户可见组织范围内的报告（NULL 视为根组织）
    Specification<CreditReport> spec = (root, query, cb) -> {
      List<Predicate> predicates = new ArrayList<>();
      if (name != null && !name.isBlank()) {
        predicates.add(cb.like(root.get("name"), "%" + name.trim() + "%"));
      }
      Specification<CreditReport> scopeSpec = orgScope.scoped("orgId");
      Predicate scope = scopeSpec.toPredicate(root, query, cb);
      if (scope != null) {
        predicates.add(scope);
      }
      return cb.and(predicates.toArray(new Predicate[0]));
    };
    Page<CreditReport> reports = creditReportRepository.findAll(spec, pageable);
    boolean masked = !canManage();
    List<Map<String, Object>> rows = reports.getContent().stream()
      .map(report -> toRow(report, masked))
      .toList();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("content", rows);
    result.put("totalElements", reports.getTotalElements());
    result.put("totalPages", reports.getTotalPages());
    result.put("page", currentPage);
    result.put("size", pageSize);
    return ResponseEntity.ok(result);
  }

  private Map<String, Object> toRow(CreditReport report, boolean masked) {
    BigDecimal loanBalance = report.getLoanBalance();
    BigDecimal attentionBalance = report.getAttentionBalance();
    BigDecimal badBalance = report.getBadBalance();

    // 历史个人报告没有把概要金额入库，查询时用明细兜底汇总
    if (!"CORP".equals(report.getReportType())
      && (loanBalance == null || attentionBalance == null || badBalance == null)) {
      CreditReport.ItemSummary summary = report.summarizeItems();
      if (loanBalance == null) {
        loanBalance = summary.loanBalance();
      }
      if (attentionBalance == null) {
        attentionBalance = summary.attentionBalance();
      }
      if (badBalance == null) {
        badBalance = summary.badBalance();
      }
    }

    Map<String, Object> row = new LinkedHashMap<>();
    row.put("id", report.getId());
    row.put("reportNo", report.getReportNo());
    row.put("reportTime", report.getReportTime());
    row.put("reportType", report.getReportType());
    row.put("name", report.getName());
    row.put("idType", report.getIdType());
    row.put("idNo", masked ? maskIdNo(report.getIdNo()) : report.getIdNo());
    row.put("zhongzhengCode", report.getZhongzhengCode());
    row.put("registeredCapital", report.getRegisteredCapital());
    row.put("businessStatus", report.getBusinessStatus());
    row.put("creditCardCount", report.getCreditCardCount());
    row.put("activeCreditCardCount", report.getActiveCreditCardCount());
    row.put("loanCount", report.getLoanCount());
    row.put("activeLoanCount", report.getActiveLoanCount());
    row.put("guaranteeForCompanyCount", report.getGuaranteeForCompanyCount());
    row.put("loanBalance", loanBalance);
    row.put("attentionBalance", attentionBalance);
    row.put("badBalance", badBalance);
    row.put("overdueAccountCount", report.getOverdueAccountCount());
    row.put("createUser", report.getCreateUser());
    row.put("createTime", report.getCreateTime());
    return row;
  }

  @DeleteMapping("/{id}")
  @RequiresPermissions(PERM_MANAGE)
  public ResponseEntity<Void> delete(@PathVariable("id") Long id) {
    CreditReport report = creditReportRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "征信报告不存在"));
    requireVisible(report);
    creditReportService.deleteReport(id);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/{id}")
  @RequiresPermissions(PERM_VIEW)
  @org.springframework.transaction.annotation.Transactional(readOnly = true)
  public ResponseEntity<Map<String, Object>> detail(@PathVariable("id") Long id) {
    CreditReport report = creditReportRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "征信报告不存在"));
    requireVisible(report);
    boolean masked = !canManage();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("id", report.getId());
    result.put("reportNo", report.getReportNo());
    result.put("reportTime", report.getReportTime());
    result.put("reportType", report.getReportType());
    result.put("name", report.getName());
    result.put("idType", report.getIdType());
    result.put("idNo", masked ? maskIdNo(report.getIdNo()) : report.getIdNo());
    result.put("zhongzhengCode", report.getZhongzhengCode());
    result.put("orgCode", report.getOrgCode());
    result.put("queryOrg", report.getQueryOrg());
    result.put("maritalStatus", report.getMaritalStatus());
    putCorporateProfile(result, report);
    result.put("creditCardCount", report.getCreditCardCount());
    result.put("activeCreditCardCount", report.getActiveCreditCardCount());
    result.put("loanCount", report.getLoanCount());
    result.put("activeLoanCount", report.getActiveLoanCount());
    result.put("guaranteeForCompanyCount", report.getGuaranteeForCompanyCount());
    result.put("guaranteeForPersonCount", report.getGuaranteeForPersonCount());
    result.put("overdueAccountCount", report.getOverdueAccountCount());
    result.put("overdue90Count", report.getOverdue90Count());
    result.put("createUser", report.getCreateUser());
    result.put("createTime", report.getCreateTime());
    result.put("items", report.getItems().stream().map(this::itemView).toList());
    return ResponseEntity.ok(result);
  }

  private void putCorporateProfile(Map<String, Object> result, CreditReport report) {
    result.put("economicType", report.getEconomicType());
    result.put("organizationType", report.getOrganizationType());
    result.put("enterpriseScale", report.getEnterpriseScale());
    result.put("industry", report.getIndustry());
    result.put("establishYear", report.getEstablishYear());
    result.put("regAddress", report.getRegAddress());
    result.put("officeAddress", report.getOfficeAddress());
    result.put("businessStatus", report.getBusinessStatus());
    result.put("registeredCapital", report.getRegisteredCapital());
    result.put("legalRepresentative", report.getLegalRepresentative());
    result.put("actualController", report.getActualController());
    result.put("mainShareholder", report.getMainShareholder());
    result.put("shareholderCount", report.getShareholderCount());
    result.put("creditOrgCount", report.getCreditOrgCount());
    result.put("firstCreditYear", report.getFirstCreditYear());
    result.put("unclosedOrgCount", report.getUnclosedOrgCount());
    result.put("loanBalance", report.getLoanBalance());
    result.put("guaranteeBalance", report.getGuaranteeBalance());
    result.put("recoveredBalance", report.getRecoveredBalance());
    result.put("attentionBalance", report.getAttentionBalance());
    result.put("badBalance", report.getBadBalance());
    result.put("unclosedAccountCount", report.getUnclosedAccountCount());
    result.put("unclosedBalance", report.getUnclosedBalance());
    result.put("nonCreditAccountCount", report.getNonCreditAccountCount());
    result.put("taxArrearsCount", report.getTaxArrearsCount());
    result.put("civilJudgmentCount", report.getCivilJudgmentCount());
    result.put("enforcementCount", report.getEnforcementCount());
    result.put("penaltyCount", report.getPenaltyCount());
    result.put("nonRevolvingTotal", report.getNonRevolvingTotal());
    result.put("nonRevolvingUsed", report.getNonRevolvingUsed());
    result.put("nonRevolvingAvailable", report.getNonRevolvingAvailable());
    result.put("revolvingTotal", report.getRevolvingTotal());
    result.put("revolvingUsed", report.getRevolvingUsed());
    result.put("revolvingAvailable", report.getRevolvingAvailable());
  }

  @GetMapping("/summary")
  @RequiresPermissions(PERM_VIEW)
  public ResponseEntity<Map<String, Object>> summary(@RequestParam("name") String name) {
    CreditSummary summary = aggregation.creditSummary(name == null ? "" : name.trim());
    if (summary == null) {
      return ResponseEntity.ok(Map.of("available", false));
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("available", true);
    result.put("reportId", summary.reportId());
    result.put("reportNo", summary.reportNo());
    result.put("reportTime", summary.reportTime());
    result.put("reportType", summary.reportType());
    result.put("name", summary.name());
    result.put("cardUsed", summary.cardUsed());
    result.put("loanBalance", summary.loanBalance());
    result.put("guaranteeBalance", summary.guaranteeBalance());
    result.put("guaranteeCount", summary.guaranteeCount());
    result.put("overdueCount", summary.overdueCount());
    result.put("attentionBalance", summary.attentionBalance());
    result.put("badBalance", summary.badBalance());
    result.put("query1m", summary.query1m());
    result.put("query3m", summary.query3m());
    result.put("query6m", summary.query6m());
    return ResponseEntity.ok(result);
  }

  private Map<String, Object> summaryOf(Long reportId, String name) {
    CreditSummary summary = aggregation.creditSummary(name);
    if (summary == null) {
      return Map.of("available", false, "reportId", reportId);
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("available", true);
    result.put("reportId", summary.reportId());
    result.put("cardUsed", summary.cardUsed());
    result.put("loanBalance", summary.loanBalance());
    result.put("guaranteeBalance", summary.guaranteeBalance());
    result.put("overdueCount", summary.overdueCount());
    result.put("attentionBalance", summary.attentionBalance());
    result.put("badBalance", summary.badBalance());
    return result;
  }

  private Map<String, Object> itemView(CreditReportItem item) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("id", item.getId());
    row.put("itemType", item.getItemType());
    row.put("itemNo", item.getItemNo());
    row.put("orgName", item.getOrgName());
    row.put("openDate", item.getOpenDate());
    row.put("queryDate", item.getQueryDate());
    row.put("expiryDate", item.getExpiryDate());
    row.put("closeDate", item.getCloseDate());
    row.put("productType", item.getProductType());
    row.put("currency", item.getCurrency());
    row.put("amount", item.getAmount());
    row.put("usedAmount", item.getUsedAmount());
    row.put("balance", item.getBalance());
    row.put("status", item.getStatus());
    row.put("riskClass", item.getRiskClass());
    row.put("overdueAmount", item.getOverdueAmount());
    row.put("overduePrincipal", item.getOverduePrincipal());
    row.put("overdueMonths", item.getOverdueMonths());
    row.put("lastRepayDate", item.getLastRepayDate());
    row.put("lastRepayAmount", item.getLastRepayAmount());
    row.put("lastRepayForm", item.getLastRepayForm());
    row.put("reportDate", item.getReportDate());
    row.put("tailNo", item.getTailNo());
    row.put("accountNo", item.getAccountNo());
    row.put("guaranteeCompanyName", item.getGuaranteeCompanyName());
    row.put("guaranteeCompanyIdNo", item.getGuaranteeCompanyIdNo());
    row.put("responsibilityType", item.getResponsibilityType());
    row.put("queryReason", item.getQueryReason());
    row.put("querySubject", item.getQuerySubject());
    row.put("rawSentence", item.getRawSentence());
    return row;
  }

  /** 组织数据隔离：越权访问直接拒绝，不返回任何报告内容 */
  private void requireVisible(CreditReport report) {
    if (!orgScope.canAccess(report.getOrgId())) {
      throw new BusinessException(CommonResultStatus.FORBIDDEN, "无权查看该信用报告");
    }
  }

  private boolean canManage() {
    UserinfoDTO user = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    return user != null && PermissionHelper.isPermitted(user.permissions(),
      new String[]{PERM_MANAGE}, Logical.OR);
  }

  private static String maskIdNo(String idNo) {
    if (idNo == null || idNo.length() < 8) {
      return idNo == null ? "" : "****";
    }
    return idNo.substring(0, 4) + "**********" + idNo.substring(idNo.length() - 4);
  }
}
