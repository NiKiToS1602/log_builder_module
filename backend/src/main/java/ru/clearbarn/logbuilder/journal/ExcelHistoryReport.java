package ru.clearbarn.logbuilder.journal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class ExcelHistoryReport implements HistoryReport {
    private static final SpreadsheetVersion LIMITS = SpreadsheetVersion.EXCEL2007;
    private final SXSSFWorkbook workbook = new SXSSFWorkbook(100);
    private final CellStyle heading = workbook.createCellStyle();
    private final CellStyle body = workbook.createCellStyle();
    private int nextRow;

    @Override
    public void start(String title, List<String> headers) {
        var sheet = workbook.createSheet("История");
        if (headers.size() > LIMITS.getMaxColumns()) throw overflow();
        var font = workbook.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.WHITE.getIndex());
        heading.setFont(font);
        heading.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
        heading.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        heading.setWrapText(true);
        body.setWrapText(true);
        body.setVerticalAlignment(VerticalAlignment.TOP);
        for (int i = 0; i < headers.size(); i++) sheet.setColumnWidth(i, (i == 0 ? 12 : 34) * 256);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, headers.size() - 1));
        sheet.createFreezePane(1, 2);
        row(List.of(title));
        row(headers);
    }

    @Override
    public void row(List<String> values) {
        if (nextRow >= LIMITS.getMaxRows()) throw overflow();
        var row = workbook.getSheetAt(0).createRow(nextRow++);
        for (int i = 0; i < values.size(); i++) {
            String text = values.get(i);
            if (text.length() > LIMITS.getMaxTextLength()) throw overflow();
            var cell = row.createCell(i);
            cell.setCellStyle(nextRow <= 2 ? heading : body);
            // String cells also preserve formulas supplied as text, leading zeroes and exact decimals.
            cell.setCellValue(text);
        }
    }

    private ResponseStatusException overflow() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
            "Превышены ограничения листа или ячейки Excel. Уточните фильтры или выберите PDF.");
    }

    @Override
    public byte[] finish() throws IOException {
        var bytes = new ByteArrayOutputStream();
        workbook.write(bytes);
        return bytes.toByteArray();
    }

    @Override
    public void close() throws IOException {
        workbook.close();
    }
}
