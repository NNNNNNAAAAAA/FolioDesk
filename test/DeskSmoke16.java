// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.swing.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.ss.usermodel.*;

/** End-to-end tests with a private generated collection. Never registers shell verbs or global keys. */
public final class DeskSmoke16 {
    static Path source, folder, export, profile;
    static final String TOPIC = "交付计划";

    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static void edt(Runnable action) throws Exception { SwingUtilities.invokeAndWait(action); }

    private static void idle() throws Exception {
        WorkflowSmoke.waitFor(() -> !DeskUI.busy && !DeskTabs.anyQuery() && !DeskUI.querying, "idle");
        DeskUI.worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
        edt(() -> {});
    }

    private static void write(Path path, String content) throws IOException {
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void collection() throws Exception {
        Path dir = Files.createTempDirectory("FolioDesk16-").toRealPath();
        profile = Files.createDirectory(dir.resolve("profile"));
        System.setProperty("desk.home", profile.toString());
        String screenshots = System.getProperty("desk.testImages");
        if (screenshots != null) WorkflowSmoke.images = Files.createDirectories(Paths.get(screenshots));
        export = Files.createDirectory(dir.resolve("exports"));
        source = Files.createDirectory(dir.resolve("项目资料"));
        folder = Files.createDirectory(source.resolve("项目交付"));
        Path other = Files.createDirectory(dir.resolve("合同归档"));
        write(folder.resolve("交付计划与验收标准.txt"),
                "交付计划与验收标准\n\n项目   海岸展厅    /    编号   FD-2048\n\n"
                + "一、交付范围\n本次交付包括主展区导视系统、展品清单与操作手册。资料按展区编号归档。\n\n"
                + "二、交付计划\n第一批完成展具安装和灯光调试，第二批核对现场标识、屏幕内容和操作说明。\n\n"
                + "三、验收要求\n逐项核对型号、数量和位置。验收时保留现场签字记录，缺项列入复核清单。");
        write(folder.resolve("现场复核清单.txt"), "现场复核清单\n按照交付计划逐项检查物料。");
        write(source.resolve("采购协议 2048.txt"), "采购协议    交付计划详见附件二。");
        write(source.resolve("会议纪要.txt"), "会议纪要    交付计划更新，优先核对发货日期。");
        write(other.resolve("归档副本.txt"), "会议纪要    交付计划更新，优先核对发货日期。");
        write(other.resolve("=1+2 & TEXT.txt"), "唯一标记词  商品编号 4820-XY");
        WorkflowSmoke.pdf(source.resolve("装运单.pdf").toFile());
        for (int i = 0; i < 16; i++) write(other.resolve("采购记录 " + i + ".txt"), "采购记录 " + i);
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("交付计划");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("物料");
            header.createCell(1).setCellValue("数量");
            header.createCell(2).setCellValue("交付计划");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("导视牌");
            row.createCell(1).setCellValue(18);
            row.createCell(2).setCellValue("首批");
            try (OutputStream out = Files.newOutputStream(folder.resolve("物料明细.xlsx"))) { wb.write(out); }
        }
        Files.write(profile.resolve("desk.properties"), Arrays.asList("programUpdates=false", "phrase=true",
                "watch=false", "customFlag=preserved", "reserve=2", "cacheMiB=32"), StandardCharsets.US_ASCII);
        DeskStart.Config config = DeskStart.Config.load();
        require(!config.quickWindow && !config.instantSearch && !config.wakeEnabled && config.smartSearch,
                "previous control defaults");
        config.dirs = Arrays.asList(source.toFile(), other.toFile());
        config.validate();
        config.save();
        DeskLibrary.init();
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        DeskUI.readNames();
        edt(() -> {
            DeskUI.window(false);
            DeskUI.refresh();
            DeskUI.input.setText("采购协议");
            DeskUI.submit();
        });
        idle();
        require(DeskUI.hits.size() == 1, "queued search");
    }

    private static void tabs() throws Exception {
        edt(() -> {
            DeskUI.orderPicker.setSelectedIndex(2);
            require(DeskTabs.add(), "new tab");
            DeskUI.input.setText("采购记录");
            DeskUI.submit();
            DeskTabs.cycle(-1);
            require(DeskUI.last.equals("采购协议") && DeskUI.sort == 2, "independent sort and query");
        });
        idle();
        edt(() -> {
            require(DeskUI.last.equals("采购协议") && DeskUI.hits.size() == 1, "late completion isolated");
            DeskTabs.cycle(1);
            require(DeskUI.last.equals("采购记录") && DeskUI.hits.size() == 16 && DeskUI.sort == 0, "inactive results restored");
            DeskUI.input.setText("编辑中");
            DeskTabs.cycle(-1);
            DeskTabs.cycle(1);
            require(DeskUI.input.getText().equals("编辑中") && DeskUI.last.equals("采购记录"), "draft preservation");
            DeskUI.input.setText("不存在的查询");
            DeskUI.submit();
            DeskTabs.closeCurrent();
            require(DeskTabs.countTabs() == 1 && DeskUI.last.equals("采购协议"), "close cancels only closed query");
            require(DeskTabs.add(), "demo tab");
            DeskUI.input.setText(TOPIC);
            DeskUI.submit();
        });
        idle();
        edt(() -> {
            require(DeskUI.hits.size() >= 5, "mixed file results");
            DeskActions.reselect(folder.resolve("交付计划与验收标准.txt").toString());
            DeskUI.frame.setSize(1190, 798);
            DeskUI.frame.validate();
        });
        WorkflowSmoke.waitFor(() -> DeskUI.highlights.size() == 2, "multi hit preview");
        edt(() -> {
            WorkflowSmoke.render(DeskUI.frame.getContentPane(), "workspace16");
            DeskUI.results.setSelectionInterval(0, 2);
            require(DeskUI.results.getSelectedIndices().length == 3, "multi select");
            String lead = DeskUI.selected.path;
            DeskTabs.cycle(-1);
            DeskTabs.cycle(1);
            require(DeskUI.results.getSelectedIndices().length == 3 && DeskUI.selected.path.equals(lead),
                    "tab switch preserves multi-select and lead");
            DeskUI.orderPicker.setSelectedIndex(1);
            require(DeskUI.results.getSelectedIndices().length == 3 && DeskUI.selected.path.equals(lead),
                    "sort preserves multi-select and lead");
            DeskUI.togglePreview();
            require(DeskUI.previewHidden && !DeskUI.split.getRightComponent().isVisible(), "hide preview");
            DeskUI.showPreview();
            require(!DeskUI.previewHidden && DeskUI.split.getRightComponent().isVisible(), "restore preview");
            DeskActions.toggleGroups();
        });
        WorkflowSmoke.waitFor(() -> DeskUI.results.getModel().getSize() == DeskUI.hits.size() - 1, "group copies");
        edt(() -> {
            DeskActions.toggleGroups();
            require(DeskUI.results.getModel().getSize() == DeskUI.hits.size(), "expand copies");
        });
    }

    private static void scopes() throws Exception {
        String path = folder.toString();
        String arg = FolderRequests.ARG + Base64.getEncoder().encodeToString(path.getBytes(StandardCharsets.UTF_8));
        require(FolderRequests.decode(arg).equals(path), "Explorer argument");
        FolderRequests.post(path);
        try { FolderRequests.post(source.toString()); throw new AssertionError("request overwritten"); }
        catch (IOException expected) {}
        require(FolderRequests.take().equals(path) && FolderRequests.take() == null, "consume exactly once");
        FolderRequests.post(path);
        edt(() -> {
            DeskUI.busy = true;
            try { FolderRequests.receive(); }
            finally { DeskUI.busy = false; }
        });
        require(Files.notExists(FolderRequests.REQUEST), "busy app still accepts pending folder");
        write(FolderRequests.REQUEST, "owned elsewhere");
        require(FolderRequests.take() == null && Files.exists(FolderRequests.REQUEST), "unrelated file untouched");
        for (String bad : Arrays.asList(export.toString(), source.resolve("..").resolve("exports").toString(),
                folder.resolve("不存在").toString(), "\\\\server\\share\\folder", path + "\n", "relative")) {
            try { FolderRequests.rootFor(bad); throw new AssertionError("bad folder"); }
            catch (IOException expected) {}
        }
        edt(() -> {
            try { FolderRequests.select(path); } catch (IOException ex) { throw new RuntimeException(ex); }
            DeskUI.filter = 3;
            DeskUI.age = 1;
            DeskUI.sort = 2;
            DeskUI.advancedFilters = new QueryFilters("项目交付", "txt", "0", "1", "已作废", true, false);
            DeskTabs.syncControls();
            DeskUI.applyScope();
        });
        idle();
        require(DeskUI.hits.size() == 2, "subdirectory with filters");
        FilterPresets.Entry[] saved = new FilterPresets.Entry[1];
        edt(() -> saved[0] = FilterPresets.Entry.capture("在办项目"));
        require(FilterPresets.edit(saved[0], false).size() == 1, "persist");
        try { FilterPresets.edit(saved[0], false); throw new AssertionError("duplicate filter"); } catch (IOException expected) {}
        saved[0] = FilterPresets.read().get(0);
        require(saved[0].range == 1 && saved[0].rules.sensitive && saved[0].rules.exclude.equals("已作废"), "restore options");
        edt(() -> {
            DeskUI.resetFilters();
            DeskUI.input.setText("现场复核");
            try { saved[0].apply(); } catch (IOException e) { throw new RuntimeException(e); }
        });
        idle();
        require(DeskUI.hits.size() == 1 && DeskUI.last.equals("现场复核")
                && DeskUI.subfolder.equals(folder.toFile()) && DeskUI.filter == 3 && DeskUI.sort == 2, "reuse with different term");
        edt(() -> {
            DeskUI.input.setText("未提交的条件");
            try {
                DeskSettings preferences = new DeskSettings();
                preferences.theme.setSelected(!DeskUI.dark);
                preferences.save();
                require(DeskUI.selectedRoot().equals(folder.toFile()) && DeskUI.filter == 3 && DeskUI.age == 1
                        && DeskUI.advancedFilters.sensitive && DeskUI.input.getText().equals("未提交的条件")
                        && !DeskUI.querying, "non-structural save must not broaden scope or search an unfinished draft");
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });
        require(FilterPresets.edit(saved[0], true).isEmpty(), "remove preset");
        Path presets = profile.resolve("filter-presets.dat");
        Files.write(presets, new byte[]{1, 2});
        try { FilterPresets.edit(saved[0], false); throw new AssertionError("corrupt file rewritten"); }
        catch (IOException expected) { require(Files.size(presets) == 2, "preserve corrupt file"); }
    }

    private static void transfers() throws Exception {
        edt(() -> {
            DeskUI.resetFilters();
            DeskUI.input.setText("唯一标记词");
            DeskUI.submit();
        });
        idle();
        require(DeskUI.hits.size() == 1, "export fixture");
        ResultFiles.Row row = new ResultFiles.Row(DeskUI.hits.get(0));
        Path workbook = export.resolve("查询明细.xlsx");
        ResultFiles.export(workbook, Arrays.asList(row), () -> false);
        try (InputStream input = Files.newInputStream(workbook); XSSFWorkbook doc = new XSSFWorkbook(input)) {
            Sheet sheet = doc.getSheetAt(0);
            Cell text = sheet.getRow(1).getCell(0);
            require(text.getCellTypeEnum() == CellType.STRING && text.getStringCellValue().equals(row.file.getName()), "no formula injection");
            require(sheet.getRow(1).getCell(1).getStringCellValue().equals(row.file.getPath()), "path cell");
            require(sheet.getRow(1).getCell(4).getCellTypeEnum() == CellType.NUMERIC, "numeric Excel sizes");
            require(doc.getNumberOfSheets() == 1 && sheet.getLastRowNum() == 1 && sheet.getPaneInformation().isFreezePane(), "Excel structure");
        }
        try { ResultFiles.export(workbook, Arrays.asList(row), () -> false); throw new AssertionError("export overwrite"); }
        catch (FileAlreadyExistsException expected) {}
        Path cancelled = export.resolve("stopped.xlsx");
        try { ResultFiles.export(cancelled, Arrays.asList(row), () -> true); throw new AssertionError("cancel export"); }
        catch (InterruptedIOException expected) { require(!Files.exists(cancelled), "cancelled output"); }
        try { ResultFiles.copy(row, profile, () -> false); throw new AssertionError("profile protected"); }
        catch (IOException expected) {}
        try { ResultFiles.copy(row, export, () -> true); throw new AssertionError("cancel copy"); }
        catch (InterruptedIOException expected) {}
        ResultFiles.copy(row, export, () -> false);
        try { ResultFiles.copy(row, export, () -> false); throw new AssertionError("copy overwrite"); }
        catch (FileAlreadyExistsException expected) {}
        require(Arrays.equals(Files.readAllBytes(row.file.toPath()), Files.readAllBytes(export.resolve(row.file.getName()))), "identical copied bytes");
        try (java.util.stream.Stream<Path> children = Files.list(export)) {
            require(children.count() == 2, "no leftover part files");
        }
    }

    private static void quick() throws Exception {
        require(!DeskTabs.instantTerm("测") && !DeskTabs.instantTerm("😀") && DeskTabs.instantTerm("测试"), "typing bounds");
        edt(() -> {
            DeskLibrary.cfg.rememberQueries = true;
            QuickSearch.create();
            QuickSearch.box.setFocusableWindowState(false);
            QuickSearch.box.setAutoRequestFocus(false);
            QuickSearch.box.setBounds(-30000, -30000, 700, 504);
            QuickSearch.box.setVisible(true);
            QuickSearch.field.setText("错误词");
            QuickSearch.runNow();
            QuickSearch.field.setText("采购记录");
        });
        WorkflowSmoke.waitFor(() -> QuickSearch.list.getModel().getSize() == 8, "debounced popup query");
        edt(() -> {
            WorkflowSmoke.render(QuickSearch.box.getContentPane(), "quick16");
            QuickSearch.field.getActionMap().get("DOWN").actionPerformed(null);
            require(QuickSearch.list.getSelectedIndex() == 1, "arrow navigation");
            QuickSearch.field.setText("测试");
            QuickSearch.runNow();
            QuickSearch.hide();
            require(QuickSearch.field.getText().isEmpty() && !QuickSearch.visible(), "popup cleared");
        });
        idle();
        require(new QueryShelf(false).read().isEmpty() && DeskUI.last.equals("唯一标记词"), "quick privacy and isolation");
        edt(QuickSearch::dispose);
    }

    private static void resources() throws Exception {
        IndexResources.Snapshot snapshot = DeskUI.worker.submit(IndexResources::snapshot).get(30, TimeUnit.SECONDS);
        require(snapshot.heapMax > 0 && snapshot.usage.indexes > 0 && snapshot.trend.contains("条"), "resource sampling");
        edt(() -> {
            ResourcePanel panel = new ResourcePanel(DeskUI.frame);
            panel.dialog.addNotify();
            panel.dialog.validate();
            panel.render(snapshot);
            WorkflowSmoke.render(panel.dialog.getContentPane(), "resources16");
            panel.dialog.dispose();
            try {
                DeskSettings editor = new DeskSettings();
                editor.quickWindow.setSelected(true);
                editor.smartSearch.setSelected(false);
                editor.instantSearch.setSelected(true);
                editor.typingDelay.setSelectedIndex(1);
                editor.cacheMiB.setSelectedIndex(2);
                editor.useJournal.setSelected(false);
                editor.compactIndex.setSelected(false);
                editor.adaptiveIndex.setSelected(false);
                editor.searchChoice.setSelectedIndex(DeskStart.Config.PINYIN);
                editor.collect();
                editor.draft.save();
                editor.box.dispose();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });
        DeskStart.Config c = DeskStart.Config.load();
        require(c.quickWindow && !c.smartSearch && c.instantSearch && c.typingDelay == 300 && c.cacheMiB == 16
                && !c.compactIndex && !c.adaptiveIndex && !c.useJournal && c.searchMode == DeskStart.Config.PINYIN
                && "preserved".equals(c.p.getProperty("customFlag")), "settings roundtrip");
        edt(() -> {
            for (int i = 0; i < 6; i++) {
                require(DeskTabs.add(), "budget tab");
                DeskUI.hits = new ArrayList<>();
                for (int k = 0; k < 510; k++) DeskUI.hits.add(new DeskUI.Hit("sample" + k + ".txt", 0, 1));
            }
            require(DeskTabs.retainedRows() <= 2000, "background result budget");
            require(DeskTabs.countTabs() == 8 && !DeskTabs.add(), "tab limit");
            DeskTabs.invalidate();
            require(DeskTabs.retainedRows() == 0, "release on index change");
            PreviewCenter.release();
            DeskUI.frame.dispose();
        });
    }

    public static void main(String[] args) {
        try {
            collection();
            tabs();
            scopes();
            transfers();
            quick();
            resources();
            System.out.println("PASS: tab jobs, scope, presets, Explorer request, XLSX, safe copies, popup, resource panel, memory, preferences");
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
