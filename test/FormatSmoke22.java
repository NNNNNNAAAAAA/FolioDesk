// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.Directory;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;

/** Real Lucene/DocFetcher integration, synthetic inputs, no desktop profile. */
public final class FormatSmoke22 {
    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static byte[] utf(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static byte[] zip(Object... entries) throws IOException {
        return zipWith(StandardCharsets.UTF_8, entries);
    }

    private static byte[] zipWith(Charset encoding, Object... entries) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(data, encoding)) {
            for (int i = 0; i < entries.length; i += 2) {
                zip.putNextEntry(new ZipEntry((String)entries[i]));
                Object bytes = entries[i+1];
                zip.write(bytes instanceof String ? utf((String)bytes) : (byte[])bytes);
                zip.closeEntry();
            }
        }
        return data.toByteArray();
    }

    private static byte[] pdf() throws IOException {
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(pdf, page)) {
                stream.beginText();
                stream.setFont(PDType1Font.HELVETICA, 10);
                stream.newLineAtOffset(25, 700);
                stream.showText("archivedinvoice");
                stream.endText();
            }
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            pdf.save(data);
            return data.toByteArray();
        }
    }

    private static byte[] spreadsheet() throws IOException {
        try (HSSFWorkbook excel = new HSSFWorkbook()) {
            excel.createSheet("条目").createRow(0).createCell(0).setCellValue("binaryworkbook 报价");
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            excel.write(data);
            return data.toByteArray();
        }
    }

    private static byte[] ofd(String value) throws IOException {
        return zip("OFD.xml", "<OFD><DocBody><DocRoot>Doc_0/Document.xml</DocRoot></DocBody></OFD>",
                "Doc_0/Document.xml", "<Document><Pages><Page BaseLoc='Pages/Page_0/Content.xml'/></Pages></Document>",
                "Doc_0/Pages/Page_0/Content.xml", "<ofd:Page xmlns:ofd='http://www.ofdspec.org/2016'>"
                        + "<ofd:TextObject><ofd:TextCode>电子</ofd:TextCode><ofd:TextCode>发票 " + value
                        + "</ofd:TextCode></ofd:TextObject><ofd:Other>nonvisible</ofd:Other></ofd:Page>",
                "Doc_0/Pages/Page_1/Content.xml", "<TextCode>notvisible</TextCode>");
    }

    private static byte[] word(String value) throws IOException {
        return zip("word/document.xml", "<w:document xmlns:w='urn:word'><w:p>"
                + "<w:r><w:t>采购</w:t></w:r><w:r><w:t>合约 " + value
                + "</w:t></w:r></w:p></w:document>");
    }

    private static void sample(Path folder, String name, byte[] bytes) throws IOException {
        Files.write(folder.resolve(name), bytes);
    }

    private static void query(String term, String... names) throws Exception {
        List<String> actual = new ArrayList<>();
        for (Object hit : DeskLibrary.query("\"" + term + "\""))
            actual.add((String)EngineBridge.call(hit, "getFilename"));
        Collections.sort(actual);
        Arrays.sort(names);
        require(actual.equals(Arrays.asList(names)), term + " expected " + Arrays.toString(names) + " got " + actual);
    }

    private static void search(String term, int mode, String... names) throws Exception {
        DeskSearch search = new DeskSearch(() -> false);
        search.run(term, mode, Collections.emptySet(), Collections.emptyList(), null);
        List<String> actual = new ArrayList<>();
        for (DeskUI.Hit hit : search.hits) actual.add(hit.name);
        Collections.sort(actual);
        Arrays.sort(names);
        require(actual.equals(Arrays.asList(names)), "mode " + mode + " " + term + " got " + actual);
    }

    private static long version() throws Exception {
        try (Directory dir = (Directory)EngineBridge.call(DeskLibrary.index, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(dir)) {
            return reader.getVersion();
        }
    }

    private static void reject(File source, byte[] bytes) throws Exception {
        Files.write(source.toPath(), bytes);
        try {
            String result = FormatSupport.extract(source);
            require(result == null || result.isEmpty(), "unsafe input produced text");
        } catch (IOException expected) {}
    }

    private static void hostile(Path folder) throws Exception {
        File unsafe = folder.resolve("suspect.zip").toFile();
        for (String bad : Arrays.asList("../fake.txt", "a\\..\\b.txt", "/etc/fake.txt", "C:/fake.txt",
                "dir//a.txt", "alias:stream.txt", "d./fake.txt", ". /secret.txt"))
            reject(unsafe, zip(bad, "forbidden"));
        reject(unsafe, zip("reserved.txt", "a", "RESERVED.txt", "b"));
        reject(unsafe, zip("large.txt", new byte[1 << 20]));
        reject(unsafe, zip("a.mm", "<!DOCTYPE a [<!ENTITY x SYSTEM 'urn:blocked'>]><map><node TEXT='&x;'/></map>"));
        byte[] corrupt = zip("entry.txt", "mustnotappear");
        corrupt[corrupt.length - 22 - "entry.txt".length()] = 'X';
        reject(unsafe, corrupt);
        byte[] encrypted = zip("name.txt", "private");
        encrypted[6] |= 1;
        reject(unsafe, encrypted);
        reject(unsafe, new byte[FormatDocuments.MAX_SOURCE + 1]);
        try (FormatBinary binary = new FormatBinary()) {
            FormatDocuments task = new FormatDocuments(binary, () -> true);
            try {
                task.text(unsafe, zip("a.txt", "blocked"), DeskLibrary.cfg);
                throw new AssertionError("ignored cancellation");
            } catch (InterruptedIOException expected) {}
        }
        Files.delete(unsafe.toPath());
        System.out.println("PASS: archive paths, duplicates, size, ratio, XML, encryption, mismatch and cancellation");
    }

    private static void verify() throws Exception {
        Path tmp = Files.createTempDirectory("folio-formats-");
        System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
        Path root = Files.createDirectory(tmp.resolve("samples"));
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(root.toFile());
        conf.exclude = "private,*.ignore";
        conf.reserve = 2;
        conf.validate();
        conf.save();
        sample(root, "账单.OFD", ofd("taxnumber FK-4270.39"));
        sample(root, "custom.ofd", zip("OFD.xml", "<OFD><DocRoot>Doc/bill.xml</DocRoot></OFD>",
                "Doc/bill.xml", "<Document><Pages><Page BaseLoc='../pages/b.xml'/>"
                        + "<Page BaseLoc='/pages/a.xml'/></Pages></Document>",
                "pages/a.xml", "<Page><TextObject><TextCode>secondpage</TextCode></TextObject></Page>",
                "pages/b.xml", "<Page><TextObject Boundary='0 2 5 3'><TextCode>AB</TextCode></TextObject>"
                        + "<TextObject Boundary='5 2 5 3'><TextCode>123</TextCode></TextObject>"
                        + "<TextObject Boundary='0 9 5 3'><TextCode>otherline</TextCode></TextObject></Page>"));
        sample(root, "letter.wps", word("salesorder"));
        sample(root, "old.et", spreadsheet());
        sample(root, "budget.et", zip("xl/worksheets/sheet1.xml",
                "<worksheet><row><c t='s'><v>1</v></c><c><v>739218</v></c></row></worksheet>",
                "xl/sharedStrings.xml", "<sst><si><t>deletedentry</t></si><si><r><t>worksheet</t></r>"
                        + "<r><t>value</t></r></si></sst>"));
        sample(root, "slides.dps", zip("ppt/slides/slide1.xml",
                "<sld><p><r><t>meetingplan</t></r></p></sld>"));
        sample(root, "legacy.wpt", utf("{\\rtf1\\ansi\\deff0 planningmemo\\par}"));
        sample(root, "topics.mm", utf("<map><node TEXT='historytopic'/></map>"));
        sample(root, "map.xmind", zip("content.json",
                "[{\"title\":\"研究\\u4e2d\\u5fc3\", \"children\":[{\"title\":\"nestedtopic\"}]}]"));
        sample(root, "classic.xmind", zip("content.xml",
                "<sheet><topic><title>workstream</title></topic></sheet>"));
        sample(root, "national.uot", zip("content.xml",
                "<文档><段落><文本串>standardformat</文本串></段落></文档>"));
        sample(root, "corrupt.ofd", utf("badpackagetext"));
        sample(root, "baseline.txt", utf("ordinarydocument"));
        sample(root, "bundle.zip", zip("documents/报价.txt", "archivepayload 订单 8014.XYZ",
                "Office/order.docx", word("nestedcontract"), "billing.pdf", pdf(),
                "private/secret.txt", "hiddensecret", "nested.zip", zip("deep.txt", "buriedtext"),
                "kept/file.csv", "allowedentry", "malformed.mm", "<bad"));
        sample(root, "encoded.zip", zipWith(Charset.forName("GB18030"), "中文.txt",
                "传统编码内容".getBytes(Charset.forName("GB18030"))));
        DeskLibrary.init();
        require(!DeskLibrary.cfg.archives, "ZIP must be off by default");
        DeskLibrary.update();
        int base = DeskLibrary.count();
        require(base == 13, "one record per physical document, no ZIP before enabling " + base);
        query("AB123", "custom.ofd");
        require("AB123\notherline\nsecondpage".equals(FormatSupport.extract(root.resolve("custom.ofd").toFile())),
                "OFD manifest order, adjacent invoice boxes, separate rows");
        query("电子发票", "账单.OFD");
        query("taxnumber", "账单.OFD");
        query("nonvisible");
        query("notvisible");
        query("badpackagetext");
        query("salesorder", "letter.wps");
        query("采购合约", "letter.wps");
        query("worksheetvalue", "budget.et");
        query("739218", "budget.et");
        query("deletedentry");
        require("worksheetvalue\t739218".equals(FormatSupport.extract(root.resolve("budget.et").toFile())),
                "worksheet order and referenced strings only");
        query("binaryworkbook", "old.et");
        query("meetingplan", "slides.dps");
        query("planningmemo", "legacy.wpt");
        query("historytopic", "topics.mm");
        query("研究中心", "map.xmind");
        query("nestedtopic", "map.xmind");
        query("workstream", "classic.xmind");
        query("standardformat", "national.uot");
        query("ordinarydocument", "baseline.txt");
        query("archivepayload");
        search("4270.39", DeskStart.Config.FRAGMENT, "账单.OFD");
        require(FormatSupport.extract(root.resolve("baseline.txt").toFile()) == null, "native parser preserved");
        require(FormatSupport.extract(root.resolve("bundle.zip").toFile()) == null, "disabled archive extraction");
        long old = version();
        FormatSupport.refresh(DeskLibrary.index, null);
        require(version() == old, "no commit for unchanged formats");
        System.out.println("PASS: native, OFD, WPS Office, binary OLE, RTF, UOF, XMind and FreeMind");
        DeskLibrary.cfg.archives = true;
        DeskLibrary.update();
        require(DeskLibrary.count() == base + 2, "ZIP count");
        query("archivepayload", "bundle.zip");
        query("nestedcontract", "bundle.zip");
        query("archivedinvoice", "bundle.zip");
        query("allowedentry", "bundle.zip");
        query("hiddensecret");
        query("buriedtext");
        query("传统编码内容", "encoded.zip");
        String text = FormatSupport.extract(root.resolve("bundle.zip").toFile());
        require(text.contains("【documents/报价.txt】") && !text.contains("hiddensecret"), "preview scope");
        require("【Office/order.docx】".equals(FormatSupport.memberHeading(text, text.indexOf("nestedcontract"))),
                "ZIP member location");
        search("8014.XYZ", DeskStart.Config.FRAGMENT, "bundle.zip");
        search("archivepayload", DeskStart.Config.PHRASE, "bundle.zip");
        DeskLibrary.cfg.exclude = "private,kept";
        DeskLibrary.cfg.patterns();
        search("allowedentry", DeskStart.Config.PHRASE);
        DeskLibrary.update();
        query("allowedentry");
        query("archivepayload", "bundle.zip");
        hostile(root);
        DeskLibrary.cfg.archives = false;
        search("archivepayload", DeskStart.Config.PHRASE);
        search("8014.XYZ", DeskStart.Config.FRAGMENT);
        DeskLibrary.update();
        query("archivepayload");
        require(DeskLibrary.count() == base, "archive removal");
        System.out.println("PASS: archive opt-in, inner office and PDF, GB18030, changed rules, opt-out");
        Path edited = root.resolve("账单.OFD");
        long timestamp = Files.getLastModifiedTime(edited).toMillis();
        Files.write(edited, ofd("updatedinvoice"));
        Files.setLastModifiedTime(edited, FileTime.fromMillis(timestamp + 5000));
        IndexDelta change = new IndexDelta(Collections.singleton(edited.toFile()));
        DeskLibrary.update(change);
        require(DeskLibrary.appliedDelta != null, "actual file-level delta");
        query("updatedinvoice", "账单.OFD");
        query("taxnumber");
        require(DeskLibrary.count() == base, "delta updates same UID");
        Path moved = root.resolve("renamed.ofd");
        Files.move(edited, moved);
        DeskLibrary.update();
        query("updatedinvoice", "renamed.ofd");
        Files.delete(moved);
        DeskLibrary.update();
        query("updatedinvoice");
        require(DeskLibrary.count() == base - 1, "deletion");
        System.out.println("PASS: changed source, delta, rename, delete, no duplicate records");
        EngineBridge.call(DeskLibrary.searcher, "shutdown");
    }

    public static void main(String[] args) {
        try {
            verify();
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
}
