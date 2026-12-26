// SPDX-License-Identifier: EPL-1.0
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import javax.swing.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;

/** Exercises the actual Swing models without typing into a desktop or opening an external viewer. */
public final class WorkflowSmoke {
    static Path scratch;
    static Path images;
    static DeskSettings settings;
    static void expect(boolean ok, String step) { if (!ok) throw new AssertionError(step); }
    static void waitFor(BooleanSupplier condition, String detail) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        boolean[] ready = new boolean[1];
        while (System.nanoTime() < end) {
            SwingUtilities.invokeAndWait(() -> ready[0] = condition.getAsBoolean());
            if (ready[0]) return;
            Thread.sleep(60);
        }
        throw new AssertionError(detail + " / " + DeskUI.meta.getText() + " / " + DeskUI.detail.getText());
    }

    static void pdf(File file) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            for (String line : new String[]{"Cover sheet", "Report  A-4820.305-XY", "Notes"}) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                    stream.beginText();
                    stream.setFont(PDType1Font.HELVETICA, 18);
                    stream.newLineAtOffset(58, 655);
                    stream.showText(line);
                    stream.endText();
                }
            }
            doc.save(file);
        }
    }

    static void render(Container p, String name) {
        if (images == null) return;
        p.validate();
        BufferedImage image = new BufferedImage(p.getWidth(), p.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        p.printAll(g);
        g.dispose();
        try { ImageIO.write(image, "png", images.resolve(name + ".png").toFile()); }
        catch (IOException e) { throw new RuntimeException(e); }
    }

    static void testMonitor(File dir) throws Exception {
        try (FolderMonitor monitor = new FolderMonitor(DeskLibrary.cfg)) {
            for (int i = 0; i < 80 && !monitor.ready && !monitor.offline; i++) Thread.sleep(100);
            expect(monitor.ready, "subtree registration");
            long now = System.nanoTime();
            expect(!monitor.due(now), "coalesce rapid changes");
            expect(monitor.due(now + TimeUnit.SECONDS.toNanos(65)), "reconcile on start");
            monitor.beginUpdate();
            monitor.endUpdate(true, now);
            expect(!monitor.due(now + TimeUnit.HOURS.toNanos(1)), "idle without changes");
            Path sub = Files.createDirectories(dir.toPath().resolve("nested"));
            Thread.sleep(300);
            monitor.beginUpdate();
            Files.write(sub.resolve("new.txt"), "watchword".getBytes(StandardCharsets.UTF_8));
            // An edit during indexing must survive acknowledgement of the previous batch.
            monitor.endUpdate(true, System.nanoTime());
            for (int i = 0; i < 80 && !monitor.due(System.nanoTime() + TimeUnit.HOURS.toNanos(1)); i++) Thread.sleep(100);
            expect(monitor.due(System.nanoTime() + TimeUnit.HOURS.toNanos(1)), "detected nested edit");
            expect(!monitor.due(System.nanoTime() + TimeUnit.MINUTES.toNanos(2)), "bounded refresh rate");
        }
    }

    static void verify() throws Exception {
        scratch = Files.createTempDirectory("FolioDesk-workflow-");
        Path profile = Files.createDirectory(scratch.resolve("profile"));
        System.setProperty("desk.home", profile.toString());
        String screenshots = System.getProperty("desk.testImages");
        if (screenshots != null) images = Files.createDirectories(Paths.get(screenshots));
        File a = Files.createDirectory(scratch.resolve("采购资料")).toFile().getCanonicalFile();
        File b = Files.createDirectory(scratch.resolve("工程图纸")).toFile().getCanonicalFile();
        Files.write(a.toPath().resolve("检验记录.txt"), "采购合同  A-4820.305-XY\n采购合同第二条  4820".getBytes(StandardCharsets.UTF_8));
        Files.write(a.toPath().resolve("采购计划.txt"), "另一份采购合同\n保留编号 77186".getBytes(StandardCharsets.UTF_8));
        Files.write(b.toPath().resolve("第三批.txt"), "采购合同  supplier".getBytes(StandardCharsets.UTF_8));
        File report = new File(b, "交付记录 03.pdf");
        pdf(report);
        Files.write(profile.resolve("desk.properties"), Arrays.asList("phrase=false", "programUpdates=false",
                "testPreserved=true"), StandardCharsets.US_ASCII);
        DeskStart.Config config = DeskStart.Config.load();
        expect(config.searchMode == DeskStart.Config.ADVANCED && !config.watch && config.pdfEditor.isEmpty(),
            "old preferences");
        config.dirs = Arrays.asList(a, b);
        config.reserve = 2;
        config.searchMode = DeskStart.Config.PHRASE;
        config.validate();
        config.save();
        DeskLibrary.init();
        expect("true".equals(DeskLibrary.cfg.p.getProperty("testPreserved")), "preserved preference");
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        DeskUI.readNames();
        testMonitor(a);
        Files.write(a.toPath().resolve("sample.dat"), new byte[]{1, 2, 3});
        expect(PdfOpen.locate(report, "4820.305") == 2, "second-page direct match");
        expect(PdfOpen.findPage(report, "4820.305", () -> false) == 2, "second-page child process");
        expect(PdfOpen.findPage(report, "absent", () -> true) == 0, "cancel PDF lookup");
        expect(PdfOpen.fromOcr("\f编号 4820", "4820", 3) == 2, "OCR blank page");
        expect(PdfOpen.fromOcr("编号 4820", "4820", 3) == 0, "old OCR ambiguous page");
        File viewer = new File(scratch.toFile(), "Program Files/PDFXEdit.exe");
        List<String> call = PdfOpen.command(viewer, report, 2);
        expect(call.equals(Arrays.asList(viewer.getAbsolutePath(), "/A", "page=2", report.getAbsolutePath())),
            "PDF command arguments");
        System.out.println("PASS: prior preferences, native subtree events, quiet period, PDF page, argument boundaries");

        LibraryStatus.begin();
        expect(LibraryStatus.interrupted(), "crash marker");
        for (int i = 0; i < 26; i++)
            expect(LibraryStatus.record("已更新", 2, i, 0, 0, 0, 0, 1000000000L), "activity file");
        expect(!LibraryStatus.interrupted() && LibraryStatus.history().size() == 24, "summary retention");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.window(false);
            DeskUI.refresh();
            DeskUI.input.setText("采购合同");
            DeskUI.submit();
        });
        waitFor(() -> !DeskUI.busy && !DeskUI.querying && DeskUI.hits.size() == 3 && !DeskUI.highlights.isEmpty(), "queued phrase");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.folderScope = 2;
            DeskUI.showHits();
            expect(DeskUI.results.getModel().getSize() == 1, "root filter");
            DeskUI.folderScope = 0;
            DeskUI.input.setText("4820");
            DeskUI.modePicker.setSelectedIndex(DeskStart.Config.FRAGMENT);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 2, "partial number");
        java.util.List<IndexBreakdown.Row> counts = DeskUI.worker.submit(() ->
                IndexBreakdown.scan(DeskUI.stale, () -> false)).get(10, TimeUnit.SECONDS);
        // Three original text documents and the monitor fixture nested/new.txt.
        expect(counts.size() == 3 && counts.get(0).count == 4 && counts.get(0).rule().equals("*.txt")
                && counts.get(1).count == 1 && counts.get(1).names == 1 && counts.get(1).rule().equals("*.dat")
                && counts.get(2).bytes == report.length() && counts.get(2).names == 0
                && counts.get(2).rule().equals("*.pdf"), "file type breakdown " +
                counts.stream().map(r -> r.ext + "/" + r.count + "/" + r.names + "/" + r.bytes)
                      .collect(java.util.stream.Collectors.joining(", ")));
        SwingUtilities.invokeAndWait(() -> DeskUI.scopePicker.setSelectedIndex(2));
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 1 && DeskUI.selected.kind == 1, "fragment scoped");
        DeskUI.Hit pdfHit = DeskUI.selected;
        DeskUI.worker.submit(() -> {
            boolean useOcr = DeskLibrary.cfg.ocr;
            java.util.Map<String, String> original = DeskLibrary.cache;
            try {
                DeskLibrary.cfg.ocr = true;
                DeskLibrary.cache = Collections.singletonMap(DeskLibrary.id(report), "Some other page");
                PreviewText body = PreviewText.read(pdfHit, "4820", DeskStart.Config.FRAGMENT);
                expect(body.text.contains("4820") && !body.ranges.isEmpty(), "unrelated OCR cannot hide a fragment");
            } finally { DeskLibrary.cfg.ocr = useOcr; DeskLibrary.cache = original; }
        }).get(10, TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(DeskUI::changeScope);
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 2, "clear root re-queries fragments");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.filter = 3;
            DeskUI.showHits();
            expect(DeskUI.results.getModel().getSize() == 1, "type filter");
        });
        waitFor(() -> DeskUI.highlights.size() == 2, "multiple highlights");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.moveMatch(1);
            expect(DeskUI.highlightIndex == 1, "F3 increment");
            DeskUI.moveMatch(1);
            expect(DeskUI.highlightIndex == 0, "F3 wrap");
            DeskUI.filter = 0;
            DeskUI.showHits();
            for (int i = 0; i < DeskUI.hits.size(); i++)
                if (DeskUI.hits.get(i).kind == 3) DeskUI.results.setSelectedIndex(i);
        });
        waitFor(() -> DeskUI.highlights.size() == 2, "text preview");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.frame.validate();
            render(DeskUI.frame.getContentPane(), "search");
            DeskUI.frame.setSize(835, 540);
            DeskUI.frame.validate();
            render(DeskUI.frame.getContentPane(), "narrow");
            expect(DeskUI.typePicker.getParent().isVisible() && DeskUI.typePicker.getItemCount() == 6, "compact file types");
            DeskUI.typePicker.setSelectedIndex(1);
            expect(DeskUI.results.getModel().getSize() == 1, "compact type filter");
            DeskUI.typePicker.setSelectedIndex(0);
            DeskUI.input.setText("采购 AND supplier");
            DeskUI.modePicker.setSelectedIndex(DeskStart.Config.ADVANCED);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 1 && !DeskUI.highlights.isEmpty(), "advanced preview");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.input.setText("4820");
            DeskUI.modePicker.setSelectedIndex(DeskStart.Config.FRAGMENT);
            DeskUI.searchOrCancel();
            expect(!DeskUI.querying, "cancel");
            try {
                settings = new DeskSettings();
                settings.box.addNotify();
                settings.box.validate();
                settings.tab(2);
                settings.box.validate();
                String originalExcludes = settings.exclude.getText();
                settings.appendRules("*.dat");
                settings.appendRules("*.DAT");
                expect(settings.exclude.getText().endsWith("*.dat"), "duplicate draft extension");
                settings.exclude.setText(originalExcludes);
                settings.collect();
                expect(settings.draft.searchMode == 0 && !settings.draft.watch, "settings round-trip");
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        waitFor(() -> !"…".equals(settings.usage[0].getText()), "storage metrics");
        SwingUtilities.invokeAndWait(() -> {
            for (int i = 0; i < DeskSettings.tabs.length; i++) {
                settings.tab(i);
                settings.box.validate();
                render(settings.box.getContentPane(), "tab-" + i);
            }
            DeskUI.input.setText("");
            settings.searchChoice.setSelectedIndex(DeskStart.Config.FRAGMENT);
            settings.size.setSelectedIndex(4);
            settings.theme.setSelected(false);
            settings.save();
            expect(!settings.box.isDisplayable() && DeskUI.searchMode == DeskStart.Config.FRAGMENT,
                "saved search mode");
            DeskUI.frame.validate();
            render(DeskUI.frame.getContentPane(), "light-large");
            DeskUI.frame.dispose();
        });
        expect(DeskStart.Config.load().searchMode == DeskStart.Config.FRAGMENT, "persisted mode");
        if (images != null) Files.write(images.resolve("complete.txt"), Collections.singletonList(Long.toString(System.currentTimeMillis())), StandardCharsets.UTF_8);
        System.out.println("PASS: refresh, deferred query, phrase, fragments, previews, filters, cancel, storage, settings");
    }

    public static void main(String[] args) {
        try { verify(); System.exit(0); }
        catch (Throwable t) { t.printStackTrace(); System.exit(1); }
    }
}
