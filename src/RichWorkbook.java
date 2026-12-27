// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Method;
import java.util.*;
import java.util.List;
import javax.xml.stream.XMLStreamReader;
import static javax.xml.stream.XMLStreamConstants.*;

/** Paged, read-only cell grids. Keep original sheet, row and column coordinates, omitting empty spans. */
final class RichWorkbook extends EngineBridge {
    private static final int COLS = 6, ROWS = 28, X = 86, Y = 94, CW = 240, RH = 51;

    private final List<Sheet> sheets = new ArrayList<>();
    private final List<String> strings = new ArrayList<>();
    private final List<Integer> formats = new ArrayList<>();
    private final Map<Integer, String> custom = new HashMap<>();
    private int chars, cells, stringChars;
    private boolean date1904;
    private Object formatter;
    private Method raw;
    private boolean limited;

    private static final class Limit extends IOException {}

    static final class Sheet {
        final String name, part;
        final TreeMap<Integer, TreeMap<Integer, String>> data = new TreeMap<>();
        final TreeSet<Integer> columns = new TreeSet<>();
        List<Integer> rows, cols;
        int first, count, panels;
        Sheet(String name, String part) {
            this.name = VisualPage.clip(name, 70);
            this.part = part;
        }
        void finish(int start) {
            rows = new ArrayList<>(data.keySet());
            cols = new ArrayList<>(columns);
            panels = Math.max(1, (cols.size() + COLS - 1) / COLS);
            count = Math.max(1, (rows.size() + ROWS - 1) / ROWS) * panels;
            first = start;
        }
        void matches(VisualPage result, String term) {
            if (term.isEmpty()) return;
            FragmentSearch.Needle needle = new FragmentSearch.Needle(term);
            for (int r = 0; r < rows.size(); r++) {
                int row = rows.get(r);
                for (Map.Entry<Integer, String> cell : data.get(row).entrySet()) {
                    int[] match = needle.find(cell.getValue(), 0);
                    if (match == null) continue;
                    int c = Collections.binarySearch(cols, cell.getKey());
                    int page = first + (r / ROWS) * panels + c / COLS;
                    String address = letters(cell.getKey()) + row;
                    String value = cell.getValue();
                    String snippet = value.substring(Math.max(0, match[0] - 8), Math.min(value.length(), match[1] + 30));
                    VisualPage.Spot spot = result.add(page, name + " · " + address + "  " + snippet);
                    if (spot == null) return;
                    spot.box(new Rectangle(X + (c % COLS) * CW, Y + (r % ROWS) * RH, CW, RH));
                }
            }
        }

        void paint(VisualPage result) {
            int local = result.page - first, firstRow = local / panels * ROWS, firstCol = local % panels * COLS;
            int nrow = Math.min(ROWS, rows.size() - firstRow), ncol = Math.min(COLS, cols.size() - firstCol);
            String span = nrow == 0 ? "空表" : rows.get(firstRow) + "–" + rows.get(firstRow + nrow - 1) + " 行";
            result.title = name + "  ·  " + span;
            int W = X + CW * Math.max(2, ncol) + 22;
            int h = Y + Math.max(3, nrow) * RH + 36;
            result.image = new BufferedImage(W, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = RichOffice.graphics(result.image);
            try {
                g.setFont(RichOffice.font(25, Font.BOLD));
                g.setColor(new Color(0x136554));
                g.drawString(RichOffice.fit(g.getFontMetrics(), result.title, W - 50), 22, 35);
                g.setColor(new Color(0xE2F0EB));
                g.fillRect(15, 50, W - 37, 44);
                g.setColor(new Color(0x185A4E));
                g.setFont(RichOffice.font(21, Font.BOLD));
                for (int c = 0; c < ncol; c++) {
                    String name = letters(cols.get(firstCol + c));
                    g.drawString(name, X + c * CW + (CW - g.getFontMetrics().stringWidth(name)) / 2, 80);
                }
                if (nrow == 0) g.drawString("当前工作表无可显示的单元格", X, Y + 52);
                for (int r = 0; r < nrow; r++) {
                    int y = Y + r * RH, row = rows.get(firstRow + r);
                    g.setColor(new Color((r & 1) == 0 ? 0xF5F8FA : 0xFFFFFF));
                    g.fillRect(15, y, W - 37, RH);
                    g.setColor(new Color(0xEAF1EE));
                    g.fillRect(15, y, X - 15, RH);
                    g.setColor(new Color(0x33675E));
                    g.setFont(RichOffice.font(16, Font.PLAIN));
                    String number = Integer.toString(row);
                    g.drawString(number, X - 6 - g.getFontMetrics().stringWidth(number), y + 32);
                    g.setFont(RichOffice.font(21, Font.PLAIN));
                    for (int c = 0; c < ncol; c++) {
                        int x = X + c * CW;
                        g.setColor(new Color(0xDAE2E8));
                        g.drawRect(x, y, CW, RH);
                        String cell = data.get(row).get(cols.get(firstCol + c));
                        if (cell == null) continue;
                        g.setColor(new Color(0x203443));
                        g.drawString(RichOffice.fit(g.getFontMetrics(), cell, CW - 20), x + 10, y + 33);
                    }
                }
            } finally { g.dispose(); }
        }
    }

    static String letters(int column) {
        StringBuilder label = new StringBuilder();
        for (int n = column; n > 0; n = (n - 1) / 26) label.append((char)('A' + (n - 1) % 26));
        return label.reverse().toString();
    }

    static int column(String address, int fallback) {
        int n = 0;
        for (int i = 0; i < Math.min(4, address.length()); i++) {
            char c = Character.toUpperCase(address.charAt(i));
            if (c < 'A' || c > 'Z') break;
            n = n * 26 + c - 'A' + 1;
        }
        return n > 0 ? n : fallback;
    }

    private void cell(Sheet sheet, int row, int col, String value) throws IOException {
        if (row < 1 || col < 1 || row > 1048576 || col > 16384 || value == null || value.isEmpty()) return;
        if (++cells > 80000 || (chars += value.length()) > 1_500_000 ||
                sheet.data.size() >= 25000 && !sheet.data.containsKey(row) ||
                sheet.columns.size() >= 256 && !sheet.columns.contains(col)) throw new Limit();
        value = value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        sheet.data.computeIfAbsent(row, k -> new TreeMap<>()).put(col, value);
        sheet.columns.add(col);
    }

    private void loadStrings(RichOffice book) throws Exception {
        if (!book.has("xl/sharedStrings.xml")) return;
        book.parse("xl/sharedStrings.xml", new RichOffice.Visitor() {
            StringBuilder item;
            boolean text, phonetic;
            public void visit(XMLStreamReader r, int event, String key) throws Exception {
                if (event == START_ELEMENT) {
                    if (key.equals("si")) item = new StringBuilder();
                    if (key.equals("rPh")) phonetic = true;
                    if (key.equals("t") && !phonetic) text = true;
                } else if (event == END_ELEMENT) {
                    if (key.equals("rPh")) phonetic = false;
                    if (key.equals("t")) text = false;
                    if (key.equals("si") && item != null) {
                        if (strings.size() >= 120000) throw new Limit();
                        strings.add(item.toString());
                        item = null;
                    }
                } else if (text && item != null) {
                    if ((stringChars += r.getTextLength()) > 3_000_000) throw new Limit();
                    item.append(r.getText());
                }
            }
        });
    }

    private void loadStyles(RichOffice book) throws Exception {
        if (!book.has("xl/styles.xml")) return;
        book.parse("xl/styles.xml", new RichOffice.Visitor() {
            boolean inStyles;
            public void visit(XMLStreamReader r, int event, String key) throws Exception {
                if (key.equals("cellXfs")) inStyles = event == START_ELEMENT;
                if (event != START_ELEMENT) return;
                int id = RichOffice.number(RichOffice.attr(r, "numFmtId"), 0);
                if (key.equals("numFmt") && custom.size() < 4096) {
                    String pattern = RichOffice.attr(r, "formatCode");
                    if (pattern.length() <= 100) custom.put(id, pattern);
                }
                if (key.equals("xf") && inStyles) {
                    if (formats.size() >= 65536) throw new Limit();
                    formats.add(id);
                }
            }
        });
    }

    private String value(String type, String rawValue, int style) {
        if ("s".equals(type)) {
            int i = RichOffice.number(rawValue, -1);
            return i < 0 || i >= strings.size() ? "" : strings.get(i);
        }
        if ("b".equals(type)) return "1".equals(rawValue) ? "TRUE" : "FALSE";
        if (!type.isEmpty() && !"n".equals(type) || rawValue.isEmpty() || rawValue.length() > 40) return rawValue;
        int num = style < 0 || style >= formats.size() ? 0 : formats.get(style);
        if (num == 0) return rawValue.endsWith(".0") ? rawValue.substring(0, rawValue.length() - 2) : rawValue;
        try {
            String fmt = custom.get(num);
            if (fmt == null) fmt = (String)call(cls("org.apache.poi.ss.usermodel.BuiltinFormats"), "getBuiltinFormat", num);
            if (fmt == null) return rawValue;
            return (String)raw.invoke(formatter, Double.parseDouble(rawValue), num, fmt, date1904);
        } catch (Exception ignored) { return rawValue; }
    }

    private void readSheet(RichOffice book, Sheet sheet) throws Exception {
        book.parse(sheet.part, new RichOffice.Visitor() {
            int row, col, style;
            String type = "";
            StringBuilder buffer;
            boolean capture;
            public void visit(XMLStreamReader r, int event, String key) throws Exception {
                if (event == START_ELEMENT) {
                    if (key.equals("row")) {
                        row = RichOffice.number(RichOffice.attr(r, "r"), row + 1);
                        col = 0;
                    }
                    if (key.equals("c")) {
                        col = column(RichOffice.attr(r, "r"), col + 1);
                        type = RichOffice.attr(r, "t");
                        style = RichOffice.number(RichOffice.attr(r, "s"), 0);
                        buffer = new StringBuilder();
                    }
                    if (key.equals("v") || "inlineStr".equals(type) && key.equals("t")) capture = true;
                } else if (event == END_ELEMENT) {
                    if (key.equals("c") && buffer != null) {
                        cell(sheet, row, col, value(type, buffer.toString(), style));
                        buffer = null;
                    }
                    if (key.equals("v") || key.equals("t")) capture = false;
                } else if (capture && buffer != null) {
                    if (buffer.length() + r.getTextLength() > 65536) throw new Limit();
                    buffer.append(r.getText());
                }
            }
        });
    }

    private void modern(File file) throws Exception {
        try (RichOffice book = new RichOffice(file)) {
            book.relationships("xl/workbook.xml");
            List<Sheet> ordered = new ArrayList<>();
            book.parse("xl/workbook.xml", (r, event, key) -> {
                if (event != START_ELEMENT) return;
                if (key.equals("workbookPr")) date1904 = RichOffice.attr(r, "date1904").matches("1|true");
                if (!key.equals("sheet")) return;
                if (ordered.size() >= 128) { limited = true; return; }
                String name = RichOffice.attr(r, "name");
                String target = book.rel.get(RichOffice.attr(r, "id"));
                if (target != null && target.startsWith("xl/worksheets/"))
                    ordered.add(new Sheet(name, target));
                else limited = true;
            });
            loadStrings(book);
            loadStyles(book);
            for (Sheet sheet : ordered) {
                sheets.add(sheet);
                readSheet(book, sheet);
            }
        }
    }

    private void legacy(File file) throws Exception {
        try (InputStream source = new BufferedInputStream(new FileInputStream(file));
             Closeable book = (Closeable)cls("org.apache.poi.hssf.usermodel.HSSFWorkbook")
                     .getConstructor(InputStream.class).newInstance(source)) {
            Method format = formatter.getClass().getMethod("formatCellValue", cls("org.apache.poi.ss.usermodel.Cell"));
            int count = (Integer)call(book, "getNumberOfSheets");
            limited = count > 128;
            for (int n = 0; n < Math.min(count, 128); n++) {
                Sheet dest = new Sheet((String)call(book, "getSheetName", n), null);
                sheets.add(dest);
                for (Object row : (Iterable<?>)call(book, "getSheetAt", n)) {
                    int r = (Integer)call(row, "getRowNum") + 1;
                    for (Object c : (Iterable<?>)row) {
                        int col = (Integer)call(c, "getColumnIndex") + 1;
                        String value = (String)format.invoke(formatter, c);
                        cell(dest, r, col, value);
                    }
                }
            }
        }
    }

    static VisualPage render(File file, String type, int requested, String term) throws Exception {
        RichWorkbook book = new RichWorkbook();
        book.formatter = cls("org.apache.poi.ss.usermodel.DataFormatter").getConstructor().newInstance();
        book.raw = book.formatter.getClass().getMethod("formatRawCellContents", double.class, int.class, String.class, boolean.class);
        try {
            if (type.equals("XLSX")) book.modern(file);
            else book.legacy(file);
        } catch (Limit stop) { book.limited = true; }
        VisualPage result = new VisualPage();
        for (Sheet sheet : book.sheets) {
            sheet.finish(result.total + 1);
            if (result.total + sheet.count > VisualPage.PAGES) { book.limited = true; break; }
            result.tabs.add(new VisualPage.Tab(sheet.first, sheet.name));
            result.total += sheet.count;
            sheet.matches(result, term);
        }
        result.choose(requested);
        for (Sheet sheet : book.sheets) {
            if (result.page >= sheet.first && result.page < sheet.first + sheet.count) {
                sheet.paint(result);
                break;
            }
        }
        result.warning = book.limited ? "工作簿超出预览上限，仅展示部分单元格" : "省略空行空列，按单元格定位";
        return result;
    }
}
