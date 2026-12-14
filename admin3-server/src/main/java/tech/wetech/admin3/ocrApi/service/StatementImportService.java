package tech.wetech.admin3.ocrApi.service;

import com.baidu.aip.ocr.AipOcr;
import java.math.BigDecimal;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.PasswordRequiredException;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.ocrApi.BankStatementParserFacade;
import tech.wetech.admin3.ocrApi.BaiduOcr;
import tech.wetech.admin3.ocrApi.DocParserOcrAdapter;
import tech.wetech.admin3.ocrApi.DocParserOcrClient;
import tech.wetech.admin3.ocrApi.model.BankStatement;
import tech.wetech.admin3.ocrApi.model.CreditReport;
import tech.wetech.admin3.ocrApi.parser.AbcCardNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.AbcHxNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.AbcPersonalNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.AlipayCsvStatementParser;
import tech.wetech.admin3.ocrApi.parser.BeibuGulfNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.BocCorporateNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.BocNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CcbDetailNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CcbLegacyNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CcbNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CebNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CibNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CmbCorporateNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CmbNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.CreditReportNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.ExcelStatementParser;
import tech.wetech.admin3.ocrApi.parser.GenericStatementParser;
import tech.wetech.admin3.ocrApi.parser.IcbcNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.IcbcOcrStatementParser;
import tech.wetech.admin3.ocrApi.parser.GlBankNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.GxrcbNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.LzyhNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.MinshengNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.MinshengPersonalNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.NativePdfStatementParser;
import tech.wetech.admin3.ocrApi.parser.PabNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.PsbcHistoryNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.PsbcNativePdfParser;
import tech.wetech.admin3.ocrApi.parser.WechatNativePdfParser;
import tech.wetech.admin3.sys.repository.UserRepository;
import tech.wetech.admin3.sys.service.StorageService;
import tech.wetech.admin3.sys.service.dto.StorageFileDTO;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 上传文件导入服务：自动判断 PDF 是原生文本层还是扫描件，然后选择解析链路并入库。
 *
 * <p>判断规则（{@link #looksScanned}）：
 * <ul>
 *   <li>文本层去空白后不足 60 字符 → 扫描件；</li>
 *   <li>平均每页不足 40 字符 → 扫描件（扫描件通常只有零星水印文字）；</li>
 *   <li>平均每页 300 字符以上 → 文本层（避免日期写法特殊时被误判）；</li>
 *   <li>其余情况：文本层中找不到任何日期 → 扫描件。</li>
 * </ul>
 *
 * <p>原生 PDF：PDFBox 抽文本 → 银行识别 → 对应原生解析器；
 * 扫描件：逐页渲染 200 DPI → 百度 OCR 表格接口（第 1 页追加通用 OCR 取户名）→ 对应解析器。
 */
@Service
public class StatementImportService {

  private static final Logger log = LoggerFactory.getLogger(StatementImportService.class);

  /** 扫描件 OCR 提供方：table=表格文字识别V2；doc-parser=文档解析（Unlimited-OCR） */
  @Value("${admin3.ocr.provider:table}")
  private String ocrProvider;

  /** doc-parser 原始解析结果存档目录；留空表示不存档 */
  @Value("${admin3.ocr.archive-dir:}")
  private String ocrArchiveDir;

  /** 同一份 PDF 已存档解析结果时是否直接复用（不再调用 OCR）；forceOcr=true 时跳过复用 */
  @Value("${admin3.ocr.reuse-cache:true}")
  private boolean ocrReuseCache;

  /** 原生 PDF 中小于此字符数视为扫描件 */
  private static final int MIN_TEXT_CHARS = 60;
  /** 原生 PDF 每页平均字符数下限 */
  private static final int MIN_CHARS_PER_PAGE = 40;
  /** 每页平均字符数达到该值即可判定为文本层（扫描件只会有零星水印文字） */
  private static final int DENSE_TEXT_CHARS_PER_PAGE = 300;
  /** 扫描件渲染 DPI */
  private static final int OCR_DPI = 300;
  /** 单个上传文件大小上限：50MB（与 spring.servlet.multipart.max-file-size 一致） */
  private static final long MAX_FILE_BYTES = 50L * 1024 * 1024;

  /**
   * 日期形式：2026-10-27 / 2026/10/27 / 2026年10月27日 / 20261027（农行个人流水用紧凑日期）。
   * 紧凑形式要求月份、日都合法，避免把账号里的数字误当日期。
   */
  private static final Pattern DATE = Pattern.compile(
    "(?:19|20)\\d{2}\\s*[-/年.]\\s*\\d{1,2}\\s*[-/月.]\\s*\\d{1,2}"
      + "|(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])");

  /** 支持的图片扩展名（JDK 自带 ImageIO 可解码的常见格式） */
  private static final List<String> IMAGE_EXTENSIONS =
    List.of(".jpg", ".jpeg", ".png", ".bmp", ".tif", ".tiff");

  /** 银行编码 → 展示名称（Excel 表头未写银行全称时补全） */
  private static final Map<String, String> BANK_NAMES = Map.ofEntries(
    Map.entry("ICBC", "中国工商银行"),
    Map.entry("PSBC", "中国邮政储蓄银行"),
    Map.entry("GXRCB", "广西农商联合银行"),
    Map.entry("ABCHX", "中国农业银行"),
    Map.entry("CCB", "中国建设银行"),
    Map.entry("BOC", "中国银行"),
    Map.entry("GLGMCZYH", "桂林国民村镇银行"),
    Map.entry("GLYH", "桂林银行"),
    Map.entry("GBB", "广西北部湾银行"),
    Map.entry("LZYH", "柳州银行"),
    Map.entry("CMBC", "中国民生银行"),
    Map.entry("CIB", "兴业银行"),
    Map.entry("CEB", "中国光大银行"),
    Map.entry("CMB", "招商银行"),
    Map.entry("PAB", "平安银行"),
    Map.entry("WECHAT", "微信支付"),
    Map.entry("ALIPAY", "支付宝"),
    Map.entry("GENERIC", "其他银行")
  );

  /** 银行关键字 → 银行编码（顺序敏感：先具体后泛指） */
  private static final Map<String, String> BANK_KEYWORDS = new LinkedHashMap<>();

  static {
    BANK_KEYWORDS.put("中国工商银行", "ICBC");
    BANK_KEYWORDS.put("工商银行", "ICBC");
    BANK_KEYWORDS.put("工行", "ICBC");
    BANK_KEYWORDS.put("平安银行", "PAB");
    BANK_KEYWORDS.put("中国邮政储蓄银行", "PSBC");
    BANK_KEYWORDS.put("邮政储蓄", "PSBC");
    BANK_KEYWORDS.put("邮储", "PSBC");
    BANK_KEYWORDS.put("桂林国民村镇银行", "GLGMCZYH");
    BANK_KEYWORDS.put("国民村镇银行", "GLGMCZYH");
    BANK_KEYWORDS.put("村镇银行", "GLGMCZYH");
    BANK_KEYWORDS.put("桂林银行", "GLYH");
    BANK_KEYWORDS.put("广西北部湾银行", "GBB");
    BANK_KEYWORDS.put("北部湾银行", "GBB");
    BANK_KEYWORDS.put("北部湾", "GBB");
    BANK_KEYWORDS.put("柳州银行", "LZYH");
    BANK_KEYWORDS.put("中国民生银行", "CMBC");
    BANK_KEYWORDS.put("民生银行", "CMBC");
    BANK_KEYWORDS.put("兴业银行", "CIB");
    BANK_KEYWORDS.put("兴业", "CIB");
    BANK_KEYWORDS.put("中国光大银行", "CEB");
    BANK_KEYWORDS.put("光大银行", "CEB");
    BANK_KEYWORDS.put("光大", "CEB");
    BANK_KEYWORDS.put("招商银行", "CMB");
    BANK_KEYWORDS.put("招行", "CMB");
    BANK_KEYWORDS.put("广西农商联合银行", "GXRCB");
    BANK_KEYWORDS.put("广西农村商业银行", "GXRCB");
    BANK_KEYWORDS.put("广西农商", "GXRCB");
    BANK_KEYWORDS.put("农商联合银行", "GXRCB");
    BANK_KEYWORDS.put("农村商业银行", "GXRCB");
    BANK_KEYWORDS.put("农商", "GXRCB");
    BANK_KEYWORDS.put("中国农业银行", "ABCHX");
    BANK_KEYWORDS.put("农业银行", "ABCHX");
    BANK_KEYWORDS.put("农行", "ABCHX");
    BANK_KEYWORDS.put("中国建设银行", "CCB");
    BANK_KEYWORDS.put("建设银行", "CCB");
    BANK_KEYWORDS.put("建行", "CCB");
    BANK_KEYWORDS.put("中国银行", "BOC");
    BANK_KEYWORDS.put("中行", "BOC");
    BANK_KEYWORDS.put("微信支付交易明细证明", "WECHAT");
    BANK_KEYWORDS.put("微信支付", "WECHAT");
    BANK_KEYWORDS.put("财付通", "WECHAT");
  }

  private final BankStatementService bankStatementService;
  private final BankStatementParserFacade parserFacade;
  private final StorageService storageService;
  private final UserRepository userRepository;
  private final CreditReportService creditReportService;

  public StatementImportService(BankStatementService bankStatementService,
                                BankStatementParserFacade parserFacade,
                                StorageService storageService,
                                UserRepository userRepository,
                                CreditReportService creditReportService) {
    this.bankStatementService = bankStatementService;
    this.parserFacade = parserFacade;
    this.storageService = storageService;
    this.userRepository = userRepository;
    this.creditReportService = creditReportService;
  }

  /**
   * 解析上传的流水文件并入库。
   *
   * @param file       上传的 PDF、Excel(.xlsx) 或图片（jpg/jpeg/png/bmp/tif/tiff）
   * @param bankCode   银行编码（可选，传了就不再自动识别）
   * @param forceOcr   仅对扫描件/图片有效（绕过 OCR 结果缓存重跑）；原生文本 PDF 永不调用 OCR
   * @param password   加密 PDF 的打开密码（可选）；为空且文件加密时提示用户输入
   */
  public ImportResult importStatement(MultipartFile file, String bankCode, boolean forceOcr,
                                      String password) throws IOException {
    if (file == null || file.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "上传文件为空");
    }
    // 与 multipart max-file-size=50MB 保持一致；配置被调大时这里仍能兜底
    if (file.getSize() > MAX_FILE_BYTES) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "单个文件不能超过 50MB，请压缩或拆分后再上传");
    }
    String originalName = file.getOriginalFilename();
    // 扩展名不可全信：小程序云通道（callContainer）在部分机型/网关下会把中文文件名转成乱码，
    // 甚至吞掉「.xls」的点号，按扩展名判断类型会直接判成「不支持的文件」。
    // 这里先用文件头魔数判断真实类型，再据此修正文件名，最后才分流到 Excel / PDF / 图片链路。
    String realKind = sniffFileKind(file);
    String fileName = resolveFileName(originalName, realKind);
    if (originalName == null || !fileName.equals(originalName)) {
      log.warn("上传文件名已按真实类型修正：原文件名={} 新文件名={} 真实类型={}",
        originalName, fileName, realKind);
      file = new InMemoryMultipartFile("file", fileName, file.getContentType(), file.getBytes());
    }
    String lowerName = fileName.toLowerCase(Locale.ROOT);
    boolean excel = lowerName.endsWith(".xlsx") || lowerName.endsWith(".xls");
    boolean image = IMAGE_EXTENSIONS.stream().anyMatch(lowerName::endsWith);
    boolean csv = lowerName.endsWith(".csv");
    if (!excel && !image && !csv && !lowerName.endsWith(".pdf")) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "仅支持 PDF、Excel(.xls/.xlsx)、支付宝账单 CSV 或图片（jpg/jpeg/png/bmp/tif/tiff）文件，当前文件：" + fileName);
    }
    if (excel) {
      return importExcel(file, bankCode);
    }
    if (csv) {
      return importAlipayCsv(file);
    }

    byte[] fileBytes = file.getBytes();
    // 图片没有文本层：先归一化成单页 PDF，复用「扫描件 → OCR」链路；
    // 入库仍保存原始图片，OCR 提交时用 .pdf 文件名（文档解析按扩展名判断文件类型）
    byte[] pdfBytes = image ? imageToPdf(fileBytes) : fileBytes;
    String ocrFileName = image ? stripExtension(fileName) + ".pdf" : fileName;
    // 图片转 PDF 时 PDFBox 会写入运行时元数据，同一张图两次转换字节不一致，
    // 因此图片的解析结果缓存键取原始文件内容哈希
    String cacheKey = image ? sha256Hex(fileBytes) : null;

    String pdfText = "";
    int pageCount = 1;
    // 下游 OCR / 原生解析都需重新打开 PDF：加密文件在此解密出一份明文副本，
    // 原始上传文件仍按原样入库，便于用户日后凭密码下载查看
    byte[] workingBytes = pdfBytes;
    if (!image) {
      try (PDDocument doc = PDDocument.load(pdfBytes, password == null ? "" : password)) {
        pageCount = doc.getNumberOfPages();
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setSortByPosition(true);
        pdfText = stripper.getText(doc);
        if (doc.isEncrypted()) {
          doc.setAllSecurityToBeRemoved(true);
          try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.save(out);
            workingBytes = out.toByteArray();
          }
        }
      } catch (InvalidPasswordException e) {
        boolean hasPassword = password != null && !password.isBlank();
        // 专用异常：异步任务据此返回 PASSWORD_REQUIRED / PASSWORD_INVALID 稳定码
        throw new PasswordRequiredException(hasPassword,
          hasPassword ? "PDF 打开密码错误，请重新输入" : "该 PDF 已加密，请输入打开密码后重试");
      } catch (IOException e) {
        throw new BusinessException(CommonResultStatus.PARAM_ERROR,
          "PDF 读取失败（文件可能已损坏）：" + e.getMessage());
      }
    }

    // 有文本层时可直接判断是不是信用报告；扫描件文本层为空（本文件 9 页 0 字符），
    // 只能等 OCR 拿到标题后再判断，见下方 OCR 分支。
    boolean scanned = image || looksScanned(pdfText, pageCount);
    if (!image && !scanned && isCreditReport(pdfText, fileName)) {
      return importCreditReport(workingBytes, fileName, password);
    }

    String code = detectBankCode(bankCode, headerTextOf(pdfText), fileName);
    // 农行超级柜台流水正文不带银行名称，仅靠标题版式识别（见 isAbcCardStatement）
    if (code == null && isAbcCardStatement(pdfText)) {
      code = "ABCHX";
    }
    // 农行对公「账户明细」同样不打印本行名称，按表头组合兜底识别
    if (code == null && isAbcAccountDetailStatement(pdfText)) {
      code = "ABCHX";
    }
    // 招行企业银行流水正文不含「招商银行」字样（只有图片 logo），按借贷分列表头兜底识别
    if (code == null && isCmbCorporateStatement(pdfText)) {
      code = "CMB";
    }
    // 约束：原生文本 PDF 永不调用 OCR。只有图片/无文本层扫描件才走 OCR；
    // forceOcr 仅用于扫描件重跑（绕过 OCR 结果缓存），对原生文本 PDF 直接忽略
    boolean needOcr = scanned;
    if (forceOcr && !needOcr) {
      log.info("文件 {} 有完整文本层，忽略 forceOcr，按原生文本解析", fileName);
    }

    BankStatementDTO dto;
    String mode;
    List<String> genericWarnings = new ArrayList<>();
    if (needOcr) {
      JSONArray pages = ocrPages(workingBytes, ocrFileName, forceOcr, cacheKey);
      String ocrText = joinOcrWords(pages);
      // 扫描件信用报告没有文本层，只能从 OCR 文本识别「信用报告 / 征信报告」标题；
      // 命中后直接用本次 OCR 结果解析报告，不再重复调用 OCR。
      if (isCreditReport(ocrText, fileName)) {
        log.info("上传文件 {} 经 OCR 识别为信用报告，转报告解析链路", fileName);
        return importCreditReportFromOcrText(ocrText, fileName);
      }
      // OCR 词序更接近页面版式，用它重新识别一次银行，识别不到再沿用文本层结果
      String ocrCode = detectBankCode(null, ocrText, fileName);
      if (ocrCode != null) {
        code = ocrCode;
      }
      dto = parseOcrWithTableFallback(code, pages, workingBytes, fileName, genericWarnings);
      if (code == null) {
        code = GenericStatementParser.BANK_CODE;
      }
      mode = "OCR";
      log.info("上传文件 {} 判定为扫描件或图片，OCR 解析，银行={}", fileName, code);
    } else {
      BankStatementDTO specific = null;
      // 招行对公版式常不打印户名/账号，仅这一条链路允许用占位账户兜底入库
      boolean cmbCorporate = "CMB".equals(code) && isCmbCorporateStatement(pdfText);
      if (code != null) {
        try {
          specific = parseNativePdf(code, workingBytes);
        } catch (RuntimeException | IOException e) {
          log.warn("银行 {} 的专用原生解析失败，回退通用解析：{}", code, e.getMessage());
        }
      }
      if (specific != null && cmbCorporate) {
        applyCmbCorporatePlaceholder(specific, genericWarnings);
      }
      Quality specificQuality = specific == null ? null : qualityOf(specific);
      if (specificQuality != null && specificQuality.usable()) {
        dto = specific;
      } else {
        // 本次不调用 OCR：文本层解析失败只走通用文本解析，失败则直接提示
        GenericStatementParser.Result generic = parseGenericNative(workingBytes);
        String failure = code == null
          ? "该 PDF 未包含银行名称，无法自动识别，请在上传时手动选择银行"
            + "（ICBC/PSBC/GXRCB/ABCHX/CCB/BOC/GLGMCZYH/GLYH/GBB/LZYH/CMBC/CIB/CEB/CMB/PAB/WECHAT）。"
          : "暂不支持该银行的原生 PDF 解析：" + code + "。";
        dto = adoptGeneric(generic, specificQuality, genericWarnings, failure);
        if (code == null) {
          code = GenericStatementParser.BANK_CODE;
        }
      }
      mode = "NATIVE";
      log.info("上传文件 {} 判定为原生 PDF，银行={}", fileName, code);
    }
    fillBankNameFallback(dto, code);

    // 入库保存用户上传的原始文件（图片存图片，PDF 存 PDF）
    return persist(mode, code, dto, fileBytes, file, genericWarnings);
  }

  /**
   * 有文本层的信用报告 PDF 入库：优先原生解析，文本层缺失时由报告服务自动补 OCR。
   *
   * @param pdfBytes 已解密的 PDF 明文字节
   */
  private ImportResult importCreditReport(byte[] pdfBytes, String fileName, String password)
    throws IOException {
    try {
      CreditReport report = creditReportService.parseUploadedPdf(pdfBytes, fileName, password);
      return saveCreditReport(report, fileName);
    } catch (IOException e) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "文件解析失败：" + e.getMessage());
    }
  }

  /** 扫描件信用报告入库：直接复用流水链路刚拿到的 OCR 文本，避免重复调用 OCR */
  private ImportResult importCreditReportFromOcrText(String ocrText, String fileName) {
    CreditReport report = CreditReportNativePdfParser.parseOcrText(ocrText, fileName);
    return saveCreditReport(report, fileName);
  }

  /** 信用报告统一入库：按报告编号判重，不产生流水数据 */
  private ImportResult saveCreditReport(CreditReport report, String fileName) {
    if (report == null || report.getReportNo() == null || report.getReportNo().isBlank()) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "文件解析失败，请确认文件内容完整后重试");
    }
    // 报告归属上传人所在组织，列表/明细按组织范围隔离
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    if (currentUser != null && currentUser.userId() != null) {
      userRepository.findOrgIdByUserId(currentUser.userId()).ifPresent(report::setOrgId);
    }
    CreditReport saved = creditReportService.importReport(report);
    boolean duplicated = saved == null;
    CreditReport result = duplicated ? report : saved;
    Long reportId = saved != null
      ? saved.getId()
      : creditReportService.findByReportNo(result.getReportNo()).map(CreditReport::getId).orElse(null);
    log.info("上传文件 {} 识别为信用报告，报告编号={}，{}", fileName, result.getReportNo(),
      duplicated ? "报告已存在，未重复入库" : "已解析入库");
    return new ImportResult(
      "CREDIT_REPORT", null, null, null, result.getName(), null, null, null,
      0, null, null, null, null, duplicated, false, List.of(),
      "CREDIT_REPORT", result.getReportNo(), result.getName(), result.getItems().size(), reportId);
  }

  /** 通用解析的固定提示：说明这不是该银行的专用解析结果 */
  private static final String GENERIC_NOTICE =
    "已使用通用兜底解析（未命中该银行专用解析器），请重点核对银行、账号、金额方向与对方信息";

  /** 招行对公流水（企业银行版式）未打印户名/账号时的入库占位，保证可正常入库并在列表区分 */
  private static final String CMB_CORPORATE_PLACEHOLDER = "默认账户1";

  /** 解析结果质量：字段完整度 + 余额勾稽，是「专用转通用」和「是否允许入库」的判断依据 */
  private record Quality(boolean empty, boolean missingAccount, boolean missingHolder,
                         boolean dateAndAmountOk, int breaks, int total, List<String> details) {

    boolean headerMissing() {
      return missingAccount || missingHolder;
    }

    /** 专用解析结果是否可直接采用：有明细、账号户名齐全、日期金额齐全、余额勾稽全通过 */
    boolean usable() {
      return !empty && !headerMissing() && dateAndAmountOk && breaks == 0;
    }
  }

  private Quality qualityOf(BankStatementDTO dto) {
    if (dto == null || dto.getTransactions() == null || dto.getTransactions().isEmpty()) {
      return new Quality(true, true, true, false, 0, 0, List.of());
    }
    List<TransactionDTO> txs = dto.getTransactions();
    StatementHeader header = dto.getHeader();
    boolean missingAccount = header == null || header.getAccountNo() == null
      || header.getAccountNo().isBlank();
    boolean missingHolder = header == null || header.getAccountHolder() == null
      || header.getAccountHolder().isBlank();
    long withDate = txs.stream().filter(t -> t.getTransDate() != null).count();
    long withAmount = txs.stream().filter(t -> t.getAmount() != null).count();
    int total = txs.size();
    boolean dateAndAmountOk = withDate * 10 >= total * 9 && withAmount * 10 >= total * 9;

    BigDecimal tolerance = new BigDecimal("0.01");
    List<String> details = new ArrayList<>();
    int breaks = 0;
    // 倒序流水（最新在前）用「上一笔余额 - 上一笔金额」推算
    boolean descending = txs.get(0).getTransDate() != null
      && txs.get(total - 1).getTransDate() != null
      && txs.get(0).getTransDate().isAfter(txs.get(total - 1).getTransDate());
    for (int i = 1; i < total; i++) {
      TransactionDTO prev = txs.get(i - 1);
      TransactionDTO current = txs.get(i);
      if (prev.getBalance() == null || current.getBalance() == null
        || prev.getAmount() == null || current.getAmount() == null) {
        continue;
      }
      BigDecimal forward = prev.getBalance().add(current.getAmount());
      BigDecimal backward = prev.getBalance().subtract(prev.getAmount());
      boolean forwardOk = forward.subtract(current.getBalance()).abs().compareTo(tolerance) <= 0;
      boolean backwardOk = backward.subtract(current.getBalance()).abs().compareTo(tolerance) <= 0;
      if (forwardOk || backwardOk) {
        continue;
      }
      breaks++;
      if (details.size() < 5) {
        BigDecimal expected = descending ? backward : forward;
        details.add(String.format("第 %s 笔（%s，金额 %s）按上一笔推算余额应为 %s，实际 %s",
          current.getSeqNo() == null ? String.valueOf(i + 1) : current.getSeqNo(),
          current.getTransDate() == null ? "日期未知" : current.getTransDate(),
          current.getAmount().setScale(2, java.math.RoundingMode.HALF_UP),
          expected.setScale(2, java.math.RoundingMode.HALF_UP),
          current.getBalance().setScale(2, java.math.RoundingMode.HALF_UP)));
      }
    }
    return new Quality(false, missingAccount, missingHolder, dateAndAmountOk, breaks, total, details);
  }

  /**
   * 采用通用解析结果。核心字段不足直接拒绝；余额勾稽不通过一律阻断入库（不提供忽略入口）。
   */
  private BankStatementDTO adoptGeneric(GenericStatementParser.Result generic, Quality specificQuality,
                                        List<String> warnings, String failurePrefix) {
    BankStatementDTO parsed = generic.getDto();
    Quality quality = qualityOf(parsed);
    if (quality.empty() || !quality.dateAndAmountOk()) {
      // 专用解析已取到明细但余额不通，优先把专用解析的断裂明细告诉用户
      if (specificQuality != null && !specificQuality.empty() && specificQuality.breaks() > 0) {
        throw balanceBlocked(specificQuality, true);
      }
      throw new BusinessException(CommonResultStatus.FAIL,
        failurePrefix + "通用解析未成功："
          + (generic.getReason() == null ? "字段识别完整度不足" : generic.getReason()));
    }
    if (quality.headerMissing()) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "通用解析已识别到 " + quality.total() + " 笔明细，但未能识别"
          + (quality.missingAccount() && quality.missingHolder() ? "账号与户名"
          : quality.missingAccount() ? "账号" : "户名")
          + "，无法入库；请手动选择银行或补充信息后重试");
    }
    if (quality.breaks() > 0) {
      BusinessException blocked = balanceBlocked(quality, false);
      // 文件自身声明的合计/字段完整度也可能对不上，一并告知
      if (generic.getReason() != null && !generic.getReason().contains("余额勾稽")) {
        throw new BusinessException(CommonResultStatus.FAIL,
          blocked.getMessage() + "另外：" + generic.getReason() + "。");
      }
      throw blocked;
    }
    warnings.add(GENERIC_NOTICE);
    warnings.addAll(generic.getWarnings());
    return parsed;
  }

  /** 余额校验未通过的阻断错误：列出断裂位置，提示核对后重新上传 */
  private BusinessException balanceBlocked(Quality quality, boolean fromSpecificParser) {
    String source = fromSpecificParser ? "该银行专用解析" : "通用解析";
    return new BusinessException(CommonResultStatus.FAIL,
      "余额校验未通过，" + source + "结果已停止入库：共 " + quality.breaks() + " 处余额不连续（明细 "
        + quality.total() + " 笔）。" + String.join("；", quality.details())
        + (quality.breaks() > quality.details().size() ? "；…" : "")
        + "。请核对原始账单后重新上传。");
  }

  /** 通用解析取不到银行名称时，按用户选择或通用编码补一个展示名 */
  private void fillBankNameFallback(BankStatementDTO dto, String code) {
    if (dto == null || dto.getHeader() == null) {
      return;
    }
    if (dto.getHeader().getBankName() != null && !dto.getHeader().getBankName().isBlank()) {
      return;
    }
    String name = code == null ? null : BANK_NAMES.get(code);
    if (name == null && GenericStatementParser.BANK_CODE.equals(code)) {
      name = "其他银行";
    }
    dto.getHeader().setBankName(name == null ? "其他银行" : name);
  }

  private GenericStatementParser.Result parseGenericNative(byte[] pdfBytes) throws IOException {
    File tmp = Files.createTempFile("statement-generic-", ".pdf").toFile();
    try {
      Files.write(tmp.toPath(), pdfBytes);
      return GenericStatementParser.parseNative(tmp);
    } finally {
      Files.deleteIfExists(tmp.toPath());
    }
  }

  // ==================== 文件真实类型识别 ====================

  /** 无点号的扩展名：被网关/机型吞掉点号时（如「…流水xls」）用来补回 */
  private static final List<String> BARE_EXTENSIONS =
    List.of("xlsx", "xls", "pdf", "jpeg", "jpg", "png", "bmp", "tiff", "tif");

  /** 文件头魔数判断真实类型；无法识别返回 null（仍按扩展名兜底） */
  private static String sniffFileKind(MultipartFile file) {
    byte[] h;
    try (InputStream in = file.getInputStream()) {
      h = in.readNBytes(8);
    } catch (IOException e) {
      return null;
    }
    if (startsWith(h, 0x25, 0x50, 0x44, 0x46)) {
      return "pdf"; // %PDF
    }
    if (startsWith(h, 0x50, 0x4B, 0x03, 0x04)) {
      return "xlsx"; // PK..（zip 容器，OOXML）
    }
    if (startsWith(h, 0xD0, 0xCF, 0x11, 0xE0)) {
      return "xls"; // OLE2 复合文档（BIFF8）
    }
    if (startsWith(h, 0xFF, 0xD8, 0xFF)) {
      return "jpg";
    }
    if (startsWith(h, 0x89, 0x50, 0x4E, 0x47)) {
      return "png";
    }
    if (startsWith(h, 0x42, 0x4D)) {
      return "bmp";
    }
    if (startsWith(h, 0x49, 0x49, 0x2A, 0x00) || startsWith(h, 0x4D, 0x4D, 0x00, 0x2A)) {
      return "tif";
    }
    return null;
  }

  private static boolean startsWith(byte[] bytes, int... head) {
    if (bytes == null || bytes.length < head.length) {
      return false;
    }
    for (int i = 0; i < head.length; i++) {
      if ((bytes[i] & 0xFF) != head[i]) {
        return false;
      }
    }
    return true;
  }

  /**
   * 按真实类型修正文件名：还原被错误解码的中文文件名，并补齐/纠正扩展名。
   * 内容类型识别不出来（或扩展名与内容一致）时原样返回，不做猜测。
   */
  private static String resolveFileName(String original, String realKind) {
    String name = repairMojibake(original == null ? "" : original.trim());
    if (name.isEmpty()) {
      name = "statement";
    }
    if (realKind == null) {
      return name;
    }
    String lower = name.toLowerCase(Locale.ROOT);
    if (extensionMatches(lower, realKind)) {
      return name;
    }
    String base = name;
    // 已有扩展名但与内容不符：丢掉不可信的扩展名
    int dot = lower.lastIndexOf('.');
    if (dot > 0 && BARE_EXTENSIONS.contains(lower.substring(dot + 1))) {
      base = name.substring(0, dot);
    } else {
      // 扩展名被吞掉点号：「…流水xls」→ 去掉裸扩展名后再补
      for (String bare : BARE_EXTENSIONS) {
        if (lower.endsWith(bare)) {
          base = name.substring(0, name.length() - bare.length());
          break;
        }
      }
    }
    return base + "." + realKind;
  }

  private static boolean extensionMatches(String lowerName, String kind) {
    return switch (kind) {
      case "jpg" -> lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg");
      case "tif" -> lowerName.endsWith(".tif") || lowerName.endsWith(".tiff");
      default -> lowerName.endsWith("." + kind);
    };
  }

  /**
   * 还原「UTF-8 字节被当成 ISO-8859-1 / GBK 解码」的文件名乱码。
   * 仅在还原结果更短、且包含中文时采用，避免误改正常文件名。
   */
  private static String repairMojibake(String name) {
    if (name.isEmpty() || name.chars().allMatch(c -> c < 0x80) || name.indexOf('\uFFFD') >= 0) {
      return name;
    }
    for (String wrong : new String[]{"ISO-8859-1", "GBK"}) {
      try {
        String fixed = new String(name.getBytes(wrong), StandardCharsets.UTF_8);
        if (fixed.indexOf('\uFFFD') < 0
          && fixed.length() < name.length()
          && fixed.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF)) {
          return fixed;
        }
      } catch (Exception ignored) {
        // 该字符集不可用或不匹配，继续尝试下一种
      }
    }
    return name;
  }

  /**
   * 解析上传的 Excel(.xls/.xlsx) 流水并入库：
   * 自动识别表头，表头信息区的户名/账号/账期沿用与 PDF 相同的校验规则。
   */
  private ImportResult importExcel(MultipartFile file, String bankCode) throws IOException {
    String fileName = file.getOriginalFilename();
    byte[] bytes = file.getBytes();
    String suffix = fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".xls") ? ".xls" : ".xlsx";
    File tmp = Files.createTempFile("statement-", suffix).toFile();
    BankStatementDTO dto;
    try {
      Files.write(tmp.toPath(), bytes);
      dto = ExcelStatementParser.parse(tmp, fileName);
    } finally {
      Files.deleteIfExists(tmp.toPath());
    }

    String code = detectBankCode(bankCode, dto.getRawOcrText(), fileName);
    if (code == null) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "未能从 Excel 中识别银行名称，请在上传时手动选择银行（ICBC/PSBC/GXRCB/ABCHX/CCB/BOC/GLGMCZYH/GLYH/GBB/LZYH/CMBC/CIB/CEB/CMB/WECHAT）");
    }
    StatementHeader header = dto.getHeader();
    if (header.getBankName() == null || header.getBankName().isBlank()) {
      header.setBankName(BANK_NAMES.getOrDefault(code, code));
    }
    log.info("上传文件 {} 为 Excel，银行={}", fileName, code);
    return persist("EXCEL", code, dto, bytes, file, List.of());
  }

  /**
   * 支付宝导出的交易明细 CSV：固定归属 ALIPAY。
   *
   * <p>不走银行名识别——正文里大量「支付宝/余额宝」字样会把文件误判成某家银行；
   * 账号取第 2 行「账号:[...]」，户名取尾部「用户:xxx」。
   */
  private ImportResult importAlipayCsv(MultipartFile file) throws IOException {
    String fileName = file.getOriginalFilename();
    byte[] bytes = file.getBytes();
    BankStatementDTO dto;
    try {
      dto = AlipayCsvStatementParser.parse(bytes, fileName);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, e.getMessage());
    }
    String code = "ALIPAY";
    StatementHeader header = dto.getHeader();
    if (header.getBankName() == null || header.getBankName().isBlank()) {
      header.setBankName(BANK_NAMES.getOrDefault(code, code));
    }
    StatementSummary summary = dto.getSummary();
    log.info("上传文件 {} 为支付宝 CSV，明细 {} 笔，收入 {} 笔/{}，支出 {} 笔/{}",
      fileName, dto.getTransactions().size(),
      summary.getIncomeCount(), summary.getTotalIncome(),
      summary.getExpenseCount(), summary.getTotalExpense());
    return persist("CSV", code, dto, bytes, file, List.of());
  }

  /**
   * 校验并入库，PDF 与 Excel 共用，保证两条链路的判重、合并、校验口径一致。
   *
   * @param extraWarnings 通用兜底解析等上游产生的提示，与字段校验提示一起返回给用户
   */
  private ImportResult persist(String mode, String code, BankStatementDTO dto,
                               byte[] fileBytes, MultipartFile file,
                               List<String> extraWarnings) {
    String fileName = StatementFieldGuard.limitFileName(file.getOriginalFilename());
    // 户名是流水单的必备标识：缺失时直接拒绝，不做「仅按账号入库」的放宽。
    // 校验发生在写库/存文件之前，因此不会留下半成品流水单。
    StatementHeader header = dto.getHeader();
    String accountNo = header == null ? null : header.getAccountNo();
    String accountHolder = header == null ? null : header.getAccountHolder();
    boolean lackAccountNo = isBlankField(accountNo, "账号", "卡号", "账号/户名", "账号／户名");
    boolean lackHolder = isBlankField(accountHolder, "户名", "户 名", "账号/户名", "账号／户名");
    if (lackHolder) {
      String missing = lackAccountNo ? "户名和账号" : "户名";
      throw new BusinessException(CommonResultStatus.FAIL,
        "文件中缺少" + missing + "，无法导入。请确认上传的是完整账单（需包含户名）");
    }
    if (lackAccountNo) {
      boolean noTransactions = dto.getTransactions() == null || dto.getTransactions().isEmpty();
      // 区分「版式不支持」与「文件本身缺信息」：前者一条明细都没解析出来
      String message = noTransactions
        ? "已识别银行，但该文件版式暂不支持自动解析（未提取到账号），请把样本反馈给管理员补充解析规则"
        : "文件中缺少账号，无法导入。请确认上传的是完整账单";
      throw new BusinessException(CommonResultStatus.FAIL, message);
    }

    List<TransactionDTO> transactions = dto.getTransactions();
    if (transactions == null || transactions.isEmpty()) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "未解析到任何交易明细，请确认文件版式，或尝试 forceOcr=true 强制 OCR");
    }

    // 入库前先做列长度保护（截断提示排在前面，避免被其它校验提示挤掉），再做一致性校验
    List<String> warnings = new ArrayList<>();
    if (extraWarnings != null && !extraWarnings.isEmpty()) {
      warnings.addAll(extraWarnings);
    }
    warnings.addAll(StatementFieldGuard.sanitize(dto));
    warnings.addAll(validateStatement(dto));

    // 同账号同账期可能是同一份流水的另一页：按交易指纹合并，而不是判重跳过
    Optional<BankStatement> sameStatement = bankStatementService.findSameStatement(code, dto.getHeader());
    int beforeCount = sameStatement.map(s -> s.getTransactionCount() == null ? 0 : s.getTransactionCount())
      .orElse(0);
    boolean overlapping = sameStatement.isEmpty()
      && bankStatementService.hasOverlappingStatement(code, dto.getHeader());
    String sourceKey = null;
    if (sameStatement.isEmpty() && !overlapping) {
      // 分类 + 上传日期目录：原生 PDF / OCR / Excel 分开，文件名带银行与账号尾号便于回溯
      StorageFileDTO stored = storageService.store(
        null, storageCategory(mode), code + "_" + accountTail(header.getAccountNo()),
        new java.io.ByteArrayInputStream(fileBytes), file.getSize(), file.getContentType(), fileName);
      sourceKey = stored.getKey();
    }
    Long orgId = null;
    String orgName = null;
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    if (currentUser != null && currentUser.userId() != null) {
      orgId = userRepository.findOrgIdByUserId(currentUser.userId()).orElse(null);
      if (orgId != null) {
        orgName = userRepository.findOrgNameByUserId(currentUser.userId()).orElse(null);
      }
    }
    BankStatement saved = bankStatementService.importStatement(code, dto, fileName, sourceKey, orgId, orgName);
    int afterCount = saved.getTransactionCount() == null ? transactions.size() : saved.getTransactionCount();
    int added = Math.max(0, afterCount - beforeCount);
    // 同一页重复上传：无新增明细；不同页：合并成功并新增明细
    boolean duplicated = sameStatement.isPresent() && added == 0;
    boolean merged = overlapping || (sameStatement.isPresent() && added > 0);

    StatementSummary summary = dto.getSummary();
    return new ImportResult(
      mode,
      code,
      header == null ? null : header.getBankName(),
      header == null ? null : header.getAccountNo(),
      header == null ? null : header.getAccountHolder(),
      header == null ? null : header.getStartDate(),
      header == null ? null : header.getEndDate(),
      saved.getId(),
      saved.getTransactionCount() == null ? transactions.size() : saved.getTransactionCount(),
      summary == null ? null : summary.getTotalIncome(),
      summary == null ? null : summary.getIncomeCount(),
      summary == null ? null : summary.getTotalExpense(),
      summary == null ? null : summary.getExpenseCount(),
      duplicated,
      merged,
      warnings,
      "STATEMENT",
      null,
      null,
      null,
      null
    );
  }

  /**
   * 原始文件的存储分类：原生 PDF / 扫描件 OCR / Excel 分目录存放。
   */
  private String storageCategory(String mode) {
    if ("OCR".equals(mode)) {
      return StorageService.CATEGORY_STATEMENT_OCR;
    }
    if ("EXCEL".equals(mode)) {
      return StorageService.CATEGORY_STATEMENT_EXCEL;
    }
    return StorageService.CATEGORY_STATEMENT_NATIVE;
  }

  /**
   * 文件名前缀用的账号尾号（保留字母数字，取后 4 位），便于按账号回溯文件。
   */
  private String accountTail(String accountNo) {
    if (accountNo == null) {
      return "unknown";
    }
    String cleaned = accountNo.replaceAll("[^0-9A-Za-z]", "");
    if (cleaned.isEmpty()) {
      return "unknown";
    }
    return cleaned.length() <= 4 ? cleaned : cleaned.substring(cleaned.length() - 4);
  }

  /**
   * 判断明细是否为倒序（最新在前）。优先比首末交易日期，日期相同则比序号。
   */
  private boolean isDescending(List<TransactionDTO> list) {
    TransactionDTO first = null;
    TransactionDTO last = null;
    for (TransactionDTO tx : list) {
      if (first == null && tx.getTransDate() != null) {
        first = tx;
      }
      if (tx.getTransDate() != null) {
        last = tx;
      }
    }
    if (first == null || last == null) {
      first = list.get(0);
      last = list.get(list.size() - 1);
    }
    if (first.getTransDate() != null && last.getTransDate() != null
      && !first.getTransDate().equals(last.getTransDate())) {
      return first.getTransDate().isAfter(last.getTransDate());
    }
    Integer firstSeq = first.getSeqNo();
    Integer lastSeq = last.getSeqNo();
    return firstSeq != null && lastSeq != null && firstSeq > lastSeq;
  }

  /**
   * 判断字段在去掉标签前缀后是否为空，如 "账号：" 视为空，"账号：6228" 视为有值。
   */
  private boolean isBlankField(String value, String... labels) {
    if (value == null) {
      return true;
    }
    String v = value.trim();
    for (String label : labels) {
      if (v.startsWith(label)) {
        v = v.substring(label.length()).replaceFirst("^[\\s:：/／]+", "").trim();
      }
    }
    return v.isEmpty();
  }

  /**
   * 解析结果一致性校验。
   * <p>1）余额勾稽：正向流水「上一笔余额 + 本笔金额 = 本笔余额」，
   * 倒序流水（新→旧）「上一笔余额 − 上一笔金额 = 本笔余额」，断裂说明漏行或金额识别错误；
   * <p>2）汇总对账：明细累计收支与表头汇总值比对。
   *
   * @return 警告信息列表（空表示校验通过）
   */
  private List<String> validateStatement(BankStatementDTO dto) {
    List<String> warnings = new ArrayList<>();
    List<TransactionDTO> list = dto.getTransactions();
    if (list == null || list.isEmpty()) {
      return warnings;
    }
    BigDecimal tolerance = new BigDecimal("0.01");
    // 部分银行导出的明细是倒序（最新在前），勾稽公式要用反推
    boolean descending = isDescending(list);

    // ========== 1. 余额勾稽 ==========
    TransactionDTO prev = null;
    int broken = 0;
    for (TransactionDTO tx : list) {
      if (prev != null && prev.getBalance() != null && tx.getBalance() != null
        && tx.getAmount() != null && prev.getAmount() != null) {
        BigDecimal forward = prev.getBalance().add(tx.getAmount());
        BigDecimal backward = prev.getBalance().subtract(prev.getAmount());
        // 正向、倒序两种勾稽只要有一种成立就认为这一对是连续的，
        // 避免同一文件内日期并列或局部乱序造成误判
        boolean forwardOk = forward.subtract(tx.getBalance()).abs().compareTo(tolerance) <= 0;
        boolean backwardOk = backward.subtract(tx.getBalance()).abs().compareTo(tolerance) <= 0;
        if (!forwardOk && !backwardOk) {
          BigDecimal expected = descending ? backward : forward;
          broken++;
          if (broken <= 3) {
            warnings.add(String.format("第 %s 笔（%s）余额不连续：按上一笔推算应为 %s，实际 %s",
              tx.getSeqNo() == null ? "?" : tx.getSeqNo(),
              tx.getTransDate() == null ? "-" : tx.getTransDate(),
              expected.setScale(2, java.math.RoundingMode.HALF_UP),
              tx.getBalance().setScale(2, java.math.RoundingMode.HALF_UP)));
          }
        }
      }
      prev = tx;
    }
    if (broken > 3) {
      warnings.add("共 " + broken + " 处余额不连续，可能存在漏行、多行或金额识别错误");
    }

    // ========== 2. 汇总对账 ==========
    StatementSummary summary = dto.getSummary();
    if (summary != null) {
      BigDecimal income = BigDecimal.ZERO;
      BigDecimal expense = BigDecimal.ZERO;
      int mappedNeutral = 0;
      for (TransactionDTO tx : list) {
        if (tx.getAmount() == null) {
          continue;
        }
        // 仍有未映射的「其他」时不参与收支合计（direction 已按业务口径映射的行正常计入）
        if ("其他".equals(tx.getDirection())) {
          continue;
        }
        if ("其他".equals(tx.getRawDirection())) {
          mappedNeutral++;
        }
        if (tx.getAmount().signum() >= 0) {
          income = income.add(tx.getAmount());
        } else {
          expense = expense.add(tx.getAmount().abs());
        }
      }
      if (mappedNeutral > 0) {
        // 微信证明的「其他」不计收支，这里按业务口径映射为入/出，故合计与证明自带口径存在差额，属预期
        warnings.add("微信「其他」类 " + mappedNeutral
          + " 笔已按业务口径映射为入/出，收支合计按业务口径统计，与微信证明「不计收支」合计存在差额，属预期");
      }
      BigDecimal incomeDiff = summary.getTotalIncome() == null
        ? null : income.subtract(summary.getTotalIncome());
      BigDecimal expenseDiff = summary.getTotalExpense() == null
        ? null : expense.subtract(summary.getTotalExpense().abs());
      // 存在冲正/退款时，表头按净额统计而明细按逐笔统计，两边差额会同时出现且数值相等，此时不告警
      boolean reversalOffset = incomeDiff != null && expenseDiff != null
        && incomeDiff.signum() != 0
        && incomeDiff.subtract(expenseDiff).abs().compareTo(tolerance) <= 0;
      if (!reversalOffset && incomeDiff != null && incomeDiff.abs().compareTo(tolerance) > 0) {
        warnings.add("收入合计不一致：表头 " + summary.getTotalIncome() + "，明细累计 " + income);
      }
      if (!reversalOffset && expenseDiff != null && expenseDiff.abs().compareTo(tolerance) > 0) {
        warnings.add("支出合计不一致：表头 " + summary.getTotalExpense() + "，明细累计 " + expense);
      }
    }
    return warnings;
  }

  /**
   * 按银行分发 OCR 结果解析器。
   */
  private BankStatementDTO parseOcrPages(String bankCode, JSONArray pages, String fileName) {
    if ("ICBC".equals(bankCode)) {
      return IcbcOcrStatementParser.parse(pages);
    }
    return parserFacade.parse(pages, fileName, bankCode);
  }

  // ==================== 判断 PDF 类型 ====================

  /**
   * 是否为扫描件（无有效文本层）。
   *
   * <p>文本密度足够（每页 300 字符以上）时直接判定为文本层：扫描件的文本层只有
   * 零星水印文字，而文本层 PDF 即使日期写法特殊（如农行个人流水的 20250712），
   * 也不应因为正则不匹配就被送去 OCR。
   */
  boolean looksScanned(String text, int pageCount) {
    String compact = text == null ? "" : text.replaceAll("\\s+", "");
    if (compact.length() < MIN_TEXT_CHARS) {
      return true;
    }
    int pages = Math.max(pageCount, 1);
    double charsPerPage = compact.length() / (double) pages;
    if (charsPerPage < MIN_CHARS_PER_PAGE) {
      return true;
    }
    if (charsPerPage >= DENSE_TEXT_CHARS_PER_PAGE) {
      return false;
    }
    return !DATE.matcher(compact).find();
  }

  private boolean isCreditReport(String text, String fileName) {
    // OCR 标题可能带空格（「企 业 信 用 报 告」），先去掉空白再匹配
    String content = (text == null ? "" : text).replaceAll("[\\s\\u00A0\\u3000]", "");
    String name = (fileName == null ? "" : fileName).replaceAll("[\\s\\u00A0\\u3000]", "");
    // 正文只认报告标题/征信中心这类强特征，避免流水的交易摘要里出现「信用报告」被误判；
    // 文件名可以放宽到「信用报告/征信报告」，因为这是用户主动标注的用途
    return content.contains("个人信用报告") || content.contains("企业信用报告")
      || content.contains("征信中心")
      || name.contains("信用报告") || name.contains("征信报告");
  }

  // ==================== 银行识别 ====================

  /**
   * 只取表头区域文本用于银行识别，避免把「对方行名」里的银行名（如中国农业银行）误判为本行。
   */
  private String headerTextOf(String text) {
    if (text == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (String line : text.split("\\r?\\n")) {
      String t = line.trim();
      if (t.isEmpty()) {
        continue;
      }
      sb.append(t).append('\n');
      if (t.contains("交易时间") || t.contains("交易日期") || t.contains("序号")) {
        break;
      }
    }
    return sb.toString();
  }

  /**
   * 农行超级柜台（NISP）打印的「银行卡/活期存折交易明细清单」：整份文件只有支行名，
   * 不含「中国农业银行/农行」等字样，关键字匹配不到，只能按版式识别。
   * 该标题配合「本次余额」列是农行独有版式，其他银行不会出现，因此可以安全兜底。
   */
  private boolean isAbcCardStatement(String text) {
    if (text == null) {
      return false;
    }
    String compact = text.replaceAll("[\\s\\u00A0\\u3000]", "");
    return compact.contains("银行卡/活期存折交易明细清单") && compact.contains("本次余额");
  }

  /**
   * 农行对公「账户明细」：页眉只有「账户明细」，本行名称不打印，正文里的「中国农业银行」
   * 只作为对方开户行出现且被列宽截断（「中国农业银」+「行股份有限」），全文匹配不到银行名。
   * 「账户明细 + 收入金额/支出金额/账户余额 + 借/贷」是农行对公独有表头组合，按版式兜底识别。
   */
  private boolean isAbcAccountDetailStatement(String text) {
    if (text == null) {
      return false;
    }
    String compact = text.replaceAll("[\\s\\u00A0\\u3000]", "");
    return compact.contains("账户明细")
      && compact.contains("收入金额") && compact.contains("支出金额")
      && compact.contains("账户余额") && compact.contains("借/贷");
  }

  /**
   * 招商银行企业银行「交易流水」：正文不含银行名称，但有「借方(出账)/贷方(入账)/余额摘要/
   * 收(付)方名称/交易类型」这套独有表头，可按版式安全兜底识别为 CMB。
   */
  private boolean isCmbCorporateStatement(String text) {
    if (text == null) {
      return false;
    }
    String compact = text.replaceAll("[\\s\\u00A0\\u3000]", "");
    return compact.contains("借方(出账)") && compact.contains("贷方(入账)")
      && compact.contains("收(付)方名称") && compact.contains("交易类型");
  }

  /**
   * 招行对公流水（{@link CmbCorporateNativePdfParser}）版式常不打印户名/账号：
   * 缺失时用「默认账户1」兜底并给出告警，保证正常入库且在列表可区分。
   * 只有该链路放宽，其他银行与通用解析的必填校验保持不变。
   */
  private void applyCmbCorporatePlaceholder(BankStatementDTO dto, List<String> warnings) {
    if (dto == null) {
      return;
    }
    StatementHeader header = dto.getHeader();
    if (header == null) {
      header = new StatementHeader();
      dto.setHeader(header);
    }
    boolean lackAccountNo = isBlankField(header.getAccountNo(), "账号", "卡号", "账号/户名", "账号／户名");
    boolean lackHolder = isBlankField(header.getAccountHolder(), "户名", "户 名", "账号/户名", "账号／户名");
    if (!lackAccountNo && !lackHolder) {
      return;
    }
    if (lackAccountNo) {
      header.setAccountNo(CMB_CORPORATE_PLACEHOLDER);
    }
    if (lackHolder) {
      header.setAccountHolder(CMB_CORPORATE_PLACEHOLDER);
    }
    String missing = lackAccountNo && lackHolder ? "户名/账号" : lackAccountNo ? "账号" : "户名";
    warnings.add("文件未打印" + missing + "，已按默认账户1入库");
  }

  private String detectBankCode(String hint, String text, String fileName) {
    if (hint != null && !hint.isBlank()) {
      return hint.trim().toUpperCase(Locale.ROOT);
    }
    // 流水正文里会出现"工行/农行"等交易对手名称，先只看文档开头（标题区），避免误判
    String head = text == null ? "" : text.substring(0, Math.min(text.length(), 3000));
    String code = matchEarliest(head);
    if (code != null) return code;

    code = matchEarliest(text);
    if (code != null) return code;

    code = matchEarliest(fileName);
    if (code != null) return code;

    // 不做版式兜底：无法从名称识别时必须由用户手动选择银行，避免银行归属错乱
    return null;
  }

  /** 返回在文本中出现位置最靠前的银行编码 */
  private String matchEarliest(String haystack) {
    if (haystack == null || haystack.isEmpty()) return null;
    // 部分 PDF 标题字间带空格（如「桂 林 银 行」），匹配前先去掉空白
    String text = haystack.replaceAll("[\\s\\u00A0\\u3000]", "");
    String matched = null;
    int earliest = Integer.MAX_VALUE;
    for (Map.Entry<String, String> entry : BANK_KEYWORDS.entrySet()) {
      int idx = text.indexOf(entry.getKey());
      if (idx >= 0 && idx < earliest) {
        earliest = idx;
        matched = entry.getValue();
      }
    }
    return matched;
  }

  // ==================== 原生 PDF ====================

  private BankStatementDTO parseNativePdf(String bankCode, byte[] pdfBytes) throws IOException {
    File tmp = Files.createTempFile("statement-", ".pdf").toFile();
    try {
      Files.write(tmp.toPath(), pdfBytes);
      BankStatementDTO dto = switch (bankCode) {
        case "ICBC" -> IcbcNativePdfParser.parse(tmp);
        // 农行有三套版式：超级柜台「银行卡/活期存折交易明细清单」、柜面个人
        // 「账户活期交易明细清单」（带符号单金额列）、对公「交易明细清单」
        case "ABCHX" -> AbcCardNativePdfParser.supports(tmp)
          ? AbcCardNativePdfParser.parse(tmp)
          : AbcPersonalNativePdfParser.supports(tmp)
            ? AbcPersonalNativePdfParser.parse(tmp)
            : AbcHxNativePdfParser.parse(tmp);
        // 建行有三套版式：企业网银宽表「账户明细信息」、老版稀疏「账户明细信息」、
        // 新版个人活期对账单，按列特征依次判定
        case "CCB" -> CcbDetailNativePdfParser.supports(tmp)
          ? CcbDetailNativePdfParser.parse(tmp)
          : CcbLegacyNativePdfParser.supports(tmp)
            ? CcbLegacyNativePdfParser.parse(tmp)
            : CcbNativePdfParser.parse(tmp);
        // 中国银行有两套版式：对公「账户交易明细」是等宽竖线表格（借贷分列），
        // 个人「交易流水明细清单」是单金额列，走各自专用解析
        case "BOC" -> BocCorporateNativePdfParser.supports(tmp)
          ? BocCorporateNativePdfParser.parse(tmp)
          : BocNativePdfParser.parse(tmp);
        case "PSBC" -> PsbcHistoryNativePdfParser.supports(tmp)
          ? PsbcHistoryNativePdfParser.parse(tmp)
          : PsbcNativePdfParser.parse(tmp);
        // 广西农商联合银行
        case "GXRCB" -> GxrcbNativePdfParser.parse(tmp);
        case "GLGMCZYH" -> NativePdfStatementParser.parse(tmp, "GLGMCZYH");
        case "GLYH" -> GlBankNativePdfParser.parse(tmp);
        // 广西北部湾银行
        case "GBB" -> BeibuGulfNativePdfParser.parse(tmp);
        // 柳州银行
        case "LZYH" -> LzyhNativePdfParser.parse(tmp);
        // 民生银行有两套版式：对公「对公账户交易明细」（借贷分列）与
        // 个人「个人账户对账单」（单金额列带符号），按标题/表头识别
        case "CMBC" -> MinshengPersonalNativePdfParser.supports(tmp)
          ? MinshengPersonalNativePdfParser.parse(tmp)
          : MinshengNativePdfParser.parse(tmp);
        // 兴业银行
        case "CIB" -> CibNativePdfParser.parse(tmp);
        // 中国光大银行对公账户对账单（单金额列 + 借/贷方向，明细倒序）
        case "CEB" -> CebNativePdfParser.parse(tmp);
        // 招商银行有两套版式：个人「交易流水」单金额列；企业银行「交易流水」
        // 借贷分列且表头无账号，按表头特征分流
        case "CMB" -> CmbCorporateNativePdfParser.supports(tmp)
          ? CmbCorporateNativePdfParser.parse(tmp)
          : CmbNativePdfParser.parse(tmp);
        // 平安银行个人账户交易明细（PAB 水印 + 折行对手信息）
        case "PAB" -> PabNativePdfParser.parse(tmp, "PAB");
        case "WECHAT" -> WechatNativePdfParser.parse(tmp);
        default -> throw new BusinessException(CommonResultStatus.FAIL,
          "暂不支持该银行的原生 PDF 解析：" + bankCode + "，可尝试 forceOcr=true");
      };
      if ("GXRCB".equals(bankCode)) {
        dto.getHeader().setBankName("广西农商联合银行");
      }
      return dto;
    } finally {
      Files.deleteIfExists(tmp.toPath());
    }
  }

  // ==================== 扫描件 OCR ====================

  /**
   * 图片转单页 A4 PDF：按比例适配页面，图片像素不被裁剪。
   *
   * <p>固定文档创建/修改时间，保证同一张图片每次转换出的 PDF 字节完全一致，
   * 这样「按内容哈希复用解析结果」的缓存在图片上传时也能命中。
   */
  private static byte[] imageToPdf(byte[] imageBytes) throws IOException {
    BufferedImage source = ImageIO.read(new ByteArrayInputStream(imageBytes));
    if (source == null) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR,
        "图片无法识别，请改用 JPG / PNG / BMP / TIF 格式");
    }
    BufferedImage rgb = toRgb(source);
    try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      Calendar fixed = Calendar.getInstance();
      fixed.setTimeInMillis(0L);
      doc.getDocumentInformation().setCreationDate(fixed);
      doc.getDocumentInformation().setModificationDate(fixed);

      boolean landscape = rgb.getWidth() > rgb.getHeight();
      PDRectangle size = landscape
        ? new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth())
        : new PDRectangle(PDRectangle.A4.getWidth(), PDRectangle.A4.getHeight());
      PDPage page = new PDPage(size);
      doc.addPage(page);

      float scale = Math.min(size.getWidth() / rgb.getWidth(), size.getHeight() / rgb.getHeight());
      float w = rgb.getWidth() * scale;
      float h = rgb.getHeight() * scale;
      float x = (size.getWidth() - w) / 2;
      float y = (size.getHeight() - h) / 2;

      // 0.92 质量：OCR 足够清晰，同时避免高分辨率扫描件生成的 PDF 过大
      PDImageXObject pdImage = JPEGFactory.createFromImage(doc, rgb, 0.92f);
      try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
        cs.drawImage(pdImage, x, y, w, h);
      }
      doc.save(out);
      return out.toByteArray();
    }
  }

  /** 统一转成 RGB，透明背景铺白，避免 PNG 透明区域在 JPEG 中变黑影响 OCR。 */
  private static BufferedImage toRgb(BufferedImage src) {
    if (src.getType() == BufferedImage.TYPE_INT_RGB && !src.getColorModel().hasAlpha()) {
      return src;
    }
    BufferedImage rgb = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
    Graphics2D g = rgb.createGraphics();
    g.setColor(Color.WHITE);
    g.fillRect(0, 0, src.getWidth(), src.getHeight());
    g.drawImage(src, 0, 0, null);
    g.dispose();
    return rgb;
  }

  private static String stripExtension(String name) {
    if (name == null || name.isBlank()) return "statement";
    int dot = name.lastIndexOf('.');
    return dot > 0 ? name.substring(0, dot) : name;
  }

  /**
   * 扫描件识别入口：按配置选择「文档解析（Unlimited-OCR）」或「表格文字识别V2」。
   * 两条链路输出同一种页面 JSON，下游解析器无需感知。
   */
  private JSONArray ocrPages(byte[] pdfBytes, String fileName, boolean forceOcr, String cacheKey) throws IOException {
    if ("doc-parser".equalsIgnoreCase(ocrProvider)) {
      return ocrPagesByDocParser(pdfBytes, fileName, forceOcr, cacheKey);
    }
    return ocrPagesByTable(pdfBytes);
  }

  /**
   * 文档解析（Unlimited-OCR）：整份文件上传，异步任务返回结构化结果后再转成页面 JSON。
   *
   * <p>同一份文件（按内容哈希识别；图片取原始文件哈希）已有存档结果时直接复用，
   * 跳过远端 OCR 调用；存档不存在、不可读或 forceOcr=true 时才重新识别。
   */
  private JSONArray ocrPagesByDocParser(byte[] pdfBytes, String fileName, boolean forceOcr, String cacheKey) {
    String hash = cacheKey != null ? cacheKey : sha256Hex(pdfBytes);
    JSONObject parsed = forceOcr ? null : readCachedResult(hash);
    if (parsed != null) {
      log.info("复用本地文档解析结果，跳过 OCR 调用：{}（{}）", fileName, hash);
    } else {
      parsed = DocParserOcrClient.parse(pdfBytes, fileName);
      archiveRawResult(fileName, parsed, hash);
    }
    JSONArray pages = DocParserOcrAdapter.toLegacyPages(parsed);
    int tables = 0;
    for (int i = 0; i < pages.length(); i++) {
      tables += pages.getJSONObject(i).getJSONArray("tables_result").length();
    }
    log.info("文档解析完成：{} 页，{} 张表格", pages.length(), tables);
    if (tables == 0) {
      log.warn("文档解析未识别到表格，后续解析可能失败，请检查 PDF 版式");
    }
    return pages;
  }

  /**
   * 读取按内容哈希缓存的解析结果；未开启复用、没有存档或存档不可用时返回 null。
   */
  private JSONObject readCachedResult(String hash) {
    if (!ocrReuseCache || ocrArchiveDir == null || ocrArchiveDir.isBlank()) {
      return null;
    }
    Path file = cacheDir().resolve(hash + ".json");
    if (!Files.isReadable(file)) {
      return null;
    }
    try {
      return new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
    } catch (Exception e) {
      log.warn("本地文档解析结果不可用，将重新调用 OCR：{}（{}）", e.getMessage(), file);
      return null;
    }
  }

  /**
   * 存档 doc-parser 的原始解析结果：一份带时间戳的历史文件，一份按内容哈希命名的缓存文件。
   * 写入失败不影响导入。
   */
  private void archiveRawResult(String fileName, JSONObject parsed, String hash) {
    if (ocrArchiveDir == null || ocrArchiveDir.isBlank() || parsed == null) {
      return;
    }
    try {
      Path dir = Path.of(ocrArchiveDir);
      Files.createDirectories(dir);
      String base = fileName == null || fileName.isBlank() ? "statement" : fileName;
      base = base.replaceAll("(?i)\\.pdf$", "").replaceAll("[\\\\/:*?\"<>|\\s]", "_");
      String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
      Path history = dir.resolve(base + "-" + stamp + ".json");
      Files.writeString(history, parsed.toString(2), StandardCharsets.UTF_8);

      Path cache = cacheDir().resolve(hash + ".json");
      Files.createDirectories(cache.getParent());
      Files.writeString(cache, parsed.toString(2), StandardCharsets.UTF_8);
      log.info("文档解析原始结果已存档：{}；缓存：{}", history.toAbsolutePath(), cache.toAbsolutePath());
    } catch (Exception e) {
      log.warn("文档解析原始结果存档失败：{}", e.getMessage());
    }
  }

  private Path cacheDir() {
    return Path.of(ocrArchiveDir, "cache");
  }

  /** 文件内容 SHA-256，用作解析结果缓存键（文件名可重复，内容不会） */
  private static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
    }
  }

  /**
   * 表格文字识别V2：逐页渲染成图片再识别。
   */
  private JSONArray ocrPagesByTable(byte[] pdfBytes) throws IOException {
    AipOcr client = new AipOcr(BaiduOcr.APP_ID, BaiduOcr.API_KEY, BaiduOcr.SECRET_KEY);
    client.setConnectionTimeoutInMillis(10_000);
    client.setSocketTimeoutInMillis(120_000);

    JSONArray pages = new JSONArray();
    try (PDDocument doc = PDDocument.load(pdfBytes)) {
      PDFRenderer renderer = new PDFRenderer(doc);
      for (int i = 0; i < doc.getNumberOfPages(); i++) {
        byte[] png = renderPage(renderer, i);
        JSONObject res = client.table(png, new HashMap<>());
        if (res == null) {
          throw new BusinessException(CommonResultStatus.FAIL, "OCR 无响应（第 " + (i + 1) + " 页）");
        }
        if (res.has("error_code")) {
          throw new BusinessException(CommonResultStatus.FAIL,
            "OCR 识别失败（第 " + (i + 1) + " 页）：" + res.optString("error_msg"));
        }
        // 表格接口会裁掉表格上方的卡号/户名行，第 1 页额外跑一次通用 OCR
        if (i == 0) {
          res.put("general_words_result", generalOcr(client, png));
        }
        pages.put(res);
        log.info("OCR 第 {}/{} 页完成", i + 1, doc.getNumberOfPages());
      }
    }
    return pages;
  }

  /**
   * 扫描件解析：先用文档解析（VLM）结果；若它解析失败或余额勾稽存在断点，
   * 再用逐页表格识别重跑一份，选择断点更少的结果。
   *
   * <p>文档解析偶发把页面下半部分截断，表现为笔数偏少、余额勾稽断点，此时表格识别更可靠。
   */
  private BankStatementDTO parseOcrWithTableFallback(String code, JSONArray pages, byte[] pdfBytes,
                                                     String fileName, List<String> genericWarnings) {
    BankStatementDTO docDto = null;
    BusinessException docError = null;
    try {
      docDto = parseOcrResult(code, pages, fileName, genericWarnings);
    } catch (BusinessException e) {
      docError = e;
    }
    if ("table".equalsIgnoreCase(ocrProvider)) {
      if (docDto != null) {
        return docDto;
      }
      throw docError;
    }
    int docBreaks = docDto == null ? Integer.MAX_VALUE : countBalanceBreaks(docDto.getTransactions());
    if (docDto != null && docBreaks == 0) {
      return docDto;
    }
    try {
      JSONArray tablePages = ocrPagesByTable(pdfBytes);
      BankStatementDTO tableDto = parseOcrResult(code, tablePages, fileName, genericWarnings);
      int tableBreaks = countBalanceBreaks(tableDto.getTransactions());
      if (tableBreaks < docBreaks) {
        copyMissingHeader(tableDto, docDto != null ? docDto : headerOnly(pages));
        log.info("文档解析结果不完整（断点 {}），改用逐页表格识别（断点 {}，{} 笔）",
          docBreaks == Integer.MAX_VALUE ? "解析失败" : docBreaks + " 处", tableBreaks,
          tableDto.getTransactions().size());
        return tableDto;
      }
    } catch (RuntimeException | IOException e) {
      log.warn("逐页表格识别补跑失败，沿用文档解析结果：{}", e.getMessage());
    }
    if (docDto != null) {
      return docDto;
    }
    throw docError;
  }

  /** 按银行专用解析 + 通用解析的顺序产出解析结果（不满足入库条件时抛业务异常） */
  private BankStatementDTO parseOcrResult(String code, JSONArray pages, String fileName,
                                          List<String> genericWarnings) {
    BankStatementDTO specific = null;
    if (code != null) {
      try {
        specific = parseOcrPages(code, pages, fileName);
      } catch (RuntimeException e) {
        log.warn("银行 {} 的扫描件专用解析失败，回退通用解析：{}", code, e.getMessage());
      }
    }
    Quality specificQuality = specific == null ? null : qualityOf(specific);
    if (specificQuality != null && specificQuality.usable()) {
      return specific;
    }
    // 专用解析不匹配/字段缺失/余额勾稽不通过：回退通用解析
    GenericStatementParser.Result generic = GenericStatementParser.parseOcr(pages);
    return adoptGeneric(generic, specificQuality, genericWarnings,
      "该文件未包含可识别的银行名称或版式，无法自动识别，请在上传时手动选择银行"
        + "（ICBC/PSBC/GXRCB/ABCHX/CCB/BOC/GLGMCZYH/GLYH/GBB/LZYH/CMBC/CIB/CEB/CMB/PAB/WECHAT）。");
  }

  /** 只取表头（账号/户名/账期），用于表格识别结果补齐字段 */
  private BankStatementDTO headerOnly(JSONArray pages) {
    try {
      return GenericStatementParser.parseOcr(pages).getDto();
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** 统计逐笔余额勾稽断点数量（金额与余额都存在的相邻两笔） */
  private int countBalanceBreaks(List<TransactionDTO> transactions) {
    if (transactions == null || transactions.size() < 2) {
      return 0;
    }
    BigDecimal tolerance = new BigDecimal("0.01");
    int breaks = 0;
    for (int i = 1; i < transactions.size(); i++) {
      TransactionDTO prev = transactions.get(i - 1);
      TransactionDTO tx = transactions.get(i);
      if (prev.getBalance() == null || tx.getBalance() == null || tx.getAmount() == null) {
        continue;
      }
      BigDecimal expect = prev.getBalance().add(tx.getAmount());
      if (expect.subtract(tx.getBalance()).abs().compareTo(tolerance) > 0) {
        breaks++;
      }
    }
    return breaks;
  }

  /** 表格识别不覆盖表头文字时，用文档解析结果补齐账号/户名/账期 */
  private void copyMissingHeader(BankStatementDTO target, BankStatementDTO source) {
    if (target == null || source == null) {
      return;
    }
    StatementHeader to = target.getHeader();
    StatementHeader from = source.getHeader();
    if (to == null || from == null) {
      return;
    }
    if (to.getAccountNo() == null || to.getAccountNo().isBlank()) {
      to.setAccountNo(from.getAccountNo());
    }
    if (to.getAccountHolder() == null || to.getAccountHolder().isBlank()) {
      to.setAccountHolder(from.getAccountHolder());
    }
    if (to.getBankName() == null || to.getBankName().isBlank()) {
      to.setBankName(from.getBankName());
    }
    if (to.getStartDate() == null) {
      to.setStartDate(from.getStartDate());
    }
    if (to.getEndDate() == null) {
      to.setEndDate(from.getEndDate());
    }
  }

  private byte[] renderPage(PDFRenderer renderer, int index) throws IOException {
    BufferedImage image = renderer.renderImageWithDPI(index, OCR_DPI, ImageType.RGB);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ImageIO.write(image, "png", out);
    return out.toByteArray();
  }

  private JSONArray generalOcr(AipOcr client, byte[] png) {
    JSONArray lines = new JSONArray();
    JSONObject res = client.basicAccurateGeneral(png, new HashMap<>());
    JSONArray words = res == null ? null : res.optJSONArray("words_result");
    if (words != null) {
      for (int i = 0; i < words.length(); i++) {
        lines.put(words.getJSONObject(i).optString("words"));
      }
    }
    return lines;
  }

  private BankStatementDTO parscdeOcrPages(String bankCode, JSONArray pages, String fileName) {
    if ("ICBC".equals(bankCode)) {
      return IcbcOcrStatementParser.parse(pages);
    }
    return parserFacade.parse(pages, fileName, bankCode);
  }

  private String joinOcrWords(JSONArray pages) {
    List<String> words = new ArrayList<>();
    for (int p = 0; p < pages.length(); p++) {
      JSONObject page = pages.optJSONObject(p);
      if (page == null) continue;
      JSONArray general = page.optJSONArray("general_words_result");
      if (general != null) {
        for (int i = 0; i < general.length(); i++) words.add(general.optString(i, ""));
      }
      // doc-parser 的整页文本行都在 words_result（表格识别链路可能没有），
      // 报告标题/正文关键词只能从这里取到
      collectWords(page.optJSONArray("words_result"), words);
      JSONArray tables = page.optJSONArray("tables_result");
      if (tables == null) continue;
      for (int t = 0; t < tables.length(); t++) {
        JSONObject table = tables.optJSONObject(t);
        if (table == null) continue;
        collectWords(table.optJSONArray("header"), words);
        collectWords(table.optJSONArray("body"), words);
        collectWords(table.optJSONArray("footer"), words);
      }
    }
    return String.join("\n", words);
  }

  private void collectWords(JSONArray cells, List<String> words) {
    if (cells == null) return;
    for (int i = 0; i < cells.length(); i++) {
      JSONObject cell = cells.optJSONObject(i);
      if (cell == null) continue;
      String w = cell.optString("words", "");
      if (!w.isBlank()) words.add(w);
    }
  }

  /**
   * 入库结果。
   *
   * <p>documentType 区分两类上传：STATEMENT=银行流水/账单，CREDIT_REPORT=信用报告。
   * 报告类结果使用 reportNo/reportName/reportItemCount 承载报告信息，流水字段为空。
   */
  public record ImportResult(
    String mode,
    String bankCode,
    String bankName,
    String accountNo,
    String accountHolder,
    LocalDate startDate,
    LocalDate endDate,
    Long statementId,
    int transactionCount,
    BigDecimal totalIncome,
    Integer incomeCount,
    BigDecimal totalExpense,
    Integer expenseCount,
    boolean duplicated,
    boolean merged,
    List<String> warnings,
    String documentType,
    String reportNo,
    String reportName,
    Integer reportItemCount,
    Long reportId
  ) {
    public ImportResult {
      if (documentType == null) {
        documentType = "STATEMENT";
      }
    }
  }
}
