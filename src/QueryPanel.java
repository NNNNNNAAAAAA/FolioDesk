// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Small, keyboard-accessible dialogs using the current search window theme. */
final class QueryPanel extends DeskUI {
    static JDialog dialog(Window owner, String name, int width, int height) {
        JDialog d = new JDialog(owner, name + "  ·  FolioDesk", Dialog.ModalityType.APPLICATION_MODAL);
        d.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel canvas = pane(0, 15);
        canvas.setOpaque(true);
        canvas.setBackground(bg);
        canvas.setBorder(new EmptyBorder(20, 22, 18, 22));
        d.setContentPane(canvas);
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        d.setSize(Math.min(width, screen.width - 24), Math.min(height, screen.height - 24));
        d.setMinimumSize(new Dimension(Math.min(500, d.getWidth()), Math.min(280, d.getHeight())));
        d.setLocationRelativeTo(owner);
        bind(canvas, "ESCAPE", d::dispose);
        return d;
    }

    static void present(JDialog dialog) {
        boolean outer = settings;
        settings = true;
        try { dialog.setVisible(true); }
        finally { settings = outer; }
    }

    static JPanel heading(String name, String help) {
        JPanel p = pane(0, 5);
        p.add(label(name, 19, true, ink), "North");
        JLabel description = label(help, 12, false, hint);
        description.setToolTipText(" " + help);
        p.add(description);
        return p;
    }

    static JTextField field(String initial, String description) {
        JTextField f = DeskSettings.field(initial);
        f.getAccessibleContext().setAccessibleName(description);
        f.setToolTipText(description);
        f.setBackground(paper);
        return f;
    }

    private static JPanel inputRow(String name, JComponent editor) {
        JPanel group = pane(8, 0);
        JLabel text = label(name, 13, true, ink);
        text.setPreferredSize(new Dimension(98, 34));
        text.setLabelFor(editor);
        group.add(text, "West");
        group.add(editor);
        return group;
    }

    static void filters() {
        if (!settings) present(filterEditor());
    }

    static JDialog filterEditor() {
        QueryFilters initial = advancedFilters;
        JDialog d = dialog(frame, "组合筛选", 600, 493);
        boolean syntax = searchMode == Config.ADVANCED;
        d.add(heading("组合筛选", syntax ? "高级语法使用自己的表达式。可在下方筛选文件。"
                : "所有条件同时生效。留空表示不限，大小按 MiB 计算。"), "North");
        JTextField path = field(initial.path, "完整路径包含的文字，例如 项目资料");
        JTextField extensions = field(initial.extensions, "用逗号分隔扩展名，例如 pdf, xlsx");
        JTextField minimum = field(initial.minimum, "最小文件大小，单位 MiB，可填小数");
        JTextField maximum = field(initial.maximum, "最大文件大小，单位 MiB，可填小数");
        JTextField exclude = field(initial.exclude, "排除任意一个词。多个词用空格分隔，短语用英文双引号。");
        DeskSettings.Toggle sensitive = new DeskSettings.Toggle(initial.sensitive);
        DeskSettings.Toggle words = new DeskSettings.Toggle(initial.words);
        sensitive.getAccessibleContext().setAccessibleName("区分大小写");
        words.getAccessibleContext().setAccessibleName("整词匹配");
        words.setToolTipText("只匹配完整的英文和数字单词，汉字按字匹配");
        for (JComponent c : new JComponent[]{sensitive, words, exclude}) c.setEnabled(!syntax);
        JPanel form = new JPanel(new GridLayout(5, 1, 0, 9));
        form.setOpaque(false);
        form.add(inputRow("路径包含", path));
        JPanel fileTypes = pane(6, 0);
        fileTypes.add(extensions);
        if (cfg != null && cfg.archives) {
            Btn archives = new Btn("压缩包", 0, () -> extensions.setText("zip, rar, 7z"));
            archives.setToolTipText("筛选 ZIP、RAR 和 7z 压缩包");
            fileTypes.add(archives, "East");
        }
        form.add(inputRow("扩展名", fileTypes));
        JPanel sizes = new JPanel(new GridLayout(1, 2, 14, 0));
        sizes.setOpaque(false);
        sizes.add(inputRow("最小 MiB", minimum));
        sizes.add(inputRow("最大 MiB", maximum));
        form.add(sizes);
        form.add(inputRow("排除词", exclude));
        JPanel switches = row(9);
        switches.add(sensitive);
        switches.add(label("区分大小写", 13, false, ink));
        switches.add(Box.createHorizontalStrut(18));
        switches.add(words);
        switches.add(label("整词匹配", 13, false, ink));
        form.add(switches);
        d.add(form);
        JPanel bottom = pane(0, 9);
        JLabel feedback = label("扩展名可填 pdf, xlsx。排除词用空格分隔，短语可加双引号。", 12, false, hint);
        bottom.add(feedback, "North");
        JPanel buttons = pane(8, 0);
        Btn clear = new Btn("重置", 0, () -> {
            for (JTextField f : new JTextField[]{path, extensions, minimum, maximum, exclude}) f.setText("");
            words.setSelected(false);
            sensitive.setSelected(false);
            feedback.setText("点击应用使更改生效。");
        });
        buttons.add(clear, "West");
        JPanel actions = row(5);
        actions.add(new Btn("取消", 0, d::dispose));
        Btn apply = new Btn("  应用  ", 2, () -> {
            try {
                QueryFilters next = new QueryFilters(path.getText(), extensions.getText(), minimum.getText(),
                        maximum.getText(), exclude.getText(), sensitive.isSelected(), words.isSelected());
                advancedFilters = syntax ? next.fileRulesOnly() : next;
                d.dispose();
                applyScope();
            } catch (IllegalArgumentException ex) {
                feedback.setForeground(c(0xBE3728, 0xFFA491));
                feedback.setText(ex.getMessage());
            }
        });
        actions.add(apply);
        buttons.add(actions, "East");
        bottom.add(buttons);
        d.add(bottom, "South");
        d.getRootPane().setDefaultButton(apply);
        return d;
    }

    static void remember(String text, int mode) {
        if (!cfg.rememberQueries) return;
        worker.execute(() -> {
            if (!cfg.rememberQueries) return;
            try { new QueryShelf(false).put(new QueryShelf.Entry(text, mode)); }
            catch (Exception ex) {
                SwingUtilities.invokeLater(() -> feedback("未能记录本次查询，搜索结果不受影响。"));
            }
        });
    }

    static void feedback(String message) {
        detail.setText(message);
        detail.setToolTipText(" " + message);
        detail.setVisible(true);
    }

    static void bookmark() {
        if (settings) return;
        String text = input.getText().trim();
        if (text.isEmpty()) { library(false); return; }
        final int mode = searchMode;
        worker.execute(() -> {
            try {
                new QueryShelf(true).put(new QueryShelf.Entry(text, mode));
                SwingUtilities.invokeLater(() -> feedback("已收藏搜索词和模式。按 Ctrl + H 查看。"));
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> feedback("未能收藏，请检查搜索词、收藏数量或存储位置。"));
            }
        });
    }

    private final JDialog box;
    private final JList<QueryShelf.Entry> rows = new JList<>();
    private final JLabel message = label("", 12, false, hint);
    private final Btn favorites, history, use, delete, clear;
    private int generation;
    private boolean recent;

    static void library(boolean historyFirst) {
        if (settings) return;
        QueryPanel panel = new QueryPanel();
        panel.load(historyFirst && cfg.rememberQueries, 0);
        present(panel.box);
    }

    private QueryPanel() {
        box = dialog(frame, "收藏与历史", 610, 495);
        JPanel top = pane(0, 12);
        top.add(heading("收藏与历史", "仅保存搜索词与模式。使用时清除本次筛选条件。"), "North");
        JPanel tabs = row(5);
        tabs.add(favorites = new Btn("收藏", 1, () -> load(false, 0)));
        tabs.add(history = new Btn("最近搜索", 0, () -> load(true, 0)));
        top.add(tabs);
        if (!input.getText().trim().isEmpty()) top.add(new Btn("收藏当前查询", 1, () -> load(false, 3)), "East");
        box.add(top, "North");
        rows.setBackground(paper);
        rows.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        rows.setFixedCellHeight(42);
        rows.getAccessibleContext().setAccessibleName("本地查询列表");
        rows.setCellRenderer((list, entry, index, active, focus) -> {
            JPanel line = pane(12, 0);
            line.setBorder(new EmptyBorder(6, 12, 6, 12));
            line.setOpaque(true);
            line.setBackground(active ? tint : paper);
            JLabel mode = label(MODES[entry.mode], 12, true, blue);
            mode.setPreferredSize(new Dimension(86, 24));
            line.add(mode, "West");
            JLabel query = label(entry.text, 14, false, ink);
            query.setToolTipText(htmlSafe(entry.text));
            line.add(query);
            return line;
        });
        rows.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                int i = rows.locationToIndex(e.getPoint());
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && i >= 0
                        && rows.getCellBounds(i, i).contains(e.getPoint())) select();
            }
        });
        box.add(scroll(rows));
        JPanel footer = pane(0, 10);
        footer.add(message, "North");
        JPanel left = row(4);
        left.add(delete = new Btn("移除", 0, () -> load(recent, 1)));
        left.add(clear = new Btn("清空历史", 0, () -> {
            if (JOptionPane.showConfirmDialog(box, "清空这台电脑上的最近搜索？收藏会保留。", "清空历史",
                    JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) load(true, 2);
        }));
        JPanel right = row(4);
        right.add(new Btn("关闭", 0, box::dispose));
        right.add(use = new Btn("使用搜索", 2, this::select));
        footer.add(left, "West");
        footer.add(right, "East");
        box.add(footer, "South");
        box.getRootPane().setDefaultButton(use);
    }

    private void select() {
        QueryShelf.Entry entry = rows.getSelectedValue();
        if (entry == null || !use.isEnabled()) return;
        box.dispose();
        resetFilters();
        input.setText(entry.text);
        if (searchMode != entry.mode) modePicker.setSelectedIndex(entry.mode);
        else submit();
    }

    // Worker queue serializes changes. Never send a query or a path to a log.
    private void load(boolean recent, int action) {
        int token = ++generation;
        QueryShelf.Entry entry = rows.getSelectedValue();
        QueryShelf shelf = new QueryShelf(!recent);
        String current = input.getText().trim();
        int mode = searchMode;
        this.recent = recent;
        favorites.mode = recent ? 0 : 1;
        history.mode = recent ? 1 : 0;
        favorites.repaint();
        history.repaint();
        use.setEnabled(false);
        delete.setEnabled(false);
        clear.setVisible(recent);
        clear.setEnabled(false);
        rows.setListData(new QueryShelf.Entry[0]);
        message.setText("正在读取本地列表…");
        worker.execute(() -> {
            try {
                if (action == 1 && entry != null) shelf.remove(entry);
                if (action == 2) shelf.clear();
                if (action == 3) shelf.put(new QueryShelf.Entry(current, mode));
                List<QueryShelf.Entry> list = shelf.read();
                SwingUtilities.invokeLater(() -> {
                    if (generation != token) return;
                    boolean enabled = !recent || cfg.rememberQueries;
                    if (enabled) rows.setListData(list.toArray(new QueryShelf.Entry[0]));
                    if (enabled && !list.isEmpty()) rows.setSelectedIndex(0);
                    message.setText(!enabled ? "历史记录已关闭。可在设置中心的“搜索与打开”中开启。"
                            : list.isEmpty() ? (recent ? "暂无历史记录。" : "按 Ctrl + D 收藏当前搜索词。")
                            : list.size() + " 项    ·    " + (recent ? "仅保留最近 30 项" : "最多收藏 50 项"));
                    use.setEnabled(enabled && !list.isEmpty());
                    delete.setEnabled(use.isEnabled());
                    clear.setEnabled(recent && !list.isEmpty());
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    if (generation == token) {
                        message.setText("未能更新查询列表。请检查内容、收藏数量和存储位置。");
                        clear.setEnabled(recent);
                    }
                });
            }
        });
    }
}
