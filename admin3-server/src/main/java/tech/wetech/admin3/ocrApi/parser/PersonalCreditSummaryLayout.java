package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import tech.wetech.admin3.ocrApi.model.CreditReport;
import tech.wetech.admin3.ocrApi.parser.PdfLayoutReader.Cell;
import tech.wetech.admin3.ocrApi.parser.PdfLayoutReader.Line;

import java.io.IOException;
import java.util.List;

/**
 * 个人信用报告「信息概要」表按坐标解析。
 *
 * <p>不同版本的个人报告列顺序会变（信用卡列在前或在后），仅靠文本顺序会把
 * 信用卡数与贷款数取反。这里用表头文字的 x 坐标做列锚点，再按最近锚点归列。
 */
final class PersonalCreditSummaryLayout {

  private PersonalCreditSummaryLayout() {}

  static void apply(PDDocument doc, CreditReport report) throws IOException {
    List<Line> lines = PdfLayoutReader.read(doc);
    Float creditCard = null;
    Float purchase = null;
    Float otherLoan = null;
    Float otherBiz = null;
    Float person = null;
    Float company = null;

    for (Line line : lines) {
      for (Cell cell : line.cells()) {
        switch (cell.text()) {
          case "信用卡" -> creditCard = anchor(creditCard, cell);
          case "购房" -> purchase = anchor(purchase, cell);
          case "其他" -> otherLoan = anchor(otherLoan, cell);
          case "其他业务" -> otherBiz = anchor(otherBiz, cell);
          case "为个人" -> person = anchor(person, cell);
          case "为企业" -> company = anchor(company, cell);
          default -> {
          }
        }
      }
      if (creditCard != null && purchase != null && otherLoan != null && otherBiz != null
        && person != null && company != null) {
        break;
      }
    }
    if (creditCard == null || purchase == null || otherLoan == null) {
      return;
    }

    for (Line line : lines) {
      String label = rowLabel(line);
      if (label == null) continue;
      if ("账户数".equals(label)) {
        report.setCreditCardCount(valueAt(line, creditCard));
        report.setLoanCount(sum(valueAt(line, purchase), valueAt(line, otherLoan)));
      } else if ("未结清/未销户账户数".equals(label)) {
        report.setActiveCreditCardCount(valueAt(line, creditCard));
        report.setActiveLoanCount(sum(valueAt(line, purchase), valueAt(line, otherLoan)));
      } else if ("发生过逾期的账户数".equals(label)) {
        report.setOverdueAccountCount(sumAll(line));
      } else if ("发生过90天以上逾期的账户数".equals(label)) {
        report.setOverdue90Count(sumAll(line));
      } else if ("相关还款责任账户数".equals(label)) {
        if (person != null) report.setGuaranteeForPersonCount(valueAt(line, person));
        if (company != null) report.setGuaranteeForCompanyCount(valueAt(line, company));
      }
    }
  }

  private static String rowLabel(Line line) {
    for (Cell cell : line.cells()) {
      String text = cell.text();
      if ("账户数".equals(text) || "未结清/未销户账户数".equals(text)
        || "发生过逾期的账户数".equals(text) || "发生过90天以上逾期的账户数".equals(text)
        || "相关还款责任账户数".equals(text)) {
        return text;
      }
    }
    return null;
  }

  private static Float anchor(Float current, Cell cell) {
    return current == null ? cell.center() : current;
  }

  private static Integer valueAt(Line line, Float anchor) {
    Cell best = null;
    float distance = Float.MAX_VALUE;
    for (Cell cell : line.cells()) {
      if (!isCount(cell.text())) continue;
      float d = Math.abs(cell.center() - anchor);
      if (d < distance) {
        distance = d;
        best = cell;
      }
    }
    return best == null ? null : toInt(best.text());
  }

  private static Integer sumAll(Line line) {
    int total = 0;
    boolean found = false;
    for (Cell cell : line.cells()) {
      Integer value = toInt(cell.text());
      if (value != null) {
        total += value;
        found = true;
      }
    }
    return found ? total : null;
  }

  private static Integer sum(Integer left, Integer right) {
    if (left == null && right == null) return null;
    return (left == null ? 0 : left) + (right == null ? 0 : right);
  }

  private static boolean isCount(String text) {
    return text.matches("^[\\d,]+$") || "--".equals(text);
  }

  private static Integer toInt(String text) {
    if (text == null || !text.matches("^[\\d,]+$")) return null;
    try {
      return Integer.parseInt(text.replace(",", ""));
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
