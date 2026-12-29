// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.*;

/** A synthetic library only. Does not invoke any installed archiver or read a user profile. */
public final class ArchiveSmoke25 {
    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    // Generated from synthetic UTF-8 files with the Windows 7zip format writer.
    // These are compressed archives with compressed headers. Test execution never
    // needs a command-line utility, an archive download or an extracted member.
    private static final String SEVEN = "N3q8ryccAAMnMkl00gAAAAAAAAAiAAAAAAAAAEUJjDYAOZlLMulBZ/jm6a0m/gFRIfv5npqr+NbQM6iMCwtECsJg"
            + "wzSU6HQUtvaQR0jbXJrIz/t3+lHv8G1i+hy///P9tgAAAIEzB64P0gzKfUDAkNNDxOH56LIAWSk2gNUzML2RCsfG"
            + "/vBp6DEjteTj/dt5KoEsaYZIqr06am5IJWoFMKjZx8xXczqTm/CVChR2L0+CxdRdG5d02uwosE8DHn9/BAHVNUqb"
            + "0Bq2+p14+z2tiZm/AHYa1GJ3ZuiMQdS8CUBVi1lZtd66F9nPiqb//zCyAAAXBkIBCYCQAAcLAQABIwMBAQVdAACA"
            + "AAyAtQoBihi7KgAA";
    private static final String UNSAFE_SEVEN = "N3q8ryccAAN0lnNihQAAAAAAAAAgAAAAAAAAAIVVCfYANJus3mRqWRKUiwaQNZWTdh8K///UywAAAACBMweuD8+S"
            + "bmAP6+qeAQ1iA43TTEI/DnZTeUe8htftgtBrbAwRZ28isABXAMdy/47vko8z6LBRgNEVt79vaFY9uwRVDOaTfirs"
            + "lZco4ckJB0e7JPwdmiwGjOnk3zC9eoVAzBvR//+hawAAFwYZAQlsAAcLAQABIwMBAQVdAACAAAx8CgGHWRrkAAA=";
    private static final String RATIO_SEVEN = "N3q8ryccAAP7SSnckwAAAAAAAABTAAAAAAAAAIvsmEYAMO/7v/6jsV7l+D+yqiZV+GhwQXAVD439HkwbikK3GfRp"
            + "GHGuZiOKik0vow3Zf6bjjCMRU+BZGMV1iuJ3+LaUfwxqwN50SWTi6VxTsgTY90QMq18NbUbp5cN2iLeWV6y2TeFp"
            + "HW/7S4gQbELLiD9cAI/QTq8mKJRxHz2PJOFwnqcjX+woy4XNsazMDiP//4KyAAABBAYAAQmAkwAHCwEAASMDAQEF"
            + "XQAAgAAMxyChAAgKAZuJrGEAAAUBERMAYgBvAG0AYgAuAHQAeAB0AAAAFAoBAABA/ISi/tcBFQYBACCApIEAAA==";

    private static byte[] utf(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static byte[] seven(String value) { return Base64.getDecoder().decode(value); }

    private static byte[] join(Object... values) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (Object value : values) {
            if (value instanceof Integer) data.write((int)value);
            else data.write((byte[])value);
        }
        return data.toByteArray();
    }

    private static int crc(byte[] data) {
        CRC32 check = new CRC32();
        check.update(data);
        return (int)check.getValue();
    }

    private static byte[] word(int value) { return new byte[]{(byte)value, (byte)(value >>> 8)}; }
    private static byte[] number(int value) throws IOException { return join(word(value), word(value >>> 16)); }
    private static byte[] variable(int value) throws IOException {
        return value < 128 ? new byte[]{(byte)value} : join((value & 127) | 128, variable(value >>> 7));
    }

    // Stored RAR4 and RAR5 records, including independent checksums on headers and contents.
    private static byte[] header4(int type, int flags, byte[] payload) throws IOException {
        byte[] record = join(type, word(flags), word(payload.length + 7), payload);
        return join(word(crc(record)), record);
    }

    private static byte[] rar4(String file, String text, int flags, int mode) throws IOException {
        byte[] name = utf(file), body = utf(text);
        byte[] header = header4(0x74, 0x8200 | flags, join(number(body.length), number(body.length),
            3, number(crc(body)), number(0x4a210000), 20, 48, word(name.length), number(mode), name));
        return join(utf("Rar!\032\007\000"), header4(0x73, 0, new byte[6]), header, body,
            header4(0x7b, 0, new byte[0]));
    }

    private static byte[] header5(byte[] payload) throws IOException {
        byte[] record = join(variable(payload.length), payload);
        return join(number(crc(record)), record);
    }

    private static byte[] rar5(Object... members) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.write(join(utf("Rar!\032\007\001\000"), header5(join(1, 0, 0))));
        for (int i = 0; i < members.length; i += 2) {
            byte[] name = utf((String)members[i]);
            Object item = members[i + 1];
            byte[] body = item instanceof String ? utf((String)item) : (byte[])item;
            byte[] size = variable(body.length);
            data.write(header5(join(2, 2, size, 4, size, 32, number(crc(body)), 0, 0, variable(name.length), name)));
            data.write(body);
        }
        data.write(header5(join(5, 0, 0)));
        return data.toByteArray();
    }

    private static byte[] wordDocument() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(utf("<document><p><r><t>officepayload 合同</t></r></p></document>"));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static void search(String text, int mode, String... expected) throws Exception {
        DeskSearch search = new DeskSearch(() -> false);
        search.run(text, mode, DeskUI.stale, DeskUI.names, null);
        List<String> names = new ArrayList<>();
        for (DeskUI.Hit hit : search.hits) names.add(hit.name);
        Collections.sort(names);
        Arrays.sort(expected);
        require(names.equals(Arrays.asList(expected)), text + " expected " + Arrays.toString(expected) + " got " + names);
    }

    private static void library(Path root, int expected) throws Exception {
        Object index = DeskLibrary.active.get(root.toFile());
        require(index != null && IndexMaintenance.verify(index, () -> false) == expected, "index integrity");
        Object folder = EngineBridge.call(index, "getRootFolder");
        require(((List<?>)EngineBridge.call(folder, "getDocumentsDeep")).size() == 1, "native archive traversal");
        for (String archive : Arrays.asList("modern.rar", "old.RAR", "solid.7Z")) {
            require(EngineBridge.call(folder, "getSubFolder", archive) == null, "native archive folder " + archive);
        }
        require(DeskLibrary.allPaths().size() == expected, "physical path coverage " + DeskLibrary.allPaths());
    }

    private static void reject(FormatBinary worker, File source, byte[] data) throws Exception {
        try {
            String result = new FormatDocuments(worker, () -> false).text(source, data, DeskLibrary.cfg);
            require(result.isEmpty(), "unsafe archive yielded " + result);
        } catch (FormatDocuments.Retry | InterruptedIOException transientError) {
            throw transientError;
        } catch (IOException expected) {}
    }

    private static void coverage(Path root) throws Exception {
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        Path bad = Files.write(root.resolve("brokenbundle.rar"), utf("forbiddenbinarypayload"));
        DeskLibrary.update();
        DeskUI.coverage();
        library(root, 5);
        require(DeskUI.names.isEmpty() && DeskUI.stale.isEmpty() && DeskUI.extra.length() == 0,
                "duplicate file-name fallback " + DeskUI.names);
        search("brokenbundle", DeskStart.Config.PHRASE, "brokenbundle.rar");
        search("brokenbundle", DeskStart.Config.FRAGMENT, "brokenbundle.rar");
        search("forbiddenbinarypayload", DeskStart.Config.PHRASE);
        search("forbiddenbinarypayload", DeskStart.Config.FRAGMENT);
        Files.delete(bad);
        DeskLibrary.update(new IndexDelta(Collections.singleton(bad.toFile())));
        DeskUI.coverage(DeskLibrary.appliedDelta);
        library(root, 4);
        require(DeskUI.names.isEmpty() && DeskUI.stale.isEmpty(), "stale name after delta removal");
        System.out.println("PASS: bad package filename only, coverage, no names.tsv duplicate, no binary fallback");
    }

    private static void hostile(Path root) throws Exception {
        File rar = root.resolve("suspect.rar").toFile(), sevenZip = root.resolve("suspect.7z").toFile();
        try (FormatBinary worker = new FormatBinary()) {
            for (String name : Arrays.asList("../fake.txt", "a\\..\\b.txt", "/entry.txt",
                    "C:/fake.txt", "dist//x.txt", "file:stream.txt", "d./name.txt", ". /name.txt")) {
                reject(worker, rar, rar5("ok.txt", "prefixmustnotleak", name, "forbidden"));
            }
            reject(worker, rar, rar5("same.txt", "one", "SAME.txt", "two"));
            reject(worker, rar, rar4("link.txt", "private.txt", 0, 0120777));
            reject(worker, rar, rar4("encrypted.txt", "private", 4, 0100644));
            byte[] split = rar4("split.txt", "private", 0, 0100644);
            split[10] |= 1;
            reject(worker, rar, split);
            reject(worker, rar, seven(SEVEN));
            reject(worker, sevenZip, rar5("x.txt", "private"));
            reject(worker, sevenZip, seven(UNSAFE_SEVEN));
            reject(worker, sevenZip, seven(RATIO_SEVEN));
            byte[] broken = seven(SEVEN);
            broken[34] ^= 16;
            reject(worker, sevenZip, broken);
            Object[] many = new Object[130];
            for (int i = 0; i < many.length; i += 2) {
                many[i] = i + ".txt";
                many[i + 1] = "content";
            }
            reject(worker, rar, rar5(many));
            try {
                new FormatDocuments(worker, () -> true).text(sevenZip, seven(SEVEN), DeskLibrary.cfg);
                throw new AssertionError("ignored cancellation");
            } catch (InterruptedIOException expected) {}
            String ok = new FormatDocuments(worker, () -> false).text(rar, rar5("good.txt", "recovered"), DeskLibrary.cfg);
            require(ok.contains("recovered"), "invalid requests corrupted the worker protocol");
        }
        require(!rar.exists() && !sevenZip.exists(), "member extraction wrote to the library");
        System.out.println("PASS: malformed archives, paths, duplicates, links, encryption, split volumes, limits, cancellation");
    }

    private static void verify() throws Exception {
        Path tmp = Files.createTempDirectory("folio-archives-");
        System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
        Path root = Files.createDirectory(tmp.resolve("samples"));
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(root.toFile());
        conf.exclude = "private,*.ignore";
        conf.reserve = 2;
        conf.validate();
        conf.save();
        Path old = Files.write(root.resolve("old.RAR"), rar4("清单/报价.txt", "fourpayload 4387.FK", 0, 0100644));
        Path modern = Files.write(root.resolve("modern.rar"), rar5("orders/manifestname.csv", "fivepayload 8091.TN",
                "private/secret.txt", "hiddenfive", "nested.rar", rar5("buried.txt", "buriedrar"),
                "report.docx", wordDocument(), "memo.rtf", "{\\rtf1\\ansi\\deff0 rtfpayload\\par}",
                "script.cmd", "commandpayload", "wrong.mm", "<broken"));
        Path compressed = Files.write(root.resolve("solid.7Z"), seven(SEVEN));
        Files.write(root.resolve("baseline.txt"), utf("ordinarydocument"));
        DeskLibrary.init();
        require(!DeskLibrary.cfg.archives, "archive search must remain opt-in");
        DeskLibrary.update();
        require(DeskLibrary.count() == 1, "archive indexed while disabled");
        require(FormatSupport.extract(old.toFile()) == null && FormatSupport.extract(compressed.toFile()) == null,
                "disabled extraction");
        DeskLibrary.cfg.archives = true;
        DeskLibrary.update();
        require(DeskLibrary.count() == 4, "expected one record per physical archive, got " + DeskLibrary.count());
        library(root, 4);
        String oldText = FormatSupport.extract(old.toFile());
        String newText = FormatSupport.extract(modern.toFile());
        String sevenText = FormatSupport.extract(compressed.toFile());
        require(oldText.contains("【清单/报价.txt】") && oldText.contains("fourpayload"), "RAR4 preview " + oldText);
        require(newText.contains("【orders/manifestname.csv】") && newText.contains("fivepayload")
                && newText.contains("officepayload") && newText.contains("rtfpayload")
                && !newText.contains("hiddenfive") && !newText.contains("buriedrar")
                && !newText.contains("commandpayload"), "RAR5 preview " + newText);
        require(sevenText.contains("【季度/七月订单.txt】") && sevenText.contains("七月批号")
                && !sevenText.contains("hiddenseven"), "7z preview " + sevenText);
        require("【季度/七月订单.txt】".equals(FormatSupport.memberHeading(sevenText, sevenText.indexOf("七月批号")))
                && "【delta.txt】".equals(FormatSupport.memberHeading(sevenText, sevenText.indexOf("sevendelta")))
                && "【report.docx】".equals(FormatSupport.memberHeading(newText, newText.indexOf("officepayload")))
                && FormatSupport.memberHeading("【../wrong.txt】\nwrong", 16).isEmpty(), "member location");
        try (FormatBinary binary = new FormatBinary()) {
            byte[] lookalike = rar5("first.txt", "a", "real.txt", "b\n\f\n【wrong.txt】\n"
                    + String.join("", Collections.nCopies(1000, "x")) + "deepmatch");
            String body = new FormatDocuments(binary, () -> false).text(modern.toFile(), lookalike, DeskLibrary.cfg);
            require("【real.txt】".equals(FormatSupport.memberHeading(body, body.indexOf("deepmatch"))),
                    "heading-like body text changed the member location");
        }
        int phrase = DeskStart.Config.PHRASE, fragment = DeskStart.Config.FRAGMENT;
        search("fourpayload", phrase, "old.RAR");
        search("manifestname", phrase, "modern.rar");
        search("fivepayload", phrase, "modern.rar");
        search("officepayload", phrase, "modern.rar");
        search("rtfpayload", phrase, "modern.rar");
        search("8091.TN", fragment, "modern.rar");
        search("sevenpayload", phrase, "solid.7Z");
        search("2571-AB", fragment, "solid.7Z");
        search("hiddenseven", phrase);
        search("hiddenfive", phrase);
        search("buriedrar", phrase);
        DeskLibrary.cfg.save();
        EngineBridge.call(DeskLibrary.searcher, "shutdown");
        DeskLibrary.init();
        library(root, 4);
        search("fourpayload", phrase, "old.RAR");
        search("officepayload", phrase, "modern.rar");
        search("sevenpayload", phrase, "solid.7Z");
        System.out.println("PASS: real RAR4, RAR5, compressed 7z, Unicode, inner documents, paths, text and fragments");
        hostile(root);
        coverage(root);
        DeskLibrary.cfg.exclude = "private,orders,delta.txt";
        DeskLibrary.cfg.patterns();
        search("fivepayload", phrase);
        search("8091.TN", fragment);
        search("sevendelta", phrase);
        DeskLibrary.update();
        search("fivepayload", phrase);
        search("sevendelta", phrase);
        search("sevenpayload", phrase, "solid.7Z");
        search("officepayload", phrase, "modern.rar");
        long modified = Files.getLastModifiedTime(old).toMillis();
        Files.write(old, rar4("new.txt", "changedpayload", 0, 0100644));
        Files.setLastModifiedTime(old, FileTime.fromMillis(modified + 5000));
        DeskLibrary.update(new IndexDelta(Collections.singleton(old.toFile())));
        require(DeskLibrary.appliedDelta != null && DeskLibrary.appliedDelta.indexed.contains(old.toFile()),
                "archive replacement fell back to a full scan");
        search("fourpayload", phrase);
        search("changedpayload", phrase, "old.RAR");
        Files.delete(modern);
        require(DeskLibrary.allPaths().contains(modern.toString()), "missing UID unavailable for deletion replay");
        DeskLibrary.update(new IndexDelta(Collections.singleton(modern.toFile())));
        require(DeskLibrary.appliedDelta != null && !DeskLibrary.appliedDelta.indexed.contains(modern.toFile()),
                "archive deletion fell back to a full scan");
        library(root, 3);
        search("officepayload", phrase);
        Files.write(modern, rar5("inside.txt", "createdpayload"));
        DeskLibrary.update(new IndexDelta(Collections.singleton(modern.toFile())));
        search("createdpayload", phrase, "modern.rar");
        library(root, 4);
        DeskLibrary.cfg.archives = false;
        search("changedpayload", phrase);
        search("2571-AB", fragment);
        DeskLibrary.update();
        require(DeskLibrary.count() == 1, "archives retained after opt-out");
        library(root, 1);
        try (java.util.stream.Stream<Path> files = Files.list(root)) {
            require(files.count() == 4, "unexpected files in the library");
        }
        DeskLibrary.cfg.archives = true;
        DeskLibrary.cfg.include = "7z";
        DeskLibrary.cfg.patterns();
        Path folder = Files.createDirectory(root.resolve("onlyarchives"));
        Files.move(compressed, folder.resolve("moved.7z"));
        DeskLibrary.update();
        DeskUI.coverage();
        require(DeskLibrary.count() == 1 && DeskLibrary.allPaths().size() == 1 && DeskUI.names.isEmpty()
                && DeskUI.stale.isEmpty(), "physical archive-only library");
        search("changedpayload", phrase);
        search("createdpayload", phrase);
        search("sevenpayload", phrase, "moved.7z");
        require(IndexMaintenance.verify(DeskLibrary.active.get(root.toFile()), () -> false) == 1,
                "archive-only index integrity");
        System.out.println("PASS: changed rules, changed archive, opt-out and no extracted files");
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
