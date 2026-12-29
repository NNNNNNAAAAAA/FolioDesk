// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** On-demand maintenance. Inspections run on the existing serialized worker. */
final class LibraryTools extends DeskUI {
    private final JDialog dialog;
    private final DeskSettings editor;
    private final JLabel summary = label("正在读取索引…", 13, true, blue);
    private final JTextArea report = new JTextArea();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Btn repair, clean, duplicates, suggest, close;
    private IndexMaintenance.Report state;

    static void inspect(DeskSettings editor) {
        if (busy || (editor == null && settings)) return;
        if (querying) searchOrCancel();
        LibraryTools panel = new LibraryTools(editor);
        panel.inspectIndex(false);
        QueryPanel.present(panel.dialog);
    }

    private LibraryTools(DeskSettings editor) {
        this.editor = editor;
        dialog = QueryPanel.dialog(editor == null ? frame : editor.box, "索引体检", 735, 518);
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) { cancelled.set(true); }
        });
        String hintText = editor == null ? "只检查已配置的资料库。选择查重后才会读取候选文件内容。"
                : "按当前已生效的索引统计。建议可添加到设置草稿，保存后才会生效。";
        JPanel titleBar = QueryPanel.heading("索引体检", hintText);
        titleBar.add(summary, "South");
        dialog.add(titleBar, "North");
        report.setEditable(false);
        report.setBackground(paper);
        report.setForeground(ink);
        report.setFont(font(14, false));
        report.setBorder(new EmptyBorder(15, 16, 15, 16));
        report.setLineWrap(true);
        report.setWrapStyleWord(true);
        report.getAccessibleContext().setAccessibleName("索引检查结果");
        dialog.add(scroll(report));
        JPanel bottom = pane(0, 9);
        JPanel row = row(5);
        row.add(duplicates = new Btn("检查重复内容", 1, () -> inspectIndex(true)));
        row.add(repair = new Btn("修复索引", 1, this::repairIndex));
        row.add(clean = new Btn("清理残留", 0, this::cleanIndex));
        row.add(suggest = new Btn("排除建议", 1, this::suggestions));
        repair.setVisible(editor == null);
        clean.setVisible(editor == null);
        duplicates.setVisible(editor == null);
        JPanel actions = pane(6, 0);
        actions.add(row);
        actions.add(close = new Btn("关闭", 2, dialog::dispose), "East");
        bottom.add(label("查重不会删除原文件。排除类型只会改变下次更新的索引范围。", 12, false, hint), "North");
        bottom.add(actions);
        dialog.add(bottom, "South");
    }

    private void buttons(boolean enabled) {
        duplicates.setEnabled(enabled);
        repair.setEnabled(enabled && state != null && state.issues > 0);
        clean.setEnabled(enabled && state != null && state.cleanable > 0);
        suggest.setEnabled(enabled && state != null && !state.suggestions.isEmpty());
        close.setText(enabled ? "关闭" : "取消");
    }

    private void inspectIndex(boolean content) {
        buttons(false);
        summary.setText(content ? "正在核对可能重复的文件，关闭即可取消…" : "正在检查索引完整性与文件类型…");
        worker.execute(() -> {
            try {
                IndexMaintenance.Report verified = IndexMaintenance.inspect(content, cancelled::get);
                SwingUtilities.invokeLater(() -> {
                    if (cancelled.get()) return;
                    state = verified;
                    summary.setText(verified.summary);
                    summary.setToolTipText(" " + verified.summary);
                    report.setText(verified.details);
                    report.setCaretPosition(0);
                    buttons(true);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    if (cancelled.get()) return;
                    summary.setText("检查未完成，请确认目录可访问后重试。");
                    buttons(true);
                });
            }
        });
    }

    private void repairIndex() {
        if (state == null || state.issues == 0 || busy) return;
        if (JOptionPane.showConfirmDialog(dialog,
                "重新核对异常索引？损坏的索引会保留以便恢复，修复可能暂时增加磁盘占用。\n不会删除或改写原文档。",
                "修复索引", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        dialog.dispose();
        refresh(false, false, true);
    }

    private void cleanIndex() {
        if (state == null || state.cleanable == 0 || busy) return;
        if (JOptionPane.showConfirmDialog(dialog, "将重新检查并清理 " + state.cleanable +
                " 项已失效的本程序残留。\n不会清理原始工作文件或其他资料库。是否继续？",
                "清理索引残留", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        IndexMaintenance.Report snapshot = state;
        buttons(false);
        close.setText("关闭");
        summary.setText("正在核对文件状态…");
        worker.execute(() -> {
            try {
                int removed = IndexMaintenance.clean(snapshot);
                indexSize = LibraryStatus.used();
                SwingUtilities.invokeLater(() -> {
                    stats();
                    if (cancelled.get()) return;
                    state = null;
                    summary.setText("已清理 " + removed + " 项。重新打开体检可查看最新状态。");
                    report.setText("当前资料库存储占用    " + LibraryStatus.size(indexSize));
                    buttons(true);
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    if (!cancelled.get()) {
                        summary.setText("未能完成清理，请重新检查。");
                        buttons(true);
                    }
                });
            }
        });
    }

    private void suggestions() {
        if (state == null || state.suggestions.isEmpty()) return;
        JDialog d = QueryPanel.dialog(dialog, "排除建议", 540, 410);
        d.add(QueryPanel.heading("选择要排除的类型", "仅将勾选的规则加入草稿。不会删除原文件。"), "North");
        JPanel pane = DeskSettings.stack();
        List<JCheckBox> boxes = new ArrayList<>();
        for (String pattern : state.suggestions) {
            JCheckBox c = new JCheckBox(pattern);
            c.setFont(font(14, false));
            c.setOpaque(false);
            c.setForeground(ink);
            boxes.add(c);
            DeskSettings.put(pane, c, 30);
        }
        d.add(scroll(pane));
        JPanel actions = row(8);
        actions.add(new Btn("取消", 0, d::dispose));
        actions.add(new Btn("添加到排除规则", 2, () -> {
            List<String> rules = new ArrayList<>();
            for (JCheckBox box : boxes) if (box.isSelected()) rules.add(box.getText());
            if (rules.isEmpty()) return;
            d.dispose();
            dialog.dispose();
            try {
                DeskSettings target = editor == null ? new DeskSettings() : editor;
                target.tab(0);
                target.appendRules(String.join(",", rules));
                if (editor == null) QueryPanel.present(target.box);
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(frame, "未能打开设置，排除规则未保存。");
            }
        }));
        d.add(actions, "South");
        QueryPanel.present(d);
    }

    static String pages() {
        final String[] chosen = {null};
        QueryPanel.present(pageEditor(chosen));
        return chosen[0];
    }

    static JDialog pageEditor(String[] chosen) {
        JDialog d = QueryPanel.dialog(frame, "PDF 文字识别", 552, 291);
        d.add(QueryPanel.heading("选择识别页码", "立即识别最多 10 页。已识别的其他页会保留。"), "North");
        JTextField value = QueryPanel.field("", "例 2, 4-6");
        JPanel input = pane(0, 7);
        input.add(value, "North");
        JLabel note = label("可输入 2, 4-6，留空按设置处理前 " + cfg.pages + " 页。", 13, false, hint);
        input.add(note);
        d.add(input);
        JPanel actions = row(8);
        actions.add(new Btn("取消", 0, d::dispose));
        Hit target = selected;
        if (OcrBackground.enabled() && target != null && target.path != null && OcrPages.pdf(new File(target.path))) {
            Btn background = new Btn("后台前 " + cfg.ocrIdlePages + " 页", 1, () -> {
                if (!value.getText().trim().isEmpty()) {
                    note.setText("后台按设置从第 1 页开始。请清空页码或使用“开始识别”。");
                    value.selectAll();
                    value.requestFocusInWindow();
                    return;
                }
                d.dispose();
                Config current = cfg;
                worker.execute(() -> {
                    if (cfg != current) return;
                    String message;
                    try {
                        OcrBackground.promote(new File(target.path));
                        indexSize = LibraryStatus.used();
                        message = OcrBackground.snapshot().paused ? "已排至首位，请在后台识别队列恢复任务。"
                                : "已排至首位，电脑空闲后将跳过已识别的页面。";
                    } catch (IOException failed) {
                        message = failed.getMessage() == null ? "无法加入后台队列。" : failed.getMessage();
                    }
                    String result = message;
                    SwingUtilities.invokeLater(() -> {
                        if (cfg == current && target == selected && !busy) {
                            meta.setText(result);
                            stats();
                        }
                    });
                });
            });
            background.setToolTipText("按已保存的后台页数优先处理，仅补充未识别的页面。");
            actions.add(background);
        }
        Btn run = new Btn("开始识别", 2, () -> {
            String request = value.getText().trim();
            try {
                OcrPages.parse(new File("document.pdf"), request, cfg.pages);
                chosen[0] = request;
                d.dispose();
            } catch (IOException invalid) {
                note.setText(invalid.getMessage());
                note.setForeground(c(0xBE3728, 0xFFA491));
                value.selectAll();
                value.requestFocusInWindow();
            }
        });
        actions.add(run);
        d.add(actions, "South");
        d.getRootPane().setDefaultButton(run);
        return d;
    }

    static void failures(DeskSettings owner) {
        if (!busy) new Failures(owner).show();
    }

    private static final class Failures {
        final DeskSettings owner;
        final String language = cfg.language;
        final String mode = OcrLanguages.label(language);
        final JDialog box;
        final JList<OcrFailure> items = new JList<>();
        final JLabel message = label("正在读取本地记录…", 13, false, hint);
        final Btn retry, clear, close;
        boolean running;

        Failures(DeskSettings owner) {
            this.owner = owner;
            box = QueryPanel.dialog(owner.box, "OCR 失败记录", 706, 464);
            box.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            box.addWindowListener(new WindowAdapter() {
                @Override public void windowClosing(WindowEvent e) { leave(); }
            });
            bind((JComponent)box.getContentPane(), "ESCAPE", this::leave);
            box.add(QueryPanel.heading("OCR 失败记录  ·  " + mode, "仅显示已保存模式的记录。重试时沿用原页码。"), "North");
            items.setBackground(paper);
            items.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            items.setFixedCellHeight(64 + 2 * Math.max(0, cfg.scale));
            items.setCellRenderer((list, f, n, selected, focused) -> {
                JPanel row = pane(0, 4);
                row.setBorder(new EmptyBorder(9, 12, 9, 12));
                row.setOpaque(true);
                row.setBackground(selected ? tint : paper);
                JLabel name = label(f.file.getName(), 14, true, selected ? blue : ink);
                name.setToolTipText(htmlSafe(f.file.getPath()));
                row.add(name, "North");
                String pages = f.pages == null || f.pages.isEmpty() ? "" : "    页码 " + f.pages;
                row.add(label(String.format("%1$tF %1$tR", new java.util.Date(f.time))
                        + pages + "    " + f.reason, 12, false, hint));
                return row;
            });
            items.getAccessibleContext().setAccessibleName("可重新识别的文件");
            box.add(scroll(items));
            JPanel footer = pane(0, 10);
            footer.add(message, "North");
            JPanel buttons = row(5);
            buttons.add(retry = new Btn("重试所选", 2, this::retry));
            buttons.add(clear = new Btn("清空当前模式", 0, this::clear));
            footer.add(buttons);
            footer.add(close = new Btn("关闭", 1, this::leave), "East");
            box.add(footer, "South");
            enable(false);
        }

        void enable(boolean on) {
            retry.setEnabled(on && cfg.ocr);
            clear.setEnabled(on);
            items.setEnabled(on);
        }

        void leave() {
            if (running) {
                stop = true;
                message.setText("已请求停止，正在等待识别结束…");
            } else box.dispose();
        }

        void show() {
            worker.execute(() -> load(""));
            QueryPanel.present(box);
        }

        void load(String status) {
            try {
                List<OcrFailure> rows = ocrFailures();
                SwingUtilities.invokeLater(() -> {
                    items.setListData(rows.toArray(new OcrFailure[0]));
                    if (!rows.isEmpty()) items.setSelectedIndex(0);
                    String text = !cfg.ocr ? "请先启用并保存离线 OCR 设置。" : rows.isEmpty()
                            ? "当前模式没有可重试的记录。" : "共 " + rows.size() + " 条失败记录。";
                    message.setText(status.isEmpty() ? text : status + "    " + text);
                    enable(!rows.isEmpty());
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> message.setText("未能读取失败记录。"));
            }
        }

        void clear() {
            if (busy || running || JOptionPane.showConfirmDialog(box, "清空“" + mode + "”的全部失败记录？\n其他模式的记录、已识别文字和原文档会保留。",
                    "清空失败记录", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
            enable(false);
            stop = space = false;
            worker.execute(() -> {
                try {
                    OcrFailure.clearCurrent(language);
                    load("已清空当前模式。");
                    SwingUtilities.invokeLater(() -> { if (owner.box.isDisplayable()) owner.loadUsage(); });
                }
                catch (Exception e) { load("清空未完成。"); }
            });
        }

        void retry() {
            OcrFailure item = items.getSelectedValue();
            if (item == null || busy || running || !cfg.ocr) return;
            running = true;
            enable(false);
            close.setText("停止");
            message.setText("正在识别所选文件…");
            begin("正在重试 OCR");
            worker.execute(() -> {
                String result;
                try {
                    String text = retryOcr(item);
                    result = text.isEmpty() ? "未识别到文字。" : "已重新识别。";
                } catch (Exception e) { result = stop ? "重试已停止。" : "重试未完成，请核对文件和语言设置。"; }
                String outcome = result;
                indexSize = LibraryStatus.used();
                SwingUtilities.invokeLater(() -> {
                    running = false;
                    close.setText("关闭");
                    done(outcome);
                    owner.loadUsage();
                });
                load(outcome);
            });
        }
    }
}
