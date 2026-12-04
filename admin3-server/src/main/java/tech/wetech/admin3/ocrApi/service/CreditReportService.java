package tech.wetech.admin3.ocrApi.service;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.ocrApi.DocParserOcrAdapter;
import tech.wetech.admin3.ocrApi.DocParserOcrClient;
import tech.wetech.admin3.ocrApi.model.CreditReport;
import tech.wetech.admin3.ocrApi.model.CreditReportItem;
import tech.wetech.admin3.ocrApi.parser.CreditReportNativePdfParser;
import tech.wetech.admin3.ocrApi.repository.CreditReportItemRepository;
import tech.wetech.admin3.ocrApi.repository.CreditReportRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 征信报告入库服务：判重 + 保存。
 *
 * <p>判重规则：按 reportNo（报告编号）全局唯一。
 * 已存在则跳过，不做更新——征信报告是静态快照，同编号=同一份。
 */
@Repository
public class CreditReportService {

  private final CreditReportRepository creditReportRepository;
  private final CreditReportItemRepository creditReportItemRepository;

  public CreditReportService(CreditReportRepository creditReportRepository,
                             CreditReportItemRepository creditReportItemRepository) {
    this.creditReportRepository = creditReportRepository;
    this.creditReportItemRepository = creditReportItemRepository;
  }

  /** 原生文本层少于此字符数视为扫描件，走 OCR */
  private static final int MIN_TEXT_CHARS = 60;

  /**
   * 解析上传的征信报告：优先 PDFBox 原生文本层；无文本层（扫描件）时调用文档解析 OCR。
   *
   * @param bytes    上传的 PDF 原始字节
   * @param fileName 原始文件名（OCR 接口按扩展名判断文件类型）
   * @param password PDF 打开密码（可选）
   */
  public CreditReport parseUploadedPdf(byte[] bytes, String fileName, String password) throws IOException {
    Path temp = Files.createTempFile("credit-report-", ".pdf");
    try {
      Files.write(temp, bytes);
      CreditReport report = CreditReportNativePdfParser.parse(temp.toFile(),
        password == null ? "" : password);
      if (needsOcr(report)) {
        JSONObject parsed = DocParserOcrClient.parse(bytes, fileName);
        JSONArray pages = DocParserOcrAdapter.toLegacyPages(parsed);
        report = CreditReportNativePdfParser.parseOcrText(joinOcrText(pages), temp.toString());
      }
      return report;
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private static boolean needsOcr(CreditReport report) {
    if (report == null) {
      return true;
    }
    String text = report.getRawText();
    return text == null || text.replaceAll("\\s+", "").length() < MIN_TEXT_CHARS;
  }

  /** OCR 页面 JSON → 保留 HTML 表格的纯文本 */
  private static String joinOcrText(JSONArray pages) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < pages.length(); i++) {
      JSONArray words = pages.getJSONObject(i).optJSONArray("words_result");
      if (words == null) {
        continue;
      }
      for (int j = 0; j < words.length(); j++) {
        sb.append(words.getJSONObject(j).optString("words", "")).append('\n');
      }
    }
    return sb.toString();
  }

  /**
   * 导入征信报告，带判重。
   *
   * @return 保存成功的报告；reportNo 已存在则返回 null（skip）
   */
  @Transactional
  public CreditReport importReport(CreditReport report) {
    if (report.getReportNo() == null || report.getReportNo().isBlank()) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "未能识别报告编号，请确认文件为标准个人或企业信用报告");
    }
    Optional<CreditReport> existing = creditReportRepository.findByReportNo(report.getReportNo());
    if (existing.isPresent()) {
      System.out.println("  [判重跳过] 报告编号 " + report.getReportNo()
        + " 已存在（id=" + existing.get().getId() + "）");
      return null;
    }

    // 显式设置双向关联（虽然 addItem 里已经 set 了，但 save 前再走一遍更稳）
    for (CreditReportItem item : report.getItems()) {
      if (item.getCreditReport() == null) item.setCreditReport(report);
    }

    CreditReport saved = creditReportRepository.save(report);
    System.out.println("  [入库成功] 报告编号=" + saved.getReportNo()
      + "，类型=" + (saved.getReportType() == null ? "PERSONAL" : saved.getReportType())
      + "，主体=" + saved.getName()
      + "，证件号=" + saved.getIdNo()
      + "，明细 " + saved.getItems().size() + " 条"
      + "（信用卡=" + count(saved, "CREDIT_CARD")
      + "，贷款=" + count(saved, "LOAN")
      + "，担保=" + count(saved, "GUARANTEE")
      + "，机构查询=" + count(saved, "ORG_QUERY")
      + "，个人查询=" + count(saved, "PERSON_QUERY") + "）");
    return saved;
  }

  private int count(CreditReport r, String type) {
    return (int) r.getItems().stream().filter(i -> type.equals(i.getItemType())).count();
  }

  /**
   * 删除报告及其全部明细（CreditReport 对 items 配置了 cascade + orphanRemoval）。
   */
  @Transactional
  public void deleteReport(Long id) {
    CreditReport report = creditReportRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "征信报告不存在"));
    creditReportRepository.delete(report);
  }

  @Transactional(readOnly = true)
  public Optional<CreditReport> findByReportNo(String reportNo) {
    return creditReportRepository.findByReportNo(reportNo);
  }

  @Transactional(readOnly = true)
  public long countReportItems(Long reportId) {
    return creditReportItemRepository.countByReportId(reportId);
  }

  @Transactional(readOnly = true)
  public long countAll() {
    return creditReportRepository.count();
  }
}
