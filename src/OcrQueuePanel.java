// SPDX-License-Identifier: EPL-1.0

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Modeless work is suspended while the modal settings window owns this panel. */
final class OcrQueuePanel extends DeskUI {
    private final JDialog dialog;
    private final JList<OcrQueue.Job> items = new JList<>();
    private final JLabel summary = label("正在核对队列…", 13, false, hint);
    private final JLabel quota = label("", 13, false, hint);
    private final JLabel count = label("", 14, true, blue);
    private final Btn pause, first, remove, clear, close;
    private boolean running;
    private boolean resume;

    OcrQueuePanel(JDialog owner) {
        dialog = QueryPanel.dialog(owner, "后台识别队列", 752, 495);
        dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { leave(); }
        });
        bind((JComponent)dialog.getContentPane(), "ESCAPE", this::leave);
        JPanel header = pane(0, 8);
        header.add(QueryPanel.heading("后台识别队列", "按当前已保存的语言显示。按页保存，暂停、退出或中断后可续识别。"), "North");
        header.add(count, "West");
        header.add(quota, "East");
        dialog.add(header, "North");
        items.setBackground(paper);
        items.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        items.setFixedCellHeight(64 + 2 * Math.max(0, cfg.scale));
        items.getAccessibleContext().setAccessibleName("待识别文件与已完成页数");
        items.setCellRenderer((list, job, n, selected, focused) -> {
            JPanel row = pane(12, 4);
            row.setBorder(new EmptyBorder(9, 12, 9, 12));
            row.setOpaque(true);
            row.setBackground(selected ? tint : paper);
            row.add(label(" " + job.file.getName(), 14, true, selected ? blue : ink), "North");
            row.add(label(" " + job.file.getParent(), 12, false, hint));
            row.add(label(job.progress(), 12, false, hint), "East");
            row.setToolTipText(htmlSafe(job.file.getPath()));
            return row;
        });
        dialog.add(scroll(items));
        JPanel footer = pane(0, 10);
        footer.add(summary, "North");
        JPanel buttons = row(6);
        buttons.add(pause = new Btn("暂停队列", 2, () -> act(() -> OcrBackground.pause(!resume))));
        buttons.add(first = new Btn("优先处理", 0, this::prioritize));
        buttons.add(remove = new Btn("取消所选", 0, this::removeSelected));
        remove.setToolTipText("保留已识别的页面。下次更新索引时可能重新入队。");
        buttons.add(clear = new Btn("清空队列", 0, this::clearAll));
        footer.add(buttons);
        footer.add(close = new Btn("关闭", 1, this::leave), "East");
        dialog.add(footer, "South");
        items.addListSelectionListener(e -> {
            remove.setEnabled(!running && items.getSelectedIndex() >= 0);
            first.setEnabled(!running && items.getSelectedIndex() > 0 && OcrBackground.enabled());
        });
        enable(false);
    }

    private void leave() { if (!running) dialog.dispose(); }

    JDialog editor() {
        act(() -> {});
        return dialog;
    }

    void open() { QueryPanel.present(editor()); }

    private void enable(boolean on) {
        items.setEnabled(on);
        pause.setEnabled(on && cfg.ocr && !OcrBackground.damaged()
                && (OcrBackground.snapshot().paused || !OcrBackground.snapshot().jobs.isEmpty()));
        remove.setEnabled(on && items.getSelectedIndex() >= 0);
        first.setEnabled(on && items.getSelectedIndex() > 0 && OcrBackground.enabled());
        clear.setEnabled(on && cfg.ocr && (OcrBackground.damaged() || !OcrBackground.snapshot().jobs.isEmpty()));
        close.setEnabled(on);
    }

    private void removeSelected() {
        OcrQueue.Job selected = items.getSelectedValue();
        if (selected == null || running) return;
        act(() -> OcrBackground.remove(selected));
    }

    private void prioritize() {
        OcrQueue.Job selected = items.getSelectedValue();
        if (selected == null || running) return;
        items.clearSelection();
        act(() -> OcrBackground.promote(selected.file));
    }

    private void clearAll() {
        if (running || JOptionPane.showConfirmDialog(dialog,
                "取消当前资料库所有语言的待处理任务？\n已识别文字和原文档会保留。下次更新索引时可能重新入队。",
                "清空后台队列", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        act(OcrBackground::clear);
    }

    @FunctionalInterface
    private interface Edit { void run() throws IOException; }

    private void act(Edit edit) {
        if (running) return;
        running = true;
        enable(false);
        worker.execute(() -> {
            String error = "";
            try { edit.run(); }
            catch (IOException | SecurityException unavailable) {
                error = unavailable.getClass() == IOException.class && unavailable.getMessage() != null
                        ? unavailable.getMessage() : "未能更改队列，请检查空间和目录权限。";
            }
            OcrQueue queue = OcrBackground.snapshot();
            List<OcrQueue.Job> visible = new ArrayList<>();
            for (OcrQueue.Job job : queue.jobs.values()) if (cfg.ocr && job.active()) visible.add(job);
            String usage = ocrUsage();
            String message = error.isEmpty() ? OcrBackground.summary() : error;
            SwingUtilities.invokeLater(() -> {
                running = false;
                int index = Math.max(0, items.getSelectedIndex());
                items.setListData(visible.toArray(new OcrQueue.Job[0]));
                if (!visible.isEmpty()) items.setSelectedIndex(Math.min(index, visible.size() - 1));
                count.setText((queue.paused ? "暂停中    " : "") + "待识别 " + visible.size() + " 份"
                        + (visible.size() < queue.jobs.size() ? "    其他语言 " + (queue.jobs.size() - visible.size()) + " 份" : ""));
                quota.setText(usage);
                summary.setText(message);
                summary.setToolTipText(" " + message);
                resume = queue.paused;
                pause.setText(resume ? "继续队列" : "暂停队列");
                enable(true);
                if (info != null && syncLabel != null) stats();
            });
        });
    }
}
