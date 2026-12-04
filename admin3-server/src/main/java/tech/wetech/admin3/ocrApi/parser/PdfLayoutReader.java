package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 按坐标读取 PDF 文本片段。
 *
 * <p>征信报告的概要表与信贷明细表列宽固定，但 PDFBox 默认按行输出会把跨行折行的
 * 单元格拆散。这里保留每段文本的 x/y 坐标，交给调用方按列区间还原表格。
 */
final class PdfLayoutReader {

  /** 同一视觉行的 y 容差（磅） */
  private static final float LINE_TOLERANCE = 7f;

  private PdfLayoutReader() {}

  record Cell(String text, float x1, float x2, float y, int page) {
    float center() {
      return (x1 + x2) / 2;
    }
  }

  record Line(int page, float y, List<Cell> cells) {
    String text() {
      StringBuilder sb = new StringBuilder();
      for (Cell cell : cells) {
        if (!sb.isEmpty()) sb.append(' ');
        sb.append(cell.text());
      }
      return sb.toString();
    }

    boolean contains(String keyword) {
      return text().contains(keyword);
    }

    Cell first() {
      return cells.isEmpty() ? null : cells.get(0);
    }
  }

  static List<Line> read(PDDocument doc) throws IOException {
    List<Cell> cells = new ArrayList<>();
    PDFTextStripper stripper = new PDFTextStripper() {
      @Override
      protected void writeString(String text, List<TextPosition> positions) {
        if (text == null || text.isBlank() || positions.isEmpty()) {
          return;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
          return;
        }
        TextPosition first = positions.get(0);
        TextPosition last = positions.get(positions.size() - 1);
        cells.add(new Cell(trimmed, first.getXDirAdj(),
          last.getXDirAdj() + last.getWidthDirAdj(), first.getYDirAdj(), getCurrentPageNo()));
      }
    };
    stripper.setSortByPosition(true);
    stripper.getText(doc);
    cells.sort(Comparator.comparingInt(Cell::page)
      .thenComparing(Cell::y)
      .thenComparing(Cell::x1));

    List<Line> lines = new ArrayList<>();
    List<Cell> current = new ArrayList<>();
    float currentY = Float.NaN;
    int currentPage = -1;
    for (Cell cell : cells) {
      if (current.isEmpty()
        || cell.page() != currentPage
        || Math.abs(cell.y() - currentY) > LINE_TOLERANCE) {
        if (!current.isEmpty()) {
          lines.add(new Line(currentPage, currentY, current));
        }
        current = new ArrayList<>();
        currentY = cell.y();
        currentPage = cell.page();
      }
      current.add(cell);
    }
    if (!current.isEmpty()) {
      lines.add(new Line(currentPage, currentY, current));
    }
    return lines;
  }
}
