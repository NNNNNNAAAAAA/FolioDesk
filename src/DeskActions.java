// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.datatransfer.*;
import java.awt.event.*;
import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Search tools and multi-selection. Bulk I/O stays on the document worker. */
final class DeskActions extends DeskUI {
    private static Btn menu, files, previewToggle, reasons;
    private static SearchGroups grouped;
    private static volatile int groupScan;
    private static boolean grouping;
    static SearchReport report;
    private DeskActions() {}

    static JPanel buttons() {
        JPanel actions = row(4);
        actions.add(DeskTabs.small("筛选方案", 0, FilterPresets::showList, "保存或复用筛选条件   Ctrl + Shift + L"));
        actions.add(files = DeskTabs.small("批量操作", 0, DeskActions::fileMenu, "多选、复制或导出搜索结果"));
        actions.add(previewToggle = DeskTabs.small("隐藏预览", 0, DeskUI::togglePreview, "显示或隐藏右侧预览   Alt + P"));
        actions.add(menu = DeskTabs.small("更多工具  …", 1, DeskActions::toolsMenu, "快速搜索、查重、索引失败与资源监控"));
        return actions;
    }

    private static void item(JPopupMenu popup, String name, boolean enabled, Runnable callback) {
        JMenuItem item = new JMenuItem(name);
        item.setEnabled(enabled);
        item.setOpaque(true);
        item.setFont(font(13, false));
        item.setBorder(new EmptyBorder(8, 14, 8, 16));
        item.setForeground(enabled ? ink : hint);
        item.setBackground(paper);
        item.addActionListener(e -> callback.run());
        popup.add(item);
    }

    private static JPopupMenu popup() {
        JPopupMenu popup = new JPopupMenu();
        popup.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(edge), new EmptyBorder(5, 1, 5, 1)));
        popup.setBackground(paper);
        return popup;
    }

    private static void openMenu(JPopupMenu p, JComponent b) {
        p.show(b, Math.min(0, b.getWidth() - p.getPreferredSize().width), b.getHeight() + 4);
    }

    static void fileMenu() {
        JPopupMenu p = popup();
        boolean any = results.getModel().getSize() > 0;
        item(p, "全选可见结果       Ctrl + A", any, () -> results.setSelectionInterval(0, results.getModel().getSize()-1));
        appendFileActions(p);
        p.addSeparator();
        item(p, "导出所有可见结果到 Excel", any, () -> transfer(true, true));
        openMenu(p, files);
    }

    static void appendFileActions(JPopupMenu p) {
        int n = results.getSelectedIndices().length;
        p.addSeparator();
        item(p, "复制 " + n + " 个文件到剪贴板", n > 0, () -> clipboard(false));
        item(p, "复制 " + n + " 条路径", n > 0, () -> clipboard(true));
        item(p, "复制到文件夹…", n > 0 && !busy, () -> transfer(false, false));
        item(p, "导出所选到 Excel…", n > 0, () -> transfer(true, false));
        if (grouped != null && selected != null && grouped.members(selected).size() > 1)
            item(p, "展开副本并选中同组文件", true, DeskActions::expand);
    }

    static void toolsMenu() {
        JPopupMenu p = popup();
        item(p, "快速浮窗       Ctrl + Shift + Q", !busy && !settings, QuickSearch::show);
        item(p, "新建标签       Ctrl + T", !busy, DeskTabs::add);
        item(p, "关闭标签       Ctrl + W", !busy, DeskTabs::closeCurrent);
        p.addSeparator();
        item(p, grouping ? "停止检查重复内容" : grouped == null ? "合并显示相同内容" : "恢复全部路径",
            grouping || !querying && !busy && results.getModel().getSize() > 0, DeskActions::toggleGroups);
        if (grouped != null) item(p, "展开当前文件的副本", selected != null && grouped.members(selected).size() > 1, DeskActions::expand);
        item(p, "搜索核验明细", report != null && report.total() > 0, DeskActions::showReport);
        p.addSeparator();
        item(p, "在预览中查找       Ctrl + F", selected != null, () -> { showPreview(); PreviewCenter.find(); });
        item(p, (PreviewCenter.detached() ? "返回主窗口" : "独立预览") + "       Ctrl + Shift + P",
                selected != null, () -> { showPreview(); PreviewCenter.detachOrDock(); });
        item(p, "全屏预览       F11", selected != null, () -> { showPreview(); PreviewCenter.fullScreen(); });
        p.addSeparator();
        item(p, "解析失败与重试", !busy && !querying, ResourcePanel::failures);
        item(p, "资源监控", true, () -> ResourcePanel.show(frame));
        item(p, SharePanel.activeSession() ? "管理共享   ·   已开启" : "网页与局域网搜索", true, () -> SharePanel.show(frame));
        openMenu(p, menu);
    }

    static Btn makeReportButton() {
        reasons = DeskTabs.small("明细", 0, DeskActions::showReport, "查看未完成核验的原因和路径");
        reasons.setVisible(false);
        return reasons;
    }

    private static void showReport() {
        if (report != null && report.total() > 0) message("搜索核验明细", "仅在本次搜索中展示，切换到新查询后不再保留。", report.details());
    }

    static void message(String title, String subtitle, String body) {
        JDialog d = QueryPanel.dialog(frame, title, 700, 475);
        d.add(QueryPanel.heading(title, subtitle), "North");
        JTextArea text = new JTextArea(body);
        text.setEditable(false);
        text.setFont(font(13, false));
        text.setBackground(paper);
        text.setForeground(ink);
        text.setBorder(new EmptyBorder(12, 14, 12, 14));
        text.setLineWrap(true);
        text.setCaretPosition(0);
        d.add(scroll(text));
        JPanel close = row(4);
        close.add(new Btn("关闭", 1, d::dispose));
        d.add(close, "South");
        QueryPanel.present(d);
    }

    static void previewLabel() {
        if (previewToggle != null) previewToggle.setText(previewHidden ? "显示预览" : "隐藏预览");
    }

    static void selectionChanged() {
        if (files == null) return;
        int n = results.getSelectedIndices().length;
        files.setText(n > 1 ? "已选 " + n : "批量操作");
    }

    static void clearReport() {
        report = null;
        if (reasons != null) reasons.setVisible(false);
    }

    static void resetGroups() { grouped = null; grouping = false; ++groupScan; }
    static void reset() { resetGroups(); clearReport(); }

    static List<Hit> visible(List<Hit> show) {
        if (reasons != null) reasons.setVisible(!busy && report != null && report.total() > 0);
        if (grouped == null) return show;
        List<Hit> rows = grouped.collapse(show);
        meta.setText(rows.size() + " 个结果  ·  合并 " + (show.size() - rows.size()) + " 个副本");
        detail.setVisible(true);
        detail.setText(grouped.note());
        detail.setToolTipText(" " + grouped.note() + "   " + notice);
        return rows;
    }

    static String groupPrefix(Hit h) {
        if (grouped == null) return "";
        int n = grouped.members(h).size();
        return n > 1 ? "[" + n + " 份]  " : "";
    }

    static void reselect(String path) {
        for (int i = 0; i < results.getModel().getSize(); i++) {
            if (path.equals(results.getModel().getElementAt(i).path)) {
                results.setSelectedIndex(i);
                results.ensureIndexIsVisible(i);
                return;
            }
        }
    }

    private static void expand() {
        if (grouped == null || selected == null) return;
        List<Hit> copies = grouped.members(selected);
        resetGroups();
        showHits();
        results.setValueIsAdjusting(true);
        results.clearSelection();
        for (int i=0; i<results.getModel().getSize(); i++)
            if (copies.contains(results.getModel().getElementAt(i))) results.addSelectionInterval(i,i);
        results.setValueIsAdjusting(false);
        if (!results.isSelectionEmpty()) results.ensureIndexIsVisible(results.getMinSelectionIndex());
    }

    static void toggleGroups() {
        if (grouped != null || grouping) { resetGroups(); showHits(); return; }
        if (busy || querying || results.getModel().getSize() == 0) return;
        List<Hit> current = new ArrayList<>();
        for (int i = 0; i < results.getModel().getSize(); i++) current.add(results.getModel().getElementAt(i));
        int token = ++groupScan;
        grouping = true;
        QueryPanel.feedback("正在核对可见文件的内容，原文件均保留。可在更多工具中停止。");
        worker.execute(() -> {
            try {
                SearchGroups groups = SearchGroups.inspect(current, () -> groupScan != token);
                SwingUtilities.invokeLater(() -> {
                    if (token != groupScan) return;
                    grouping = false;
                    grouped = groups.groups() == 0 ? null : groups;
                    showHits();
                    if (grouped == null) QueryPanel.feedback(groups.note());
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    if (token == groupScan) {
                        grouping = false;
                        QueryPanel.feedback("未能检查重复内容，已保留全部结果。");
                    }
                });
            }
        });
    }

    static void clipboard(boolean text) {
        List<File> selectedFiles = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        for (Hit h : results.getSelectedValuesList()) {
            selectedFiles.add(new File(h.path));
            paths.add(h.path);
        }
        if (paths.isEmpty()) return;
        Transferable files = new Transferable() {
            @Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.javaFileListFlavor}; }
            @Override public boolean isDataFlavorSupported(DataFlavor f) { return DataFlavor.javaFileListFlavor.equals(f); }
            @Override public Object getTransferData(DataFlavor f) throws UnsupportedFlavorException {
                if (!isDataFlavorSupported(f)) throw new UnsupportedFlavorException(f);
                return new ArrayList<>(selectedFiles);
            }
        };
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(text
                    ? new StringSelection(String.join(System.lineSeparator(), paths)) : files, null);
            QueryPanel.feedback("已复制 " + paths.size() + (text ? " 条路径。" : " 个文件，可在资源管理器粘贴。"));
        } catch (IllegalStateException ex) { QueryPanel.feedback("剪贴板忙，请稍后重试。"); }
    }

    static void export() { transfer(true, true); }

    private static void transfer(boolean excel, boolean all) {
        if (settings || busy || results.getModel().getSize() == 0) return;
        List<ResultFiles.Row> rows = new ArrayList<>();
        if (all) for (int i = 0; i < results.getModel().getSize(); i++) rows.add(new ResultFiles.Row(results.getModel().getElementAt(i)));
        else for (Hit h : results.getSelectedValuesList()) rows.add(new ResultFiles.Row(h));
        if (rows.isEmpty()) return;
        JFileChooser picker = new JFileChooser();
        picker.setDialogTitle((excel ? "导出 " : "复制 ") + rows.size() + " 项，保留已有文件");
        if (excel) {
            picker.setSelectedFile(new File("FolioDesk-搜索结果.xlsx"));
            picker.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Excel 工作簿", "xlsx"));
        } else picker.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        settings = true;
        try {
            if (picker.showDialog(frame, excel ? "导出" : "复制到此文件夹") != JFileChooser.APPROVE_OPTION) return;
            File f = picker.getSelectedFile();
            Path target = excel && !f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".xlsx")
                    ? new File(f.getPath() + ".xlsx").toPath() : f.toPath();
            transferDialog(excel, target, rows);
        } finally { settings = false; }
    }

    private static void transferDialog(boolean excel, Path target, List<ResultFiles.Row> rows) {
        JDialog d = QueryPanel.dialog(frame, excel ? "导出结果" : "复制文件", 550, 282);
        d.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        d.add(QueryPanel.heading((excel ? "正在导出 " : "正在复制 ") + rows.size() + " 项", "遇到同名文件会跳过。停止后已复制的文件会保留。"), "North");
        AtomicBoolean cancel = new AtomicBoolean();
        d.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { cancel.set(true); }
        });
        bind((JComponent)d.getContentPane(), "ESCAPE", () -> cancel.set(true));
        JProgressBar bar = new JProgressBar(0, rows.size());
        bar.setIndeterminate(excel);
        bar.setForeground(blue);
        JPanel middle = new JPanel(new GridBagLayout());
        middle.setOpaque(false);
        bar.setPreferredSize(new Dimension(424, 9));
        middle.add(bar);
        d.add(middle);
        JPanel buttons = row(6);
        buttons.add(new Btn("停止", 1, () -> cancel.set(true)));
        d.add(buttons, "South");
        worker.execute(() -> {
            int ok = 0, checked = 0;
            StringBuilder errors = new StringBuilder();
            try {
                if (excel) { ResultFiles.export(target, rows, cancel::get); ok = rows.size(); }
                else for (ResultFiles.Row row : rows) {
                    if (cancel.get()) break;
                    try { ResultFiles.copy(row, target, cancel::get); ok++; }
                    catch (InterruptedIOException ex) { break; }
                    catch (IOException | SecurityException ex) {
                        if (errors.length() < 8000) errors.append(row.file.getName()).append("   ")
                            .append(ex instanceof FileAlreadyExistsException ? "已存在" : "无法复制，请检查源文件、权限和空间").append('\n');
                    }
                    int done = ++checked;
                    if ((done & 7) == 0) SwingUtilities.invokeLater(() -> bar.setValue(done));
                }
            } catch (InterruptedIOException ignored) {}
            catch (Exception ex) {
                errors.append(ex instanceof FileAlreadyExistsException ? "同名文件已存在，请另选文件名。"
                        : "无法写入，请检查目标、权限和磁盘空间。");
            }
            String summary = (cancel.get() ? "已停止   ·   " : "") + (excel ? "已导出 " : "已复制 ") + ok + " / " + rows.size() + " 项";
            SwingUtilities.invokeLater(() -> {
                d.dispose();
                QueryPanel.feedback(summary);
                if (errors.length() > 0) message(summary, "未完成的项目保留原状。以下仅展示部分原因。", errors.toString());
            });
        });
        QueryPanel.present(d);
    }
}
