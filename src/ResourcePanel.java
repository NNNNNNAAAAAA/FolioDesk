// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Resource figures are sampled only while this panel is open. No tracking service. */
final class ResourcePanel extends DeskUI {
    final JDialog dialog;
    private final Meter spaceMeter = new Meter("资料库存储");
    private final Meter heapMeter = new Meter("Java 堆内存");
    private final Meter cacheMeter = new Meter("正文复用缓存");
    private final JLabel state = label("正在读取本机统计…", 12, false, hint);
    private final JLabel[] fields = new JLabel[5];
    private final JTextArea trend = new JTextArea();
    private final Btn refresh, clear;
    private final Timer timer;
    private boolean running;
    private long nextSample;

    private static String size(long n) { return LibraryStatus.size(n); }

    private static final class Meter extends Card {
        private final JLabel amount = label("—", 19, true, ink);
        private final JLabel line2 = label(" ", 12, false, hint);
        private float fraction;
        Meter(String title) {
            super(14, paper, edge, 14);
            JPanel inside = pane(0, 7);
            inside.add(label(title, 13, true, hint), "North");
            inside.add(amount);
            JPanel bottom = pane(0, 8);
            bottom.add(new JComponent() {
                @Override public Dimension getPreferredSize() { return new Dimension(80, 6); }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D a = (Graphics2D)g.create();
                    aa(a);
                    int w = getWidth();
                    a.setColor(edge);
                    a.fillRoundRect(0, 0, w, 6, 6, 6);
                    a.setColor(fraction >= 0.9f ? c(0xb65a08, 0xf6b256) : blue);
                    a.fillRoundRect(0, 0, Math.round(fraction * w), 6, 6, 6);
                    a.dispose();
                }
            }, "North");
            bottom.add(line2);
            inside.add(bottom, "South");
            add(inside);
        }
        void value(long used, long limit, String note) {
            fraction = limit <= 0 ? 0 : Math.min(1f, used / (float)limit);
            amount.setText(ResourcePanel.size(used));
            line2.setText(note);
            line2.setToolTipText(" " + note);
            repaint();
        }
    }

    ResourcePanel(Window owner) {
        dialog = QueryPanel.dialog(owner, "资源监控", 810, 666);
        dialog.add(QueryPanel.heading("资源监控", "统计当前生效的存储位置。正文缓存包含在总占用中，复用次数按本次运行统计。"), "North");
        JPanel stack = DeskSettings.stack();
        JPanel meters = new JPanel(new GridLayout(1, 3, 10, 0));
        meters.setOpaque(false);
        meters.add(spaceMeter);
        meters.add(heapMeter);
        meters.add(cacheMeter);
        DeskSettings.put(stack, meters, 128);
        Card measures = new Card(14, paper, edge, 15);
        JPanel rows = new JPanel(new GridLayout(fields.length, 1, 0, 5));
        rows.setOpaque(false);
        String[] prompts = {"磁盘明细", "缓存复用", "资源调度", "NTFS 日志", "索引压缩"};
        for (int i = 0; i < prompts.length; i++) {
            JPanel row = pane(15, 0);
            JLabel title = label(prompts[i], 13, true, ink);
            title.setPreferredSize(new Dimension(95, 23));
            row.add(title, "West");
            row.add(fields[i] = label("—", 13, false, ink));
            rows.add(row);
        }
        measures.add(rows);
        DeskSettings.put(stack, measures, 170);
        JPanel bottom = pane(15, 0);
        refresh = new Btn("刷新", 1, () -> sample(false));
        clear = new Btn("清空正文缓存", 0, this::confirmClear);
        clear.setEnabled(false);
        JPanel actions = row(6);
        actions.add(clear);
        actions.add(refresh);
        actions.add(new Btn("关闭", 0, dialog::dispose));
        bottom.add(actions, "East");
        bottom.add(state);
        dialog.add(bottom, "South");
        Card history = new Card(14, paper, edge, 13);
        JPanel logs = pane(0, 8);
        logs.add(label("索引大小与增量     /     用时与记录数     ·     最近 24 次", 13, true, ink), "North");
        trend.setEditable(false);
        trend.setFont(font(13, false));
        trend.setForeground(ink);
        trend.setBackground(paper);
        trend.getAccessibleContext().setAccessibleName("索引变化记录");
        logs.add(scroll(trend));
        history.add(logs);
        DeskSettings.put(stack, history, 160);
        JPanel host = pane(0, 0);
        host.add(stack, "North");
        JScrollPane viewport = scroll(host);
        viewport.getViewport().setBackground(bg);
        viewport.getVerticalScrollBar().setUnitIncrement(27);
        dialog.add(viewport);
        timer = new Timer(2500, e -> tick());
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowOpened(WindowEvent e) { tick(); timer.start(); }
            @Override public void windowClosed(WindowEvent e) { timer.stop(); }
        });
    }

    static void show(Window owner) {
        ResourcePanel panel = new ResourcePanel(owner);
        try { QueryPanel.present(panel.dialog); }
        finally { panel.timer.stop(); }
    }

    private void tick() {
        if (!dialog.isShowing()) { timer.stop(); return; }
        Runtime vm = Runtime.getRuntime();
        heapMeter.value(vm.totalMemory() - vm.freeMemory(), vm.maxMemory(), "上限 " + size(vm.maxMemory()));
        if (System.nanoTime() >= nextSample) sample(false);
        if (busy) state.setText(stage);
    }

    private void confirmClear() {
        if (running || busy) return;
        if (JOptionPane.showConfirmDialog(dialog, "清空本库的压缩正文及内存中的候选编号，保留文档、索引、OCR 和设置。\n"
                + "相同文件以后可能需要重新解析。操作会立即生效。", "清空正文复用缓存", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION) sample(true);
    }

    private void sample(boolean clean) {
        if (running || (clean && busy)) return;
        running = true;
        clear.setEnabled(false);
        refresh.setEnabled(false);
        nextSample = System.nanoTime() + 30000000000L;
        state.setText(clean ? "正在清理正文复用缓存…" : busy ? stage : "正在读取…");
        worker.execute(() -> {
            try {
                long removed = clean ? IndexTextCache.clear() : 0;
                IndexResources.Snapshot snapshot = IndexResources.snapshot();
                SwingUtilities.invokeLater(() -> {
                    running = false;
                    indexSize = snapshot.usage.total;
                    stats();
                    if (!dialog.isDisplayable()) return;
                    refresh.setEnabled(true);
                    clear.setEnabled(!busy && (snapshot.cacheEntries > 0 || SearchCandidates.bytes() > 0));
                    render(snapshot);
                    if (clean) state.setText("已清理 " + size(removed));
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    running = false;
                    refresh.setEnabled(true);
                    state.setText(clean ? "清理未完成，请刷新检查" : "暂时无法读取统计");
                });
            }
        });
    }

    void render(IndexResources.Snapshot s) {
        LibraryStatus.Usage u = s.usage;
        spaceMeter.value(u.total, cfg.limit * MB, "上限 " + size(cfg.limit * MB) + "   ·   可用 " + size(u.free));
        heapMeter.value(s.heapUsed, s.heapMax, "上限 " + size(s.heapMax));
        cacheMeter.value(s.cacheBytes, cfg.cacheMiB * MB, s.cacheEntries + " 项   ·   " +
                (cfg.cacheMiB > 0 ? "上限 " + cfg.cacheMiB + " MiB" : "已停用"));
        fields[0].setText("索引 " + size(u.indexes) + "    OCR " + size(u.ocr) + "    临时 " + size(u.temp)
                + "    其他（含缓存）" + size(u.other));
        fields[1].setText("命中 " + s.cacheHits + "    未命中 " + s.cacheMisses + "    淘汰 " + s.evictions
                + "    压缩节省 " + size(s.bytesSaved) + "    复用源文件 " + size(s.readBytes));
        fields[2].setText("系统 CPU " + (s.cpuPercent < 0 ? "暂无读数" : s.cpuPercent + "%")
                + "    ·    " + (cfg.adaptiveIndex ? s.throttled ? "忙时降速中" : "已启用忙时降速" : "已关闭忙时降速")
                + (s.lastIndexMs <= 0 ? "" : String.format(Locale.ROOT, "    ·    上次用时 %.1f 秒", s.lastIndexMs / 1000.0)));
        fields[3].setText(s.journal + "   ·   已跳过 " + IndexReuse.saved() + " 次重复文件通知");
        fields[4].setText(s.compression + "   ·   检索候选占用 " + size(SearchCandidates.bytes())
                + "    命中 " + SearchCandidates.hits() + " 次");
        for (JLabel l : fields) l.setToolTipText(" " + l.getText());
        if (!s.trend.equals(trend.getText())) {
            trend.setText(s.trend);
            trend.setCaretPosition(0);
        }
        state.setText(s.lastUpdate.isEmpty() ? "每 30 秒更新磁盘统计" : s.lastUpdate);
        state.setToolTipText(" " + scheduleDetail());
    }

    static void failures() {
        if (busy || settings || querying) return;
        JDialog d = QueryPanel.dialog(frame, "解析失败与重试", 780, 518);
        d.add(QueryPanel.heading("解析失败与重试", "单独重试不会修改原件。XLSX 文件上限 64 MiB，其他文件上限 32 MiB。"), "North");
        AtomicBoolean closed = new AtomicBoolean();
        JList<IndexFailures.Entry> rows = new JList<>();
        rows.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        rows.setFixedCellHeight(64);
        rows.setBackground(paper);
        rows.getAccessibleContext().setAccessibleName("解析失败文件");
        rows.setCellRenderer((source, entry, i, selected, focused) -> {
            JPanel row = pane(10, 5);
            row.setBorder(new EmptyBorder(10, 12, 8, 12));
            row.setOpaque(true);
            row.setBackground(selected ? tint : paper);
            JPanel heading = pane(16, 0);
            heading.add(label(entry.file.getName(), 14, true, selected ? blue : ink));
            heading.add(label(entry.reason, 12, false, hint), "East");
            row.add(heading, "North");
            row.add(label(entry.file.getPath(), 12, false, hint));
            row.setToolTipText(" " + entry.reason + "  ·  " + entry.file.getPath());
            return row;
        });
        d.add(scroll(rows));
        JPanel bottom = pane(9, 0);
        JLabel message = label("正在读取索引记录…", 12, false, hint);
        bottom.add(message);
        JPanel actions = row(5);
        Btn retry = new Btn("重试选中项", 2, () -> {
            IndexFailures.Entry entry = rows.getSelectedValue();
            if (entry == null || busy) return;
            d.dispose();
            retry(entry);
        });
        retry.setEnabled(false);
        rows.addListSelectionListener(e -> retry.setEnabled(rows.getSelectedIndex() >= 0));
        actions.add(new Btn("关闭", 0, d::dispose));
        actions.add(retry);
        bottom.add(actions, "East");
        d.add(bottom, "South");
        worker.execute(() -> {
            try {
                List<IndexFailures.Entry> entries = IndexFailures.read(closed::get);
                int count = indexWarnings;
                SwingUtilities.invokeLater(() -> {
                    if (closed.get()) return;
                    rows.setListData(entries.toArray(new IndexFailures.Entry[0]));
                    if (!entries.isEmpty()) rows.setSelectedIndex(0);
                    message.setText(count == 0 ? "当前索引中没有文件解析错误" :
                            count + " 份异常" + (count > entries.size() ? "，显示前 " + entries.size() + " 份" : ""));
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> { if (!closed.get()) message.setText("读取失败，请检查索引状态。"); });
            }
        });
        try { QueryPanel.present(d); }
        finally { closed.set(true); }
    }

    static void retry(IndexFailures.Entry entry) {
        String previousQuery = last;
        begin("正在重试一份文件");
        hits.clear();
        last = notice = "";
        showHits();
        worker.execute(() -> {
            long started = System.nanoTime();
            boolean began = false, fixed = false;
            String message;
            try {
                guard();
                check();
                if (LibraryStatus.interrupted()) throw new IOException("请先更新索引，处理上次意外中断。");
                LibraryStatus.begin();
                began = true;
                fixed = IndexFailures.retry(entry);
                if (fixed && appliedDelta != null) {
                    coverage(appliedDelta);
                    total = Math.max(0, count() - stale.size() + names.size());
                }
                check();
                message = fixed ? "已完成单文件重试" : "文件仍无法解析，请检查原件或手动更新索引";
            } catch (Throwable ex) {
                fixed = false;
                message = space ? "空间保护已停止重试" : stop ? "重试已停止" :
                        ex instanceof IOException && ex.getMessage() != null ? ex.getMessage() : "重试未完成，请更新索引";
            } finally { queue.clear(); }
            if (began) LibraryStatus.record(fixed ? "单文件重试成功" : "单文件重试未完成", 1, total, names.size(),
                    indexWarnings, 0, 0, System.nanoTime() - started);
            long used = LibraryStatus.used();
            String recent = LibraryStatus.mostRecent();
            boolean complete = fixed;
            String result = message;
            SwingUtilities.invokeLater(() -> {
                indexSize = used;
                lastUpdate = recent;
                boolean resume = deferredTerm == null && !previousQuery.isEmpty() && previousQuery.equals(input.getText().trim());
                if (resume) { deferredTerm = previousQuery; deferredMode = searchMode; }
                restoring = resume;
                try { done(result); } finally { restoring = false; }
                if (!complete) JOptionPane.showMessageDialog(frame, result, "单文件重试", JOptionPane.INFORMATION_MESSAGE);
            });
        });
    }
}
