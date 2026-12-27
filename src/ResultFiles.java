// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

/** Export flat text cells, never workbook formulas or external links. */
final class ResultFiles {
    private static final String SHEET = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String TYPES = "application/vnd.openxmlformats-officedocument.spreadsheetml.";
    private static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    private ResultFiles() {}

    static final class Row {
        final String[] cells;
        final File file;
        final long modified;
        Row(DeskUI.Hit h) {
            file = new File(h.path);
            modified = h.time;
            String[] entry = {h.name, h.path, h.ext, h.date, Long.toString(h.kb), h.source,
                    h.matchCount == 0 ? "" : (h.countComplete ? "" : "≥") + h.matchCount};
            cells = entry;
        }
    }

    private static void part(ZipOutputStream zip, String path, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write((XML + content).getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static void line(Writer out, int i, String[] cells) throws IOException {
        out.write("<row r=\"" + i + "\">");
        for (int c = 0; c < cells.length; c++) {
            out.write("<c r=\"" + (char)('A' + c) + i + "\" ");
            if (i > 1 && c == 4) out.write("t=\"n\"><v>" + cells[c] + "</v>");
            else {
                out.write("t=\"inlineStr\"><is><t xml:space=\"preserve\">");
                String s = cells[c] == null ? "" : cells[c];
                for (int j = 0; j < s.length() && j < 32767; ) {
                    int cp = s.codePointAt(j);
                    j += Character.charCount(cp);
                    if (cp == '&') out.write("&amp;");
                    else if (cp == '<') out.write("&lt;");
                    else if (cp == '>') out.write("&gt;");
                    else if (cp == '_' && j + 5 < s.length() && (s.charAt(j) == 'x' || s.charAt(j) == 'X')
                            && s.charAt(j+5) == '_' && s.substring(j+1,j+5).matches("[0-9A-Fa-f]{4}"))
                        out.write("_x005F_");
                    else if (cp >= 32 && cp != 65534 && cp != 65535 && (cp < 0xd800 || cp > 0xdfff) && j <= 32767)
                        out.write(Character.toChars(cp));
                    else out.write(' ');
                }
                out.write("</t></is>");
            }
            out.write("</c>");
        }
        out.write("</row>");
    }

    private static void writeWorkbook(Path file, List<Row> entries, BooleanSupplier cancel) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(file,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)))) {
            part(zip, "[Content_Types].xml",
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"" + TYPES + "sheet.main+xml\"/>"
                    + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"" + TYPES + "worksheet+xml\"/></Types>");
            String root = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"" + REL;
            part(zip, "_rels/.rels", root + "/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>");
            part(zip, "xl/workbook.xml", "<workbook xmlns=\"" + SHEET + "\" xmlns:r=\"" + REL
                    + "\"><sheets><sheet name=\"搜索结果\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            part(zip, "xl/_rels/workbook.xml.rels", root + "/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
            zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            Writer out = new BufferedWriter(new OutputStreamWriter(zip, StandardCharsets.UTF_8));
            out.write(XML + "<worksheet xmlns=\"" + SHEET + "\"><sheetViews><sheetView workbookViewId=\"0\">"
                    + "<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>"
                    + "</sheetView></sheetViews><cols>");
            int n = 0;
            for (int width : new int[]{36, 82, 12, 16, 15, 18, 14}) {
                n++;
                out.write("<col min=\"" + n + "\" max=\"" + n + "\" width=\"" + width + "\" customWidth=\"1\"/>");
            }
            out.write("</cols><sheetData>");
            int i = 1;
            line(out, i, new String[]{"文件名", "完整路径", "类型", "修改日期", "大小 (KiB)", "匹配来源", "已知命中数"});
            for (Row row : entries) {
                if (cancel.getAsBoolean()) throw new InterruptedIOException();
                line(out, ++i, row.cells);
            }
            out.write("</sheetData><autoFilter ref=\"A1:G" + i + "\"/></worksheet>");
            out.flush();
            zip.closeEntry();
        }
    }

    static Path destination(Path parent) throws IOException {
        Path p = parent.toAbsolutePath().normalize();
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) || !p.toRealPath().equals(p) || p.startsWith(DeskStart.home.toPath())
                || p.startsWith(DeskLibrary.cfg.store.toPath()) || p.startsWith(DeskLibrary.base.toPath()))
            throw new IOException("请选择资料库和程序数据目录以外的普通文件夹。");
        return p;
    }

    static void export(Path target, List<Row> rows, BooleanSupplier cancel) throws IOException {
        Path parent = destination(target.toAbsolutePath().getParent());
        if (!target.toString().toLowerCase(Locale.ROOT).endsWith(".xlsx")) throw new IOException("请使用 .xlsx 扩展名。");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        Path tmp = Files.createTempFile(parent, ".foliodesk-", ".part");
        try {
            writeWorkbook(tmp, rows, cancel);
            if (cancel.getAsBoolean()) throw new InterruptedIOException();
            Files.move(tmp, target);
        } finally { Files.deleteIfExists(tmp); }
    }

    static void copy(Row row, Path parent, BooleanSupplier cancel) throws IOException {
        Path origin = row.file.toPath();
        if (!DeskLibrary.canRead(row.file)) throw new IOException("源文件不可用或已移出资料范围");
        BasicFileAttributes a = Files.readAttributes(origin, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile() || row.modified > 0 && a.lastModifiedTime().toMillis() != row.modified)
            throw new IOException("源文件已变更，请更新索引");
        Path dir = destination(parent);
        Path output = dir.resolve(origin.getFileName());
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(output.toString());
        if (Files.getFileStore(dir).getUsableSpace() <= a.size() + 16 * DeskStart.MB) throw new IOException("目标磁盘空间不足");
        Path tmp = Files.createTempFile(dir, ".foliodesk-", ".part");
        try {
            try (InputStream in = Files.newInputStream(origin, LinkOption.NOFOLLOW_LINKS);
                 OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (cancel.getAsBoolean()) throw new InterruptedIOException();
                    out.write(buf, 0, n);
                }
            }
            BasicFileAttributes now = Files.readAttributes(origin, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (cancel.getAsBoolean()) throw new InterruptedIOException();
            if (!now.isRegularFile() || !Objects.equals(a.fileKey(), now.fileKey()) || !a.lastModifiedTime().equals(now.lastModifiedTime())
                    || a.size() != now.size() || Files.size(tmp) != now.size()) throw new IOException("复制期间源文件发生变化");
            Files.setLastModifiedTime(tmp, a.lastModifiedTime());
            Files.move(tmp, output);
        } finally { Files.deleteIfExists(tmp); }
    }
}
