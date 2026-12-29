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
    // The index and the visual preview must agree about dates, leading zeros
    // and percent formats. Keep only the bounded number styles for indexing.
    static final class NumberStyles {
        final List<Integer> formats = new ArrayList<>();
        final Map<Integer, String> custom = new HashMap<>();
        boolean date1904;
        private Object formatter;
        private Method raw;

        void init() throws Exception {
            formatter = cls("org.apache.poi.ss.usermodel.DataFormatter").getConstructor().newInstance();
            raw = formatter.getClass().getMethod("formatRawCellContents", double.class, int.class, String.class, boolean.class);
        }

        String display(String value, int style) {
            int num = style < 0 || style >= formats.size() ? 0 : formats.get(style);
            if (num == 0) return value.endsWith(".0") ? value.substring(0, value.length() - 2) : value;
            try {
                String fmt = custom.get(num);
                if (fmt == null && num < 164) {
                    fmt = (String)call(cls("org.apache.poi.ss.usermodel.BuiltinFormats"), "getBuiltinFormat", num);
                    if (fmt != null) custom.put(num, fmt);
                }
                if (fmt == null || fmt.length() > 100) return value;
                if (formatter == null) init();
                String result = (String)raw.invoke(formatter, Double.parseDouble(value), num, fmt, date1904);
                return result == null || result.isEmpty() || result.length() > 512 ? value : result;
            } catch (Exception ignored) { return value; }
        }
    }

    private NumberStyles numbers = new NumberStyles();
    private final List<Look> looks = new ArrayList<>();
    private int chars, cells, stringChars, merges, columnStyles, rowStyles;

    private boolean limited;

    private static final class Limit extends IOException {}

    private static final class Face {
        int kind, size = 21;
        Color ink;
    }

    private static final class Look {
        Face face;
        Color fill;
        int align;
    }

    private static final class Cell {
        final String text;
        final Look look;
        final boolean number;
        int right, bottom;
        Cell(String text, Look look, boolean number) {
            this.text = text;
            this.look = look;
            this.number = number;
        }
    }

    /** Retain at most one hit per original cell, even across a merged area. */
    private static final class Mark {
        final VisualPage.Spot spot;
        final int[] range;
        Mark(VisualPage.Spot spot, int[] range) { this.spot = spot; this.range = range; }
    }

    static final class Sheet {
        final String name, part;
        final TreeMap<Integer, TreeMap<Integer, Cell>> data = new TreeMap<>();
        final TreeSet<Integer> columns = new TreeSet<>();
        final List<int[]> widths = new ArrayList<>();
        final Map<Integer, Integer> heights = new HashMap<>();
        final Map<Cell, Mark> marks = new IdentityHashMap<>();
        List<Integer> rows, cols;
        int first, count, panels;
        int[] width, height;

        Sheet(String name, String part) {
            this.name = VisualPage.clip(name, 70);
            this.part = part;
        }

        void merge(int row, int col, int bottom, int right) {
            if (row < 1 || col < 1 || bottom < row || right < col || bottom > 1048576 || right > 16384) return;
            Cell anchor = data.containsKey(row) ? data.get(row).get(col) : null;
            if (anchor == null) return;
            // Do not conceal a second stored value in a malformed merge.
            int checked = 0;
            for (Map.Entry<Integer, TreeMap<Integer, Cell>> item : data.subMap(row, true, bottom, true).entrySet()) {
                if (++checked > ROWS) break;
                Integer other = item.getValue().ceilingKey(item.getKey() == row ? col + 1 : col);
                if (other != null && other <= right) return;
            }
            anchor.right = right;
            anchor.bottom = bottom;
            // Keep the visible part of a merge without expanding a sparse
            // A1:XFD1048576 rectangle into a spreadsheet in memory.
            for (int c = col + 1; c <= right && c < col + COLS && columns.size() < 256; c++) columns.add(c);
            for (int r = row + 1; r <= bottom && r < row + 6 && data.size() < 25000; r++)
                data.computeIfAbsent(r, k -> new TreeMap<>());
        }

        void finish(int start) {
            rows = new ArrayList<>(data.keySet());
            cols = new ArrayList<>(columns);
            panels = Math.max(1, (cols.size() + COLS - 1) / COLS);
            count = Math.max(1, (rows.size() + ROWS - 1) / ROWS) * panels;
            first = start;
            width = new int[cols.size()];
            Arrays.fill(width, CW);
            for (int[] span : widths)
                for (int c = 0; c < width.length; c++)
                    if (cols.get(c) >= span[0] && cols.get(c) <= span[1]) width[c] = span[2];
            height = new int[rows.size()];
            for (int i = 0; i < rows.size(); i++) height[i] = heights.getOrDefault(rows.get(i), RH);
        }

        void matches(VisualPage result, FragmentSearch.Needle needle) {
            marks.clear();
            if (needle == null || result.capped) return;
            for (int r = 0; r < rows.size(); r++) {
                int row = rows.get(r);
                for (Map.Entry<Integer, Cell> item : data.get(row).entrySet()) {
                    Cell cell = item.getValue();
                    int[] match = needle.find(cell.text, 0);
                    if (match == null) continue;
                    int c = Collections.binarySearch(cols, item.getKey());
                    int page = first + (r / ROWS) * panels + c / COLS;
                    String address = letters(item.getKey()) + row;
                    String snippet = cell.text.substring(Math.max(0, match[0] - 8), Math.min(cell.text.length(), match[1] + 30));
                    String location = name.length() <= 12 ? name + " · " + address : address + " · " + name;
                    VisualPage.Spot spot = result.add(page, location + "  " + snippet);
                    if (spot == null) return;
                    marks.put(cell, new Mark(spot, match));
                }
            }
        }

        /** Fixed cells per panel keep page numbers stable at both memory levels. */
        static int[] edges(int[] sizes, int start, int count, int origin, int limit) {
            int[] edge = new int[count + 1];
            int sum = 0;
            for (int i = 0; i < count; i++) sum += sizes[start + i];
            int min = origin == X ? 80 : 26;
            double factor = sum <= limit ? 1 : (double)(limit - count * min) / (sum - count * min);
            edge[0] = origin;
            for (int i = 0; i < count; i++)
                edge[i + 1] = edge[i] + min + (int)(factor * (sizes[start + i] - min));
            return edge;
        }

        void paint(VisualPage result) throws IOException {
            int local = result.page - first, firstRow = local / panels * ROWS, firstCol = local % panels * COLS;
            int nrow = Math.min(ROWS, rows.size() - firstRow), ncol = Math.min(COLS, cols.size() - firstCol);
            String span = nrow == 0 ? "空表" : rows.get(firstRow) + "–" + rows.get(firstRow + nrow - 1) + " 行";
            result.title = name + "  ·  " + span;
            boolean compact = Boolean.getBoolean("desk.preview.compact");
            int[] xs = edges(width, firstCol, ncol, X, compact ? 1330 : 1800);
            int[] ys = edges(height, firstRow, nrow, Y, compact ? 1170 : 1620);
            int W = Math.max(X + 2 * CW, xs[ncol]) + 22;
            int h = Math.max(Y + 3 * RH, ys[nrow]) + 36;
            VisualPage.dimensions(W, h);
            result.image = new BufferedImage(W, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = RichOffice.graphics(result.image);
            try {
                g.setFont(RichOffice.font(25, Font.BOLD));
                g.setColor(new Color(0x136554));
                g.drawString(RichOffice.fit(g.getFontMetrics(), result.title, W - 50), 22, 35);
                g.setColor(new Color(0xE2F0EB));
                g.fillRect(15, 50, xs[ncol] - 15, 44);
                g.setColor(new Color(0x185A4E));
                g.setFont(RichOffice.font(21, Font.BOLD));
                for (int c = 0; c < ncol; c++) {
                    String name = letters(cols.get(firstCol + c));
                    g.drawString(name, (xs[c] + xs[c + 1] - g.getFontMetrics().stringWidth(name)) / 2, 80);
                }
                if (nrow == 0) g.drawString("当前工作表无可显示的单元格", X, Y + 52);
                boolean[][] covered = new boolean[nrow][ncol];
                for (int r = 0; r < nrow; r++) {
                    int y = ys[r], row = rows.get(firstRow + r);
                    g.setColor(new Color(0xEAF1EE));
                    g.fillRect(15, y, X - 15, ys[r + 1] - y);
                    g.setColor(new Color(0x33675E));
                    g.setFont(RichOffice.font(16, Font.PLAIN));
                    String number = Integer.toString(row);
                    g.drawString(number, X - 6 - g.getFontMetrics().stringWidth(number), (y + ys[r + 1]) / 2 + 6);
                    for (int c = 0; c < ncol; c++) {
                        if (covered[r][c]) continue;
                        Cell cell = data.get(row).get(cols.get(firstCol + c));
                        int right = c + 1, bottom = r + 1;
                        if (cell != null && cell.right > 0) {
                            while (right < ncol && cols.get(firstCol + right) <= cell.right) right++;
                            while (bottom < nrow && rows.get(firstRow + bottom) <= cell.bottom) bottom++;
                            for (int i = r; i < bottom; i++) Arrays.fill(covered[i], c, right, true);
                        }
                        Rectangle box = new Rectangle(xs[c], y, xs[right] - xs[c], ys[bottom] - y);
                        paintCell(g, cell, box);
                    }
                }
            } finally { g.dispose(); }
        }

        private void paintCell(Graphics2D g, Cell cell, Rectangle box) {
            Look style = cell == null ? null : cell.look;
            if (style != null && style.fill != null) {
                g.setColor(style.fill);
                g.fill(box);
            }
            g.setColor(new Color(0xCED8DF));
            g.draw(box);
            if (cell == null) return;
            Mark mark = marks.get(cell);
            if (mark != null && mark.spot.boxes.isEmpty()) mark.spot.box(box);
            Face face = style == null ? null : style.face;
            int size = Math.min(box.height - 4, face == null ? 21 : face.size);
            g.setFont(RichOffice.font(Math.max(11, size), face == null ? Font.PLAIN : face.kind));
            FontMetrics fm = g.getFontMetrics();
            String text = RichOffice.window(fm, cell.text, box.width - 16, mark == null ? null : mark.range);
            g.setColor(face != null && face.ink != null ? face.ink : new Color(0x203443));
            int align = style == null ? 0 : style.align;
            int left = align == 2 ? (box.width - fm.stringWidth(text)) / 2 :
                    align == 3 || align == 0 && cell.number ? box.width - 8 - fm.stringWidth(text) : 8;
            Shape clip = g.getClip();
            g.clipRect(box.x + 1, box.y + 1, box.width - 2, box.height - 2);
            g.drawString(text, box.x + left, box.y + (box.height + fm.getAscent() - fm.getDescent()) / 2);
            g.setClip(clip);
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

    private void cell(Sheet sheet, int row, int col, String value, Look look, boolean number) throws IOException {
        if (row < 1 || col < 1 || row > 1048576 || col > 16384 || value == null || value.isEmpty()) return;
        if (++cells > 80000 || (chars += value.length()) > 1_500_000 ||
                sheet.data.size() >= 25000 && !sheet.data.containsKey(row) ||
                sheet.columns.size() >= 256 && !sheet.columns.contains(col)) throw new Limit();
        value = value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        sheet.data.computeIfAbsent(row, k -> new TreeMap<>()).put(col, new Cell(value, look, number));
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

    private static int points(String raw, double scale, int min, int max, int fallback) {
        try {
            double n = Double.parseDouble(raw) * scale;
            if (n > 0 && Double.isFinite(n)) return (int)Math.max(min, Math.min(max, Math.round(n)));
        } catch (NumberFormatException ignored) {}
        return fallback;
    }

    private static int alignment(String name) {
        if ("left".equalsIgnoreCase(name)) return 1;
        if ("center".equalsIgnoreCase(name) || "centerContinuous".equalsIgnoreCase(name)) return 2;
        if ("right".equalsIgnoreCase(name)) return 3;
        return 0;
    }

    private static Color color(XMLStreamReader r) {
        Color color = RichOffice.rgb(RichOffice.attr(r, "rgb"));
        if (color != null) return color;
        int idx = RichOffice.number(RichOffice.attr(r, "indexed"), -1);
        if (idx >= 0 && idx < 16) return new Color(new int[]{0, 0xFFFFFF, 0xFF0000, 0x00FF00,
                0x0000FF, 0xFFFF00, 0xFF00FF, 0x00FFFF}[idx % 8]);
        return null;
    }

    private void loadStyles(RichOffice book) throws Exception {
        if (!book.has("xl/styles.xml")) return;
        book.parse("xl/styles.xml", new RichOffice.Visitor() {
            final List<Face> faces = new ArrayList<>();
            final List<Color> fills = new ArrayList<>();
            boolean inStyles, inFonts, inFills, solid;
            Face face;
            Look look;
            Color fill;
            public void visit(XMLStreamReader r, int event, String key) throws Exception {
                if (key.equals("cellXfs")) inStyles = event == START_ELEMENT;
                if (key.equals("fonts")) inFonts = event == START_ELEMENT;
                if (key.equals("fills")) inFills = event == START_ELEMENT;
                if (event == END_ELEMENT) {
                    if (key.equals("xf")) look = null;
                    if (key.equals("font") && face != null) { faces.add(face); face = null; }
                    if (key.equals("fill") && inFills) {
                        if (fills.size() >= 8192) throw new Limit();
                        fills.add(solid ? fill : null);
                    }
                }
                if (event != START_ELEMENT) return;
                if (inFonts && key.equals("font")) {
                    if (faces.size() >= 8192) throw new Limit();
                    face = new Face();
                }
                if (face != null) {
                    String val = RichOffice.attr(r, "val");
                    if (key.equals("sz")) face.size = points(val, 2, 14, 36, 21);
                    if (key.equals("color")) face.ink = color(r);
                    if (key.equals("b") && !val.matches("false|0")) face.kind |= Font.BOLD;
                    if (key.equals("i") && !val.matches("false|0")) face.kind |= Font.ITALIC;
                }
                if (inFills) {
                    if (key.equals("fill")) { fill = null; solid = false; }
                    if (key.equals("patternFill")) solid = "solid".equals(RichOffice.attr(r, "patternType"));
                    if (key.equals("fgColor")) fill = color(r);
                }
                int id = RichOffice.number(RichOffice.attr(r, "numFmtId"), 0);
                if (key.equals("numFmt") && numbers.custom.size() < 4096) {
                    String pattern = RichOffice.attr(r, "formatCode");
                    if (pattern.length() <= 100) numbers.custom.put(id, pattern);
                }
                if (key.equals("xf") && inStyles) {
                    if (numbers.formats.size() >= 65536) throw new Limit();
                    numbers.formats.add(id);
                    look = new Look();
                    int font = RichOffice.number(RichOffice.attr(r, "fontId"), 0);
                    int bg = RichOffice.number(RichOffice.attr(r, "fillId"), 0);
                    if (font >= 0 && font < faces.size()) look.face = faces.get(font);
                    if (bg >= 0 && bg < fills.size()) look.fill = fills.get(bg);
                    looks.add(look);
                }
                if (key.equals("alignment") && look != null) look.align = alignment(RichOffice.attr(r, "horizontal"));
            }
        });
    }

    private void merge(Sheet sheet, String area) throws IOException {
        if (++merges > 4096) throw new Limit();
        if (!area.matches("[A-Za-z]{1,3}[0-9]{1,7}:[A-Za-z]{1,3}[0-9]{1,7}")) return;
        String[] parts = area.toUpperCase(Locale.ROOT).split(":");
        int c1 = column(parts[0], -1), c2 = column(parts[1], -1);
        int r1 = RichOffice.number(parts[0].substring(letters(c1).length()), -1);
        int r2 = RichOffice.number(parts[1].substring(letters(c2).length()), -1);
        sheet.merge(r1, c1, r2, c2);
    }

    private String value(String type, String rawValue, int style) {
        if ("s".equals(type)) {
            int i = RichOffice.number(rawValue, -1);
            return i < 0 || i >= strings.size() ? "" : strings.get(i);
        }
        if ("b".equals(type)) return "1".equals(rawValue) ? "TRUE" : "FALSE";
        if (!type.isEmpty() && !"n".equals(type) || rawValue.isEmpty() || rawValue.length() > 40) return rawValue;
        return numbers.display(rawValue, style);
    }

    private void readSheet(RichOffice book, Sheet sheet) throws Exception {
        book.parse(sheet.part, new RichOffice.Visitor() {
            int row, col, style;
            String type = "";
            StringBuilder buffer;
            boolean capture;
            public void visit(XMLStreamReader r, int event, String key) throws Exception {
                if (event == START_ELEMENT) {
                    if (key.equals("col")) {
                        if (++columnStyles > 4096) throw new Limit();
                        int lo = RichOffice.number(RichOffice.attr(r, "min"), 1);
                        int hi = RichOffice.number(RichOffice.attr(r, "max"), lo);
                        sheet.widths.add(new int[]{lo, hi, points(RichOffice.attr(r, "width"), 16, 105, 430, CW)});
                    }
                    if (key.equals("mergeCell")) merge(sheet, RichOffice.attr(r, "ref"));
                    if (key.equals("row")) {
                        row = RichOffice.number(RichOffice.attr(r, "r"), row + 1);
                        col = 0;
                        String ht = RichOffice.attr(r, "ht");
                        if (!ht.isEmpty() && ++rowStyles <= 80000)
                            sheet.heights.put(row, points(ht, 2.5, 38, 125, RH));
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
                        Look look = style >= 0 && style < looks.size() ? looks.get(style) : null;
                        cell(sheet, row, col, value(type, buffer.toString(), style), look, type.isEmpty() || type.equals("n"));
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
                if (key.equals("workbookPr")) numbers.date1904 = RichOffice.attr(r, "date1904").matches("1|true");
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

    /** Read stored BIFF values. Never run formulas, macros or external links. */
    private String legacyValue(Object cell, Object style, int type) throws Exception {
        switch (type) {
            case 0:
                double number = ((Number)call(cell, "getNumericCellValue")).doubleValue();
                int format = ((Number)call(style, "getDataFormat")).intValue();
                String pattern = (String)call(style, "getDataFormatString");
                if (pattern == null || pattern.length() > 100) return Double.toString(number);
                return (String)numbers.raw.invoke(numbers.formatter, number, format, pattern, numbers.date1904);
            case 1: return (String)call(cell, "getStringCellValue");
            case 4: return (Boolean)call(cell, "getBooleanCellValue") ? "TRUE" : "FALSE";
            default: return "";
        }
    }

    private static Color palette(Object book, Object index) throws Exception {
        if (index == null || ((Number)index).intValue() >= 64) return null;
        Object colors = call(book, "getCustomPalette");
        Object c = colors.getClass().getMethod("getColor", short.class).invoke(colors, index);
        if (c == null) return null;
        short[] triplet = (short[])call(c, "getTriplet");
        return new Color(triplet[0], triplet[1], triplet[2]);
    }

    private static Look legacyStyle(Object book, Object style) {
        Look result = new Look();
        try {
            result.align = alignment(String.valueOf(call(style, "getAlignmentEnum")));
            if ("SOLID_FOREGROUND".equals(String.valueOf(call(style, "getFillPatternEnum"))))
                result.fill = palette(book, call(style, "getFillForegroundColor"));
            Object font = book.getClass().getMethod("getFontAt", short.class).invoke(book, call(style, "getFontIndex"));
            Face face = new Face();
            if ((Boolean)call(font, "getBold")) face.kind |= Font.BOLD;
            if ((Boolean)call(font, "getItalic")) face.kind |= Font.ITALIC;
            face.size = points(String.valueOf(call(font, "getFontHeightInPoints")), 2, 14, 36, 21);
            face.ink = palette(book, call(font, "getColor"));
            result.face = face;
        } catch (Exception unsupported) { /* Older BIFF styles fall back to the default face. */ }
        return result;
    }

    private void legacy(File file) throws Exception {
        try (InputStream source = new BufferedInputStream(new FileInputStream(file));
             Closeable book = (Closeable)cls("org.apache.poi.hssf.usermodel.HSSFWorkbook")
                     .getConstructor(InputStream.class).newInstance(source)) {
            Method format = numbers.formatter.getClass().getMethod("formatCellValue", cls("org.apache.poi.ss.usermodel.Cell"));
            Method styleOf = cls("org.apache.poi.ss.usermodel.Cell").getMethod("getCellStyle");
            Method typeOf = cls("org.apache.poi.ss.usermodel.Cell").getMethod("getCellType");
            Method indexOf = cls("org.apache.poi.ss.usermodel.CellStyle").getMethod("getIndex");
            Method colOf = cls("org.apache.poi.ss.usermodel.Cell").getMethod("getColumnIndex");
            Map<Object, Look> styles = new HashMap<>();
            int count = (Integer)call(book, "getNumberOfSheets");
            limited = count > 128;
            for (int n = 0; n < Math.min(count, 128); n++) {
                Sheet dest = new Sheet((String)call(book, "getSheetName", n), null);
                sheets.add(dest);
                Object sourceSheet = call(book, "getSheetAt", n);
                for (Object row : (Iterable<?>)sourceSheet) {
                    int r = (Integer)call(row, "getRowNum") + 1;
                    if (++rowStyles <= 80000)
                        dest.heights.put(r, points(String.valueOf(call(row, "getHeightInPoints")), 2.5, 38, 125, RH));
                    for (Object c : (Iterable<?>)row) {
                        int col = (Integer)colOf.invoke(c) + 1;
                        Object style = styleOf.invoke(c), index = indexOf.invoke(style);
                        Look look = styles.get(index);
                        if (look == null) {
                            look = legacyStyle(book, style);
                            styles.put(index, look);
                        }
                        int type = (Integer)typeOf.invoke(c);
                        String text;
                        if (type == 2) {
                            type = (Integer)call(c, "getCachedFormulaResultType");
                            text = legacyValue(c, style, type);
                        } else text = (String)format.invoke(numbers.formatter, c);
                        cell(dest, r, col, text, look, type == 0);
                    }
                }
                int regions = (Integer)call(sourceSheet, "getNumMergedRegions");
                for (int i = 0; i < regions; i++) {
                    if (++merges > 4096) throw new Limit();
                    Object region = call(sourceSheet, "getMergedRegion", i);
                    dest.merge((Integer)call(region, "getFirstRow") + 1, (Integer)call(region, "getFirstColumn") + 1,
                            (Integer)call(region, "getLastRow") + 1, (Integer)call(region, "getLastColumn") + 1);
                }
                for (int c : dest.columns) {
                    int width = (Integer)call(sourceSheet, "getColumnWidth", c - 1);
                    dest.widths.add(new int[]{c, c, Math.max(105, Math.min(430, width / 16))});
                }
            }
        }
    }

    static RichWorkbook open(File file, String type) throws Exception {
        RichWorkbook book = new RichWorkbook();
        book.numbers.init();
        try {
            if (type.equals("XLSX")) book.modern(file);
            else book.legacy(file);
        } catch (Limit stop) { book.limited = true; }
        book.strings.clear();
        book.numbers = null;
        book.looks.clear();
        int pages = 0;
        for (Iterator<Sheet> it = book.sheets.iterator(); it.hasNext();) {
            Sheet sheet = it.next();
            sheet.finish(pages + 1);
            if (pages + sheet.count > VisualPage.PAGES) {
                book.limited = true;
                it.remove();
                continue;
            }
            pages += sheet.count;
        }
        return book;
    }

    private String query;
    private VisualPage layout;

    VisualPage view(int requested, String term) throws IOException {
        if (!term.equals(query)) {
            layout = new VisualPage();
            FragmentSearch.Needle needle = term.isEmpty() ? null : PreviewMatch.needle(term);
            for (Sheet sheet : sheets) {
                layout.tabs.add(new VisualPage.Tab(sheet.first, sheet.name));
                layout.total += sheet.count;
                sheet.matches(layout, needle);
            }
            layout.matches.sort(Comparator.comparingInt(spot -> spot.page));
            layout.warning = limited ? "工作簿超出预览上限，仅展示部分单元格" : "省略空行空列，按命中单元格计数";
            query = term;
        }
        VisualPage result = layout.frame(requested);
        for (Sheet sheet : sheets) {
            if (result.page >= sheet.first && result.page < sheet.first + sheet.count) {
                sheet.paint(result);
                break;
            }
        }
        return result;
    }

    static VisualPage render(File file, String type, int requested, String term) throws Exception {
        return open(file, type).view(requested, term);
    }
}
