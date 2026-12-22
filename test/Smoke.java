// SPDX-License-Identifier: EPL-1.0
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import javax.imageio.ImageIO;

// Uses an isolated profile and generated files only. Run via build.ps1 -Test.
public final class Smoke {
    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void put(File f, String text) throws Exception {
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static void verify(boolean ocr) throws Exception {
        Path tmp = Files.createTempDirectory("FolioDesk-test-");
        Path home = Files.createDirectory(tmp.resolve("profile"));
        System.setProperty("desk.home", home.toString());
        File a = Files.createDirectory(tmp.resolve("one")).toFile().getCanonicalFile();
        File b = Files.createDirectory(tmp.resolve("two")).toFile().getCanonicalFile();
        DeskStart.Config conf = DeskStart.Config.load();
        check(conf.dirs.isEmpty(), "First launch must not select any folder");
        conf.dirs = Arrays.asList(a, b);
        conf.include = "txt,png";
        conf.exclude = "*.tmp.txt,ignore";
        conf.reserve = 2;
        conf.ocr = ocr;
        conf.language = "en-US";
        conf.validate();
        conf.save();

        File sample = new File(a, "first.txt");
        put(sample, "采购合同 alpha");
        put(new File(b, "second.txt"), "发票 beta");
        put(new File(a, "skip.tmp.txt"), "excludedname");
        put(new File(b, "skip.md"), "excludedtype");
        Files.createDirectory(b.toPath().resolve("ignore"));
        put(new File(b, "ignore/item.txt"), "excludedfolder");
        DeskLibrary.init();
        DeskLibrary.update();
        check(DeskLibrary.count() == 2, "Directory or exclusion rules failed");
        check(DeskLibrary.query("\"采购合同\"").size() == 1, "Chinese phrase");
        check(DeskLibrary.query("beta").size() == 1, "Second directory");
        put(sample, "更新后的内容 newcontent");
        sample.setLastModified(System.currentTimeMillis() + 3000);
        DeskLibrary.update();
        check(DeskLibrary.query("newcontent").size() == 1, "Incremental update");
        check(DeskLibrary.query("alpha").isEmpty(), "Obsolete search result");
        if (ocr) {
            BufferedImage image = new BufferedImage(800, 180, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 800, 180);
            g.setColor(Color.BLACK);
            g.setFont(new Font("Arial", Font.BOLD, 76));
            g.drawString("DOCUMENT", 35, 115);
            g.dispose();
            File png = new File(a, "text.png");
            ImageIO.write(image, "png", png);
            check(DeskLibrary.recognize(png).contains("DOCUMENT"), "English OCR");
        }
        DeskLibrary.cfg.limit = 0;
        DeskLibrary.guard();
        check(DeskLibrary.stop && DeskLibrary.space, "Storage guard");
        EngineBridge.call(DeskLibrary.searcher, "shutdown");
        System.out.println("PASS: synthetic index, query, refresh, guard" + (ocr ? ", OCR" : ""));
        System.out.println("Test data: " + tmp);
    }

    public static void main(String[] args) {
        try {
            verify(args.length > 0 && "ocr".equals(args[0]));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }
}
