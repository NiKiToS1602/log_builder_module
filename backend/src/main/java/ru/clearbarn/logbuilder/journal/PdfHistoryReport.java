package ru.clearbarn.logbuilder.journal;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

final class PdfHistoryReport implements HistoryReport {
    private static final Color INK = new Color(25, 45, 59);
    private static final Color TEAL = new Color(10, 89, 92);
    private static final Color STRIPE = new Color(235, 244, 245);
    private static final int LINE = 15;
    private static final int BOTTOM = 42;

    private final PDDocument document = new PDDocument();
    private PDType0Font regular;
    private PDType0Font bold;
    private PDPageContentStream stream;
    private List<String> headers;
    private String title;
    private String heading;
    private int y;

    @Override
    public void start(String title, List<String> headers) throws IOException {
        regular = font("Regular");
        bold = font("Bold");
        this.headers = headers;
        this.title = title;
        var titleLines = lines(title, bold, 15, 515);
        heading = titleLines.size() == 1 ? titleLines.getFirst() : "События журнала";
    }

    private PDType0Font font(String style) throws IOException {
        try (var source = getClass().getResourceAsStream("/fonts/ttf/OpenSans/OpenSans-" + style + ".ttf")) {
            if (source == null) throw new IOException("Missing Open Sans font");
            return PDType0Font.load(document, source);
        }
    }

    private void page(String number) throws IOException {
        if (stream != null) stream.close();
        var page = new PDPage(PDRectangle.A4);
        document.addPage(page);
        stream = new PDPageContentStream(document, page);
        text(bold, 10, TEAL, 38, 796, "ИСТОРИЯ ЖУРНАЛА");
        text(regular, 10, INK, 465, 796, "Страница " + document.getNumberOfPages());
        text(bold, 15, INK, 38, 768, heading);
        band(728, 26, TEAL);
        text(bold, 10, Color.WHITE, 46, 737, "Поле");
        text(bold, 10, Color.WHITE, 214, 737, "Значение" + (number.isEmpty() ? "" : "   /   запись № " + number));
        y = 709;
    }

    @Override
    public void row(List<String> values) throws IOException {
        // A two-column card keeps every field readable regardless of the journal width.
        var number = values.getFirst();
        page(number);
        if (!title.equals(heading)) field(number, "Журнал", title, false);
        for (int i = 0; i < headers.size(); i++) {
            field(number, headers.get(i), values.get(i), i % 2 == 0);
        }
    }

    private void field(String number, String label, String value, boolean shaded) throws IOException {
        var labels = lines(label, bold, 10, 152);
        var contents = lines(value, regular, 10, 332);
        int count = Math.max(labels.size(), contents.size());
        if (y - count * LINE < BOTTOM && count * LINE <= 709 - BOTTOM) page(number);
        for (int line = 0; line < count; line++) {
            boolean continued = y < BOTTOM;
            if (continued) page(number);
            if (shaded) band(y - 5, LINE, STRIPE);
            if (line < labels.size()) text(bold, 10, TEAL, 46, y, labels.get(line));
            else if (continued) text(bold, 10, TEAL, 46, y, labels.getFirst());
            if (line < contents.size()) text(regular, 10, INK, 214, y, contents.get(line));
            y -= LINE;
        }
        y -= 8;
    }

    private void band(int bottom, int height, Color color) throws IOException {
        stream.setNonStrokingColor(color);
        stream.addRect(38, bottom, 519, height);
        stream.fill();
    }

    private void text(PDType0Font font, int size, Color color, int x, int baseline, String value) throws IOException {
        stream.beginText();
        stream.setNonStrokingColor(color);
        stream.setFont(font, size);
        stream.newLineAtOffset(x, baseline);
        stream.showText(value);
        stream.endText();
    }

    private List<String> lines(String value, PDType0Font font, int size, int width) throws IOException {
        var result = new ArrayList<String>();
        var line = new StringBuilder();
        float used = 0;
        for (var it = value.replace("\r\n", "\n").codePoints().iterator(); it.hasNext();) {
            int cp = it.nextInt();
            if (cp == '\n' || cp == '\r') {
                result.add(line.toString());
                line.setLength(0);
                used = 0;
                continue;
            }
            String glyph = Character.isISOControl(cp) ? " " : Character.toString(cp);
            float advance;
            try {
                advance = font.getStringWidth(glyph);
            } catch (IllegalArgumentException unsupported) {
                glyph = "?";
                advance = font.getStringWidth(glyph);
            }
            if (used + advance * size / 1000 > width) {
                int space = line.lastIndexOf(" ");
                int end = space > 0 ? space : line.length();
                result.add(line.substring(0, end));
                line.delete(0, space > 0 ? space + 1 : end);
                used = font.getStringWidth(line.toString()) * size / 1000;
            }
            line.append(glyph);
            used += advance * size / 1000;
        }
        result.add(line.toString());
        return result;
    }

    @Override
    public byte[] finish() throws IOException {
        if (stream == null) {
            page("");
            if (!title.equals(heading)) field("", "Журнал", title, false);
            if (y < BOTTOM) page("");
            text(regular, 11, INK, 46, y, "Нет событий за выбранный период.");
        }
        stream.close();
        stream = null;
        var bytes = new ByteArrayOutputStream();
        document.save(bytes);
        return bytes.toByteArray();
    }

    @Override
    public void close() throws IOException {
        try {
            if (stream != null) stream.close();
        } finally {
            document.close();
        }
    }
}
