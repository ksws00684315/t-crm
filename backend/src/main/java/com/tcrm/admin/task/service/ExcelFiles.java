package com.tcrm.admin.task.service;

import cn.idev.excel.FastExcel;
import cn.idev.excel.context.AnalysisContext;
import cn.idev.excel.event.AnalysisEventListener;
import cn.idev.excel.exception.ExcelAnalysisStopException;
import cn.idev.excel.support.ExcelTypeEnum;
import cn.idev.excel.write.handler.SheetWriteHandler;
import cn.idev.excel.write.handler.context.SheetWriteHandlerContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.task.api.ExcelExportApi;
import com.tcrm.admin.task.api.ImportFileDTO;
import com.tcrm.admin.task.api.ImportTaskApi;
import com.tcrm.admin.task.api.ItemIdSheetApi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Workbook;
import org.springframework.stereotype.Component;

/**
 * Generic Excel handling for imports (spec 06 §3): file-level checks, header check, reading rows as
 * trimmed text, and writing workbooks with formula-injection escaping.
 */
@Component
public class ExcelFiles implements ExcelExportApi, ItemIdSheetApi {
  @Override
  public List<String> readItemIds(ImportFileDTO file) {
    check(file, true);
    boolean csv = file.fileName().toLowerCase(Locale.ROOT).endsWith(".csv");
    return read(
            file.content(), List.of(List.of("商品ID"), List.of("Product ID")), DEFAULT_MAX_ROWS, csv)
        .rows()
        .stream()
        .map(row -> row.get(0))
        .toList();
  }

  /** Upload size limit; Spring multipart is configured with the same value. */
  public static final long MAX_BYTES = 20L * 1024 * 1024;

  /** Default data row limit (KOL import); callers pass a per-type limit to {@link #read}. */
  public static final int DEFAULT_MAX_ROWS = 2_000;

  private static final Set<String> ACCEPTED_XLSX_TYPES =
      Set.of(ImportTaskApi.XLSX_CONTENT_TYPE, "application/octet-stream");
  private static final Set<String> ACCEPTED_CSV_TYPES =
      Set.of("text/csv", "application/csv", "text/plain", "application/octet-stream");
  private static final byte[] ZIP_SIGNATURE = {0x50, 0x4B, 0x03, 0x04};
  private static final String SHEET = "Sheet1";

  /** Rejects anything that is not a plausible .xlsx upload, before parsing it. */
  public void check(ImportFileDTO file) {
    check(file, false);
  }

  /**
   * Same as {@link #check(ImportFileDTO)} but, when {@code allowCsv} is true, also accepts UTF-8
   * {@code .csv} uploads (order / refund imports, task 28 §3.6).
   */
  public void check(ImportFileDTO file, boolean allowCsv) {
    String name = file.fileName() == null ? "" : file.fileName().toLowerCase(Locale.ROOT);
    String type = file.contentType() == null ? "" : file.contentType().toLowerCase(Locale.ROOT);
    int semicolon = type.indexOf(';');
    if (semicolon >= 0) {
      type = type.substring(0, semicolon).trim();
    }
    byte[] content = file.content();
    if (content.length > MAX_BYTES) {
      throw new BusinessException(ErrorCode.TASK_FILE_TOO_LARGE);
    }
    if (name.endsWith(".csv")) {
      if (!allowCsv || !ACCEPTED_CSV_TYPES.contains(type)) {
        throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
      }
      if (content.length == 0) {
        throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
      }
      return;
    }
    if (!name.endsWith(".xlsx") || !ACCEPTED_XLSX_TYPES.contains(type)) {
      throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
    }
    if (content.length < ZIP_SIGNATURE.length) {
      throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
    }
    for (int i = 0; i < ZIP_SIGNATURE.length; i++) {
      if (content[i] != ZIP_SIGNATURE[i]) {
        throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
      }
    }
  }

  /** True when the bytes do not look like an OOXML zip (xlsx). */
  static boolean looksLikeCsv(byte[] content) {
    if (content == null || content.length < ZIP_SIGNATURE.length) {
      return true;
    }
    for (int i = 0; i < ZIP_SIGNATURE.length; i++) {
      if (content[i] != ZIP_SIGNATURE[i]) {
        return true;
      }
    }
    return false;
  }

  /** A parsed sheet: the header variant the file matched, and its data rows. */
  public record SheetData(List<String> matchedHeaders, List<List<String>> rows) {}

  /**
   * Reads the first sheet as xlsx. Non-xlsx bytes are rejected with {@code TASK_FILE_INVALID}.
   *
   * @throws BusinessException TASK_FILE_INVALID, TASK_FILE_HEADER_MISMATCH, TASK_FILE_EMPTY or
   *     TASK_FILE_TOO_MANY_ROWS
   */
  public SheetData read(byte[] content, List<List<String>> headerVariants, int maxRows) {
    return read(content, headerVariants, maxRows, false);
  }

  /**
   * Reads the first sheet. When {@code asCsv} is true (order / refund imports whose stored
   * contentType is {@code text/csv}), parse with {@link CsvFiles}; otherwise require an xlsx zip
   * and reject other content with {@code TASK_FILE_INVALID} (task 28 review).
   *
   * @throws BusinessException TASK_FILE_INVALID, TASK_FILE_HEADER_MISMATCH, TASK_FILE_EMPTY or
   *     TASK_FILE_TOO_MANY_ROWS
   */
  public SheetData read(
      byte[] content, List<List<String>> headerVariants, int maxRows, boolean asCsv) {
    if (maxRows < 1) {
      throw new IllegalArgumentException("maxRows must be positive");
    }
    if (asCsv) {
      return CsvFiles.read(content, headerVariants, maxRows);
    }
    if (looksLikeCsv(content)) {
      throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
    }
    RowCollector collector = new RowCollector(headerVariants, maxRows);
    try {
      FastExcel.read(new ByteArrayInputStream(content), collector)
          .excelType(ExcelTypeEnum.XLSX)
          .ignoreEmptyRow(true)
          .sheet(0)
          .headRowNumber(1)
          .doRead();
    } catch (BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      BusinessException cause = findBusinessCause(e);
      if (cause != null) {
        throw cause;
      }
      throw new BusinessException(ErrorCode.TASK_FILE_INVALID);
    }
    if (collector.tooMany) {
      throw new BusinessException(ErrorCode.TASK_FILE_TOO_MANY_ROWS);
    }
    if (collector.matched == null) {
      throw new BusinessException(ErrorCode.TASK_FILE_HEADER_MISMATCH);
    }
    if (collector.rows.isEmpty()) {
      throw new BusinessException(ErrorCode.TASK_FILE_EMPTY);
    }
    return new SheetData(collector.matched, collector.rows);
  }

  /** Writes one sheet with a header row; every cell is escaped against formula injection. */
  public byte[] write(List<String> headers, List<List<String>> rows) {
    return write(headers, rows, Set.of());
  }

  @Override
  public byte[] export(List<List<String>> metadata, List<String> headers, List<List<String>> rows) {
    List<List<String>> contents = new ArrayList<>(metadata);
    contents.add(headers);
    contents.addAll(rows);
    var escaped =
        contents.stream().map(row -> row.stream().map(ExcelFiles::escape).toList()).toList();
    var out = new ByteArrayOutputStream();
    FastExcel.write(out)
        .excelType(ExcelTypeEnum.XLSX)
        .needHead(false)
        .sheet(SHEET)
        .doWrite(escaped);
    return out.toByteArray();
  }

  /**
   * Same as {@link #write(List, List)} but marks {@code textColumns} (0-based) as Excel text format
   * {@code @} so long IDs pasted by operators are not coerced to numbers.
   */
  public byte[] write(
      List<String> headers, List<List<String>> rows, Collection<Integer> textColumns) {
    List<List<String>> head = headers.stream().map(h -> List.of(escape(h))).toList();
    List<List<String>> data =
        rows.stream().map(row -> row.stream().map(ExcelFiles::escape).toList()).toList();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    var writer = FastExcel.write(out).excelType(ExcelTypeEnum.XLSX).head(head);
    if (textColumns != null && !textColumns.isEmpty()) {
      writer.registerWriteHandler(new TextColumnHandler(textColumns));
    }
    writer.sheet(SHEET).doWrite(data);
    return out.toByteArray();
  }

  /**
   * Sets the default column style of selected columns to Excel text format {@code @} so long IDs
   * stay text when operators fill the template.
   */
  static final class TextColumnHandler implements SheetWriteHandler {
    private final Set<Integer> columns;

    TextColumnHandler(Collection<Integer> columns) {
      this.columns = new HashSet<>(columns);
    }

    @Override
    public void afterSheetCreate(SheetWriteHandlerContext context) {
      var sheet = context.getWriteSheetHolder().getSheet();
      Workbook workbook = sheet.getWorkbook();
      CellStyle textStyle = workbook.createCellStyle();
      textStyle.setDataFormat(workbook.createDataFormat().getFormat("@"));
      for (Integer col : columns) {
        if (col != null && col >= 0) {
          sheet.setDefaultColumnStyle(col, textStyle);
        }
      }
    }
  }

  /**
   * Prefixes {@code '} to text starting with {@code =}, {@code +}, {@code -} or {@code @} so that
   * spreadsheet programs never evaluate it as a formula (spec 06 §3).
   */
  public static String escape(String value) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    char first = value.charAt(0);
    return first == '=' || first == '+' || first == '-' || first == '@' ? "'" + value : value;
  }

  private static BusinessException findBusinessCause(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof BusinessException business) {
        return business;
      }
    }
    return null;
  }

  /** Collects rows; stops reading as soon as the row limit is exceeded. */
  private static final class RowCollector extends AnalysisEventListener<Map<Integer, String>> {
    private final List<List<String>> headerVariants;
    private final int maxRows;
    private final List<List<String>> rows = new ArrayList<>();
    private List<String> matched;
    private boolean tooMany;

    RowCollector(List<List<String>> headerVariants, int maxRows) {
      this.headerVariants = headerVariants;
      this.maxRows = maxRows;
    }

    @Override
    public void invokeHeadMap(Map<Integer, String> head, AnalysisContext context) {
      List<String> actual = cells(head, maxIndex(head) + 1);
      while (!actual.isEmpty() && actual.getLast().isEmpty()) {
        actual.removeLast();
      }
      matched =
          headerVariants.stream()
              .filter(variant -> actual.equals(variant))
              .findFirst()
              .orElse(null);
      if (matched == null) {
        throw new BusinessException(ErrorCode.TASK_FILE_HEADER_MISMATCH);
      }
    }

    @Override
    public void invoke(Map<Integer, String> data, AnalysisContext context) {
      if (matched == null) {
        throw new BusinessException(ErrorCode.TASK_FILE_HEADER_MISMATCH);
      }
      List<String> row = cells(data, matched.size());
      if (row.stream().allMatch(String::isEmpty)) {
        return;
      }
      if (rows.size() >= maxRows) {
        tooMany = true;
        throw new ExcelAnalysisStopException();
      }
      rows.add(row);
    }

    @Override
    public void doAfterAllAnalysed(AnalysisContext context) {
      // Nothing to flush: rows are kept in memory and bounded by maxRows.
    }

    private static int maxIndex(Map<Integer, String> cells) {
      return cells.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
    }

    private static List<String> cells(Map<Integer, String> source, int size) {
      List<String> result = new ArrayList<>(size);
      for (int i = 0; i < size; i++) {
        String value = source.get(i);
        result.add(value == null ? "" : value.strip());
      }
      return result;
    }
  }
}
