// SPDX-License-Identifier: EPL-1.0
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.*;
import javax.imageio.ImageIO;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.Directory;

/** Synthetic fixtures only. Does not read the user's library or change settings. */
public final class ParserSmoke281 {
    private static Path root;
    private static final String NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String ROW = "<row><c t='s'><v>0</v></c><c t='s'><v/></c>"
            + "<c t='inlineStr'><is><t>相邻数据测试</t></is></c><c><f>ignoredformula</f><v>54321234</v></c>"
            + "<c s='1'><v>42</v></c><c s='2'><v>45658</v></c><c t='b'><v>1</v></c></row>";

    private static void expect(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    private static Object call(Object o, String method, Object... args) throws Exception {
        return EngineBridge.call(o, method, args);
    }
    private static File write(String name, String body) throws IOException {
        return Files.write(root.resolve(name), body.getBytes(StandardCharsets.UTF_8)).toFile();
    }
    private static void entry(ZipOutputStream zip, String path, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
    private static File book(String name, String last, int count) throws IOException {
        File f = root.resolve(name).toFile();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(f))) {
            entry(zip, "[Content_Types].xml", "<Types xmlns='http://schemas.openxmlformats.org/package/2006/content-types'/>");
            entry(zip, "xl/_rels/workbook.xml.rels", "<Relationships xmlns='http://schemas.openxmlformats.org/package/2006/relationships'>"
                    + "<Relationship Id='rId1' Type='" + R + "/worksheet' Target='/xl/worksheets/sheet1.xml'/>"
                    + "<Relationship Id='rId2' Type='" + R + "/worksheet' Target='worksheets/sheet2.xml'/></Relationships>");
            entry(zip, "xl/workbook.xml", "<workbook xmlns='" + NS + "' xmlns:r='" + R + "'><sheets>"
                    + "<sheet name='数据' r:id='rId1'/><sheet name='末页' r:id='rId2'/></sheets></workbook>");
            entry(zip, "xl/styles.xml", "<styleSheet xmlns='" + NS + "'><numFmts>"
                    + "<numFmt numFmtId='164' formatCode='00000000'/><numFmt numFmtId='165' formatCode='yyyy-mm-dd'/>"
                    + "</numFmts><cellXfs><xf numFmtId='0'/><xf numFmtId='164'/><xf numFmtId='165'/></cellXfs></styleSheet>");
            entry(zip, "xl/sharedStrings.xml", "<sst xmlns='" + NS + "'><si><r><t>share</t></r><r><t>dvalue</t></r>"
                    + "<rPh><t>ignoredphonetic</t></rPh></si><si><t>deletedentry</t></si></sst>");
            entry(zip, "xl/worksheets/sheet9.xml", "<worksheet xmlns='" + NS
                    + "'><sheetData><row><c><v>orphanvalue</v></c></row></sheetData></worksheet>");
            zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zip.write(("<worksheet xmlns='" + NS + "'><sheetData>" + ROW).getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < count; i++) {
                String row = "<row r='" + (i + 2) + "'><c><v>" + (i + 12345) + "</v></c><c><v>"
                        + (i == count / 2 ? "middlemarker" : "中间数据") + "</v></c></row>";
                zip.write(row.getBytes(StandardCharsets.UTF_8));
            }
            zip.write("</sheetData></worksheet>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            entry(zip, "xl/worksheets/sheet2.xml", last.startsWith("<!") ? last :
                    "<worksheet xmlns='" + NS + "'><sheetData><row><c t='str'><v>" + last +
                    "</v></c></row></sheetData></worksheet>");
        }
        return f;
    }
    private static File word() throws IOException {
        File f = root.resolve("属性异常.docx").toFile();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(f))) {
            entry(zip, "[Content_Types].xml", "<Types xmlns='http://schemas.openxmlformats.org/package/2006/content-types'/>");
            entry(zip, "docProps/core.xml", "<bad-property>ignoredmetadata</bad-property>");
            entry(zip, "ppt/slides/slide1.xml", "<p:sld xmlns:p='urn:s'><p:t>wrongpackagepart</p:t></p:sld>");
            entry(zip, "word/document.xml", "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'>"
                    + "<w:body><w:p><w:r><w:t>wordrecovery 合同内容</w:t></w:r></w:p></w:body></w:document>");
        }
        return f;
    }
    private static byte[] png() throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(12, 9, BufferedImage.TYPE_INT_RGB), "png", data);
        return data.toByteArray();
    }
    private static void expectHits(String text, int n) throws Exception {
        int hits = DeskLibrary.query(text).size();
        expect(hits == n, "expected " + n + " hits for " + text + ", found " + hits);
    }
    private static void preview(String term, String contains) throws Exception {
        DeskUI.Hit hit = new DeskUI.Hit(DeskLibrary.query(term).get(0));
        PreviewText p = PreviewText.read(hit, term, DeskStart.Config.PHRASE);
        expect(p.text.contains(contains) && !p.ranges.isEmpty(), "preview " + term + " " + p.source);
        DeskSearch task = new DeskSearch(() -> false);
        task.run(term, DeskStart.Config.FRAGMENT, Collections.emptySet(), DeskUI.names, null, root.toFile(), new DeskSearch.Options());
        expect(task.hits.size() == 1, "verified fragment " + term);
    }

    private static long version() throws Exception {
        try (Directory index = (Directory)call(DeskLibrary.index, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(index)) { return reader.getVersion(); }
    }

    // Generate legacy failures with 1.1.27's unmodified parser, then upgrade
    // without changing timestamps. Only this test process sees the old routing.
    @SuppressWarnings("unchecked")
    private static void legacy() throws Exception {
        String model = DeskLibrary.M;
        for (Object parser : (List<?>)call(EngineBridge.cls(model + "parse.ParseService"), "getParsers")) {
            if (!parser.getClass().getSimpleName().equals("MSExcel2007Parser")) continue;
            java.lang.reflect.Method method = parser.getClass().getSuperclass().getDeclaredMethod("getExtensions");
            method.setAccessible(true);
            ((List<String>)method.invoke(parser)).set(0, "xlsx");
        }
        Object index = DeskLibrary.index;
        Object conf = call(index, "getConfig");
        call(conf, "setPatternActions", call(EngineBridge.cls(model + "index.IndexingConfig")
                .getDeclaredConstructor().newInstance(), "getPatternActions"));
        call(index, "update", EngineBridge.constant(model + "index.IndexingReporter", "nullReporter"), DeskLibrary.cancel);
        DeskLibrary.saveTree(index, DeskLibrary.metadata(index));
        OfficeRecovery.configure();
        int old = IndexFailures.read(() -> false).size();
        expect(old == 3, "legacy visible failures before upgrade " + old);
    }

    private static void run() throws Exception {
        Path scratch = Files.createTempDirectory("FolioDesk-281-").toRealPath();
        root = Files.createDirectory(scratch.resolve("documents"));
        Path profile = Files.createDirectory(scratch.resolve("profile"));
        System.setProperty("desk.home", profile.toString());
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(root.toFile());
        conf.include = "txt,pdf,jpg,jpeg,xlsx,docx";
        conf.exclude = "excluded.xlsx";
        conf.reserve = 1;
        conf.validate();
        conf.save();
        DeskLibrary.init();
        DeskUI.extra = profile.resolve("names.tsv").toFile();
        DeskUI.absent = profile.resolve("stale.txt").toFile();
        write("seed.txt", "nativebaseline");
        DeskLibrary.update();

        byte[] image = png();
        Path disguised = Files.write(root.resolve("disguised.jpg"), image);
        File fallback = word();
        File web = write("export.xlsx", "<html><head><title>unwantedtitle</title><style>body{color:red}</style>"
                + "</head><body>htmlbodytext <script>unsafescript();</script><img src='http://invalid.local/x'></body></html>");
        File owner = write("~$Owner.XLSX", "ownername");
        write("~$Doc.DOCX", "ownername");
        long modified = web.lastModified();
        legacy();
        DeskLibrary.update();
        DeskUI.coverage();
        List<IndexFailures.Entry> remaining = IndexFailures.read(() -> false);
        expect(remaining.isEmpty(), "remaining after legacy repair " + remaining.size() +
                (remaining.isEmpty() ? "" : " " + remaining.get(0).file + " " + remaining.get(0).reason));
        expect(DeskUI.names.isEmpty() && DeskLibrary.count() == 4, "legacy cleanup without duplicate UIDs");
        expectHits("nativebaseline", 1);
        expectHits("disguised", 1);
        expectHits("wordrecovery", 1);
        expectHits("htmlbodytext", 1);
        expectHits("unsafescript", 0);
        expectHits("unwantedtitle", 0);
        expectHits("ignoredmetadata", 0);
        expectHits("wrongpackagepart", 0);
        expectHits("ownername", 0);
        preview("wordrecovery", "合同内容");
        preview("htmlbodytext", "htmlbodytext");
        expect(Arrays.equals(image, Files.readAllBytes(disguised)) && fallback.isFile() && web.lastModified() == modified &&
                owner.isFile(), "source modified");
        expect(DeskLibrary.cfg.accepts(root.resolve("~$ordinary.txt").toString())
                && DeskLibrary.cfg.accepts(root.resolve("~$folder.docx/normal.txt").toString())
                && !DeskLibrary.cfg.accepts(owner.getPath()), "owner suffix and base name");
        System.out.println("PASS: timestamp-preserving old warning repair, owner files, HTML, PNG, Word and native content");

        File sheet = book("资料.XLSX", "lastmarker", 12000);
        File badDir = scratch.resolve("bad-directory.xlsx").toFile();
        byte[] zip = Files.readAllBytes(sheet.toPath());
        zip[zip.length - 12] = (byte)0xff;
        Files.write(badDir.toPath(), zip);
        try {
            WorkbookReader.window(badDir, null, null, false);
            throw new AssertionError("invalid central directory accepted");
        } catch (WorkbookReader.Invalid expected) {}
        book("excluded.xlsx", "forbiddenvalue", 0);
        try {
            WorkbookReader.window(sheet, () -> true, null, false);
            throw new AssertionError("ignored cancellation");
        } catch (InterruptedIOException expected) {}
        DeskLibrary.update();
        DeskUI.coverage();
        expectHits("lastmarker", 1);
        expectHits("middlemarker", 1);
        expectHits("sharedvalue", 1);
        expectHits("相邻数据测试", 1);
        expectHits("54321234", 1);
        expectHits("00000042", 1);
        String formatted = WorkbookReader.window(sheet, () -> false, null, false);
        expect(formatted.contains("00000042\t2025-01-01\tTRUE"), "date, padded identifier and Boolean");
        preview("00000042", "2025-01-01");
        expectHits("ignoredformula", 0);
        expectHits("ignoredphonetic", 0);
        expectHits("deletedentry", 0);
        expectHits("orphanvalue", 0);
        expectHits("forbiddenvalue", 0);
        preview("lastmarker", "lastmarker");
        preview("middlemarker", "middlemarker");
        long old = version();
        FormatSupport.refresh(DeskLibrary.index, null);
        expect(version() == old && DeskLibrary.count() == 5, "unchanged workbook was re-indexed");
        expect(IndexMaintenance.verify(DeskLibrary.index, () -> false) == 5, "healthy after upgrade");
        System.out.println("PASS: first, middle and last worksheet, empty reference, no stale strings or duplicate record");

        // A bad part after successful rows must not publish a partial document.
        File invalid = book("broken.xlsx", "<!DOCTYPE a [<!ENTITY x SYSTEM 'urn:blocked'>]><a>&x;</a>", 3000);
        byte[] damaged = png();
        damaged[damaged.length - 1] ^= 1;
        Files.write(root.resolve("badcrc.jpeg"), damaged);
        write("tiny.jpg", "\0");
        write("short.pdf", "%PDF-1.6\n1 0 obj\n");
        DeskLibrary.update();
        DeskUI.coverage();
        remaining = IndexFailures.read(() -> false);
        expect(remaining.size() == 4 && DeskLibrary.indexWarnings == 4, "genuine failures " + remaining.size());
        expect(remaining.stream().anyMatch(x -> x.reason.contains("图片内容不完整")), "short JPEG reason");
        expect(remaining.stream().anyMatch(x -> x.reason.contains("PDF 内容不完整")), "short PDF reason");
        expectHits("sharedvalue", 1);
        IndexFailures.Entry bad = remaining.stream().filter(x -> x.file.equals(invalid)).findFirst().get();
        expect(!IndexFailures.retry(bad), "bad XML retry claimed success");
        book("broken.xlsx", "fixedmarker", 0);
        expect(IndexFailures.retry(bad), "fixed workbook retry");
        expectHits("fixedmarker", 1);
        expect(IndexFailures.read(() -> false).size() == 3, "manual retry affected neighbors");
        System.out.println("PASS: malformed XML and PNG, small incomplete files, isolated workbook retry");

        long time = sheet.lastModified();
        book("资料.XLSX", "replacedmarker", 12);
        Files.setLastModifiedTime(sheet.toPath(), FileTime.fromMillis(time + 5000));
        IndexDelta delta = new IndexDelta(Collections.singleton(sheet));
        DeskLibrary.update(delta);
        expect(DeskLibrary.appliedDelta == delta, "workbook delta fell back");
        expectHits("lastmarker", 0);
        expectHits("replacedmarker", 1);
        Files.delete(sheet.toPath());
        DeskLibrary.update(new IndexDelta(Collections.singleton(sheet)));
        expectHits("replacedmarker", 0);
        expect(IndexMaintenance.verify(DeskLibrary.index, () -> false) == DeskLibrary.count(), "final UID check");
        System.out.println("PASS: incremental replacement and removal, tree and Lucene agree");
        call(DeskLibrary.searcher, "shutdown");
    }

    public static void main(String[] args) {
        try {
            run();
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
}
