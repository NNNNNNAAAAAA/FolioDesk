// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.*;

/** End-to-end tests for the 1.3 search controls. Uses only synthetic files in an isolated profile. */
public final class WorkspaceSmoke {
    private static void require(boolean ok, String step) {
        if (!ok) throw new AssertionError(step);
    }

    private static void waitFor(BooleanSupplier ok, String step) throws Exception {
        WorkflowSmoke.waitFor(ok, step);
    }

    private static void verifyShelf(Path home) throws Exception {
        QueryShelf saved = new QueryShelf(true);
        QueryShelf recent = new QueryShelf(false);
        require(saved.read().isEmpty() && recent.read().isEmpty(), "first launch lists");
        require(!Files.exists(home.resolve("recent-queries.dat")), "no history on read");
        QueryShelf.Entry pin = new QueryShelf.Entry("核对 [0-9]+", DeskStart.Config.REGEX);
        saved.put(pin);
        saved.put(pin);
        require(saved.read().equals(Collections.singletonList(pin)), "saved entry deduplication");
        for (int i = 0; i < 36; i++) recent.put(new QueryShelf.Entry("合成查询 " + i, i % 6));
        List<QueryShelf.Entry> entries = recent.read();
        require(entries.size() == 30 && entries.get(0).text.endsWith("35") && entries.get(29).text.endsWith("6"),
                "history bound");
        recent.remove(entries.get(1));
        require(recent.read().size() == 29, "history removal");
        recent.clear();
        require(saved.read().size() == 1 && recent.read().isEmpty(), "separate files");
        saved.remove(pin);
        require(!Files.exists(home.resolve("saved-queries.dat")), "empty favorites");
        Path broken = home.resolve("recent-queries.dat");
        Files.write(broken, new byte[]{7, 1, 2});
        try {
            recent.put(pin);
            throw new AssertionError("corrupt history overwritten");
        } catch (IOException expected) {
            require(Files.size(broken) == 3, "preserve corrupt history");
        }
        recent.clear();
    }

    private static void verifyFilters() {
        QueryFilters f = new QueryFilters("采购/表", ".xlsx，*.pdf  XLSX", "0.5", "2", "旧稿", false, false);
        File pdf = new File("采购/表/测试.PDF");
        require(f.accept(pdf, 13, 524288, 13, 1), "inclusive minimum");
        require(f.accept(pdf, 13, 2097152, 0, 0), "inclusive maximum");
        require(!f.accept(pdf, 12, 524288, 13, 0) && !f.accept(pdf, 13, 524287, 0, 0), "time and size");
        require(!f.accept(pdf, 13, 524288, 0, 2), "type group");
        require(!f.accept(new File("采购/表/测试.txt"), 13, 524288, 0, 0), "extension set");
        require(!f.accept(new File("采购/图/测试.pdf"), 13, 524288, 0, 0), "folder part");
        require(!f.fileRulesOnly().hasTextRules() && f.active(), "advanced syntax isolation");
        try {
            new QueryFilters("", "", "4", "3", "", false, false);
            throw new AssertionError("bounds");
        } catch (IllegalArgumentException expected) {}
    }

    private static void collectFields(java.awt.Container pane, List<JTextField> fields) {
        for (java.awt.Component child : pane.getComponents()) {
            if (child instanceof JTextField) fields.add((JTextField) child);
            else if (child instanceof java.awt.Container) collectFields((java.awt.Container) child, fields);
        }
    }

    private static List<JTextField> renderDialog(JDialog dialog, String label) {
        dialog.addNotify();
        dialog.validate();
        WorkflowSmoke.render(dialog.getContentPane(), label);
        List<JTextField> fields = new ArrayList<>();
        collectFields(dialog.getContentPane(), fields);
        return fields;
    }

    private static void editors() {
        String[] pages = {null};
        JDialog d = LibraryTools.pageEditor(pages);
        List<JTextField> fields = renderDialog(d, "ocr-pages");
        require(fields.size() == 1, "page field");
        fields.get(0).setText("4-2");
        d.getRootPane().getDefaultButton().doClick();
        require(pages[0] == null && d.isDisplayable(), "invalid page range");
        fields.get(0).setText("2,4-6");
        d.getRootPane().getDefaultButton().doClick();
        require("2,4-6".equals(pages[0]) && !d.isDisplayable(), "sparse pages");
        JDialog f = QueryPanel.filterEditor();
        fields = renderDialog(f, "filter-editor");
        require(fields.size() == 5, "filter fields");
        fields.get(0).setText("历史资料");
        fields.get(1).setText("txt");
        fields.get(2).setText("2");
        fields.get(3).setText("1");
        fields.get(4).setText("草稿");
        f.getRootPane().getDefaultButton().doClick();
        require(f.isDisplayable() && !DeskUI.advancedFilters.active(), "invalid size range rejected");
        fields.get(2).setText("0");
        f.getRootPane().getDefaultButton().doClick();
        require(!f.isDisplayable() && DeskUI.advancedFilters.active(), "apply filters");
    }

    private static void choose(String term, int mode) {
        DeskUI.input.setText(term);
        if (DeskUI.searchMode == mode) DeskUI.submit();
        else DeskUI.modePicker.setSelectedIndex(mode);
    }

    private static void verifyReuse(Path dir) throws Exception {
        File a = dir.resolve("第一份.pdf").toFile();
        File b = dir.resolve("另一份.pdf").toFile();
        WorkflowSmoke.pdf(a);
        Files.copy(a.toPath(), b.toPath());
        DeskLibrary.update();
        DeskUI.coverage();
        FragmentSearch.Result cold = FragmentSearch.search("Cover sheet", DeskUI.stale, 20, () -> false, null);
        require(cold.matches.size() == 2 && cold.reused == 0, "reuse only after explicit inspection");
        IndexMaintenance.Report report = IndexMaintenance.inspect(true, () -> false);
        require(report.duplicateGroups > 0 && report.issues == 0, "duplicate detection");
        FragmentSearch.Result warm = FragmentSearch.search("Cover sheet", DeskUI.stale, 20, () -> false, null);
        require(warm.matches.size() == 2 && warm.reused == 1, "same content, both paths");
        java.nio.file.attribute.FileTime stamp = Files.getLastModifiedTime(b.toPath());
        byte[] bytes = Files.readAllBytes(b.toPath());
        bytes[bytes.length / 2] ^= 1;
        Files.write(b.toPath(), bytes);
        Files.setLastModifiedTime(b.toPath(), stamp);
        require(!IndexDuplicates.sameContent(a, b), "same-size rewrite with preserved timestamp");
        require(!Arrays.equals(bytes, Files.readAllBytes(a.toPath())), "original untouched");
        System.out.println("PASS: verified PDF reuse, separate paths, same-size rewrite invalidates reuse");
    }

    private static void run() throws Exception {
        Path tmp = Files.createTempDirectory("FolioDesk-Workspace-");
        Path home = Files.createDirectory(tmp.resolve("profile"));
        System.setProperty("desk.home", home.toString());
        String captures = System.getProperty("desk.testImages");
        if (captures != null) WorkflowSmoke.images = Files.createDirectories(Paths.get(captures));
        verifyShelf(home);
        verifyFilters();
        Path first = Files.createDirectory(tmp.resolve("采购资料"));
        Path second = Files.createDirectory(tmp.resolve("历史资料"));
        final int count = 254;
        for (int i = 0; i < count; i++) {
            Path folder = i < 250 ? first : second;
            String content = "采购合同 A-4820.305-XY\n采购合同第二条　4820.305\n" + (i % 2 == 0 ? "正式" : "草稿");
            Files.write(folder.resolve("合同附件" + i + ".txt"), content.getBytes(StandardCharsets.UTF_8));
        }
        require(DeskStart.Config.load().searchMode == DeskStart.Config.AUTO, "fresh profile default");
        DeskStart.Config cfg = new DeskStart.Config();
        cfg.dirs.add(first.toFile());
        cfg.dirs.add(second.toFile());
        cfg.reserve = 2;
        cfg.indexSpeed = 2;
        cfg.programUpdates = false;
        cfg.validate();
        for (int mode = 0; mode < 6; mode++) {
            cfg.searchMode = mode;
            cfg.save();
            DeskStart.Config read = DeskStart.Config.load();
            require(read.searchMode == mode && read.indexSpeed == 2 && !read.rememberQueries && read.trimIdle,
                    "mode and privacy defaults");
        }
        DeskLibrary.init();
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        DeskUI.readNames();
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.window(false);
            DeskUI.refresh();
            choose("4820.305", DeskStart.Config.AUTO);
        });
        waitFor(() -> !DeskUI.busy && !DeskUI.querying && DeskUI.continuation == null
                && DeskUI.hits.size() == count && !DeskUI.highlights.isEmpty(), "automatic continuation across roots");
        require(DeskLibrary.cfg.autoContinue && !DeskUI.nextBatch.isVisible(), "automatic default");
        require(DeskUI.hits.stream().map(hit -> hit.path).distinct().count() == count, "automatic continuation paths");
        System.out.println("PASS: automatic continuation returned all " + count + " files across two folders");
        SwingUtilities.invokeAndWait(() -> {
            DeskLibrary.cfg.autoContinue = false;
            choose("4820.305", DeskStart.Config.AUTO);
        });
        waitFor(() -> !DeskUI.busy && !DeskUI.querying && DeskUI.continuation != null
                && DeskUI.nextBatch.isVisible() && !DeskUI.highlights.isEmpty(), "first batch");
        require(DeskUI.hits.size() <= 192 && DeskUI.hits.size() > 0, "bounded first batch");
        require(DeskUI.displayedMode == DeskStart.Config.FRAGMENT, "automatic numeric lookup");
        SwingUtilities.invokeAndWait(() -> {
            WorkflowSmoke.render(DeskUI.frame.getContentPane(), "batch");
            for (String key : new String[]{"control H", "control D", "control L", "control G", "control J"})
                for (JComponent child : new JComponent[]{DeskUI.input, DeskUI.results, DeskUI.content}) {
                    Object action = child.getInputMap().get(KeyStroke.getKeyStroke(key));
                    require(key.equals(action) && child.getActionMap().get(action) != null, "focus key " + key);
                }
            DeskUI.input.setText("4820.30");
            require(!DeskUI.nextBatch.isVisible(), "do not continue a changed query");
            DeskUI.input.setText("4820.305");
            DeskUI.input.getActionMap().get("control J").actionPerformed(null);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == count && DeskUI.continuation == null,
                "append and finish");
        Set<String> seen = new HashSet<>();
        for (DeskUI.Hit hit : DeskUI.hits) require(seen.add(hit.path), "duplicate path after resume");
        require(!Files.exists(home.resolve("recent-queries.dat")), "default privacy");
        SwingUtilities.invokeAndWait(() -> {
            editors();
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 2 && DeskUI.continuation == null, "combined filters");
        SwingUtilities.invokeAndWait(() -> {
            for (DeskUI.Hit hit : DeskUI.hits) require(hit.path.contains("历史资料"), "prefilter path");
            DeskLibrary.cfg.rememberQueries = true;
            choose("4820[.]305", DeskStart.Config.REGEX);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 2 && !DeskUI.highlights.isEmpty(), "regex and preview");
        SwingUtilities.invokeAndWait(() -> {
            require(DeskUI.highlights.size() == 2, "regex offsets");
            require(DeskUI.selected.matchCount >= 2, "hit count");
            List<String> positions = MatchLocations.rows(DeskUI.selected, DeskUI.content.getText(), DeskUI.highlights);
            require(positions.size() == 2 && positions.get(0).contains("4820.305"), "location context");
            require(!DeskUI.plainPdfLookup(DeskUI.selected), "no plain PDF lookup for regex");
            WorkflowSmoke.render(DeskUI.frame.getContentPane(), "regex");
            QueryPanel.bookmark();
        });
        DeskUI.worker.submit(() -> {}).get(10, TimeUnit.SECONDS);
        require(new QueryShelf(false).read().size() == 1 && new QueryShelf(true).read().size() == 1, "opt-in history");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.resetFilters();
            DeskUI.scopePicker.setSelectedIndex(2);
            choose("采购 合同 -草稿", DeskStart.Config.TERMS);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == 2 && !DeskUI.highlights.isEmpty(), "required and excluded");
        SwingUtilities.invokeAndWait(() -> choose("([", DeskStart.Config.REGEX));
        waitFor(() -> !DeskUI.querying && !DeskUI.notice.isEmpty() && DeskUI.hits.isEmpty(), "invalid regex");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.resetFilters();
            choose("采购合同", DeskStart.Config.AUTO);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == count, "phrase after invalid regex");
        SwingUtilities.invokeAndWait(() -> {
            long t = System.nanoTime();
            IdleMemory.checkIdle(t);
            IdleMemory.checkIdle(t + TimeUnit.MINUTES.toNanos(6));
            require(DeskUI.hits.isEmpty() && DeskUI.input.getText().equals("采购合同"), "idle release");
            choose("采购合同", DeskStart.Config.PHRASE);
        });
        waitFor(() -> !DeskUI.querying && DeskUI.hits.size() == count, "phrase reset");
        DeskUI.worker.submit(() -> { new QueryShelf(false).clear(); return null; }).get(20, TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(() -> DeskUI.refresh());
        waitFor(() -> !DeskUI.busy && !DeskUI.querying && DeskUI.hits.size() == count, "automatic replay");
        DeskUI.worker.submit(() -> {}).get(20, TimeUnit.SECONDS);
        require(new QueryShelf(false).read().isEmpty(), "cleared history stays cleared on refresh");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.advancedFilters = new QueryFilters("历史资料", "txt", "", "", "", false, true);
            DeskUI.applyScope();
            DeskUI.searchOrCancel();
            require(!DeskUI.querying && DeskUI.hits.isEmpty() && DeskUI.selected == null, "cancel after filter");
            DeskUI.input.setText("unsubmitted");
            DeskUI.refresh();
        });
        waitFor(() -> !DeskUI.busy && !DeskUI.querying, "refresh with unsubmitted edit");
        DeskUI.worker.submit(() -> {}).get(20, TimeUnit.SECONDS);
        require(DeskUI.last.isEmpty() && new QueryShelf(false).read().isEmpty(), "unsubmitted edit is private");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.frame.dispose();
        });
        System.out.println("PASS: 6 modes, 254 results across batches, filter reset, hit counts, history, idle release");
        DeskUI.worker.submit(() -> {
            verifyReuse(second);
            return null;
        }).get(90, TimeUnit.SECONDS);
    }

    public static void main(String[] args) {
        try { run(); System.exit(0); }
        catch (Throwable t) { t.printStackTrace(); System.exit(1); }
    }
}
