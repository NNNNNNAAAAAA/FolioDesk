// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.*;

/** Uses only a temporary profile. The optional "probe" argument exercises the Windows inventory. */
public final class OcrSettings17 {
    private static final String[] KEYS = { "auto-zh-en-de", "mix-zh-en-de", "zh-Hans-CN", "en-US",
            "de-DE", "mix-zh-en", "mix-zh-de", "mix-en-de" };

    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static void config() throws Exception {
        Path profile = Files.createTempDirectory("FolioDesk-ocr-settings-");
        System.setProperty("desk.home", profile.toString());
        Path file = profile.resolve("desk.properties");
        DeskStart.Config fresh = DeskStart.Config.load();
        require(!fresh.ocr && OcrLanguages.AUTO.equals(fresh.language) && !Files.exists(file), "new profile");
        Files.write(file, Arrays.asList("ocr=true", "testKeep=1"), StandardCharsets.US_ASCII);
        DeskStart.Config legacy = DeskStart.Config.load();
        require(legacy.ocr && "zh-Hans-CN".equals(legacy.language), "legacy implicit language");
        for (String key : KEYS) {
            DeskStart.Config config = DeskStart.Config.load();
            config.language = key;
            require(!legacy.structural(config), "language change must not force a restart");
            config.save();
            DeskStart.Config saved = DeskStart.Config.load();
            require(saved.language.equals(key) && saved.ocr && "1".equals(saved.get("testKeep", "")), key);
        }
        for (String bad : Arrays.asList(null, "", "mix-zh", "mix-en-en", "en-US\tbad", "-Command")) {
            require(OcrLanguages.AUTO.equals(OcrLanguages.normalize(bad)), "bad language key");
        }
        Files.write(file, Arrays.asList("ocr=false", "language=mix-zh-en-xx"), StandardCharsets.US_ASCII);
        DeskLibrary.cfg = DeskStart.Config.load();
        require(!DeskLibrary.cfg.ocr && OcrLanguages.AUTO.equals(DeskLibrary.cfg.language), "damaged profile");
        failures(profile);
        Files.delete(file);
        Files.delete(profile);
    }

    private static void failures(Path profile) throws Exception {
        Path docs = Files.createTempDirectory("FolioDesk-ocr-retries-");
        Path pdf = Files.createFile(docs.resolve("scan.pdf"));
        Path hidden = Files.createFile(docs.resolve("hidden.pdf"));
        DeskLibrary.base = profile.toFile();
        DeskLibrary.dir = Files.createDirectory(profile.resolve("indexes")).toFile();
        DeskLibrary.temp = Files.createDirectory(profile.resolve("temp")).toFile();
        DeskStart.Config cfg = DeskLibrary.cfg;
        cfg.dirs.add(docs.toFile());
        cfg.reserve = 2;
        cfg.ocr = true;
        OcrPages pages = OcrPages.parse(pdf.toFile(), "3,5", 1);
        OcrPages prefix = OcrPages.parse(pdf.toFile(), "", 1);
        IOException timeout = new IOException("OCR 超时");
        Path history = profile.resolve("ocr-failures.dat");
        cfg.language = OcrLanguages.ZH;
        OcrFailure.update(pdf.toFile(), prefix, timeout);
        cfg.language = "mix-zh-de";
        OcrFailure.update(hidden.toFile(), pages, timeout);
        cfg.language = OcrLanguages.AUTO;
        OcrFailure.update(pdf.toFile(), pages, timeout);
        cfg.exclude = "hidden.pdf";
        cfg.patterns();
        DeskLibrary.readCache();
        require(DeskLibrary.ocrFailures().size() == 1, "current mode only");
        OcrFailure current = DeskLibrary.ocrFailures().get(0);
        require(current.retryable() && current.pages.equals("3,5"), "sparse retry");
        byte[] before = Files.readAllBytes(history);
        try {
            OcrFailure.clearCurrent(OcrLanguages.ZH);
            throw new AssertionError("cleared another mode");
        } catch (IOException expected) {}
        int budget = cfg.limit;
        cfg.limit = 0;
        try {
            OcrFailure.clearCurrent(cfg.language);
            throw new AssertionError("ignored storage guard");
        } catch (IOException expected) {
            require(current.retryable() && Arrays.equals(before, Files.readAllBytes(history)), "rollback");
        } finally {
            cfg.limit = budget;
            DeskLibrary.stop = DeskLibrary.space = false;
        }
        OcrFailure.clearCurrent(cfg.language);
        require(!current.retryable() && DeskLibrary.ocrFailures().isEmpty(), "current mode cleared");
        DeskLibrary.readCache();
        require(DeskLibrary.ocrFailures().isEmpty() && !OcrFailure.deferred(pdf.toFile(), pages), "persist removal");
        cfg.language = OcrLanguages.ZH;
        DeskLibrary.readCache();
        require(DeskLibrary.ocrFailures().size() == 1 && OcrFailure.deferred(pdf.toFile(), prefix), "other mode retained");
        cfg.language = "mix-zh-de";
        DeskLibrary.readCache();
        require(DeskLibrary.ocrFailures().isEmpty(), "excluded document visible");
        cfg.exclude = "";
        cfg.patterns();
        DeskLibrary.readCache();
        require(DeskLibrary.ocrFailures().size() == 1 && DeskLibrary.ocrFailures().get(0).pages.equals("3,5"),
                "other mode's excluded record lost");
        DeskLibrary.clearOcrFailures();
        require(!Files.exists(history), "global cleanup");
        Files.delete(pdf);
        Files.delete(hidden);
        Files.delete(docs);
        Files.delete(DeskLibrary.dir.toPath());
        Files.delete(DeskLibrary.temp.toPath());
    }

    private static void layout(Container parent) {
        parent.doLayout();
        for (Component child : parent.getComponents()) if (child.isVisible()) {
            if (child instanceof JLabel || child instanceof AbstractButton) {
                require(child.getWidth() >= child.getPreferredSize().width &&
                        child.getHeight() >= child.getPreferredSize().height, "clipped text: " + child);
            }
            if (child instanceof Container && !(child instanceof JComboBox)) layout((Container) child);
        }
    }

    private static void choices() {
        DeskLibrary.cfg.scale = 3;
        for (String key : KEYS) {
            DeskSettings.OcrChoice choice = new DeskSettings.OcrChoice(key);
            require(choice.probe == null && choice.installed == null && choice.check.isEnabled(), "passive initialization");
            require(choice.value().equals(key), "round-trip " + key);
            choice.installed = OcrLanguages.TAGS;
            choice.refresh();
            choice.setSize(500, 176);
            layout(choice);
        }
        DeskSettings.OcrChoice choice = new DeskSettings.OcrChoice("de-DE");
        choice.installed = Collections.singletonList("zh-Hans-CN");
        choice.refresh();
        require(choice.detail.getText().contains("不可用"), "missing fixed pack");
        choice.mode.setSelectedIndex(DeskSettings.OcrChoice.MIX);
        require(choice.detail.getText().contains("跳过"), "missing one or more packs");
        choice.mode.setSelectedIndex(DeskSettings.OcrChoice.CUSTOM);
        choice.languages[1].doClick(0);
        try {
            choice.value();
            throw new AssertionError("incomplete combination accepted");
        } catch (IllegalArgumentException expected) {}
        choice.languages[2].doClick(0);
        require(choice.value().equals("mix-zh-de"), "selected pair");
        choice.languages[1].doClick(0);
        require(choice.value().equals(OcrLanguages.MIXED), "all selected");
        choice.installed = Collections.emptyList();
        choice.mode.setSelectedIndex(DeskSettings.OcrChoice.SMART);
        require(choice.detail.getText().contains("不可用"), "no packs");
        choice.mode.setSelectedIndex(DeskSettings.OcrChoice.FIXED);
        require(choice.value().equals("de-DE"), "retained fixed choice");
    }

    private static void probe() throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        DeskSettings.OcrChoice[] card = new DeskSettings.OcrChoice[1];
        SwingUtilities.invokeAndWait(() -> {
            DeskSettings.OcrChoice choice = card[0] = new DeskSettings.OcrChoice(OcrLanguages.AUTO);
            choice.check.doClick(0);
            require(choice.probe != null && !choice.check.isEnabled(), "async inventory");
            choice.probe.addPropertyChangeListener(event -> {
                if (event.getNewValue() == SwingWorker.StateValue.DONE) finished.countDown();
            });
        });
        require(finished.await(30, TimeUnit.SECONDS), "inventory timeout");
        SwingUtilities.invokeAndWait(() -> {
            DeskSettings.OcrChoice choice = card[0];
            require(choice.check.isEnabled() && choice.probe == null && choice.installed != null, "inventory completed");
            System.out.println("Installed Windows OCR packs " + choice.installed);
        });
    }

    public static void main(String[] args) {
        try {
            config();
            SwingUtilities.invokeAndWait(OcrSettings17::choices);
            if (Arrays.asList(args).contains("probe")) probe();
            System.out.println("PASS: OCR defaults, legacy profile, mode-scoped retries, all modes, small layout, language packs");
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
