// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.util.*;
import java.util.List;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;

/** Modal settings editor. Changes are checked before saving or restarting the JVM. */
public class DeskSettings extends DeskUI {
    static final String[] tabs = {"目录与规则", "自动更新", "存储与资源", "搜索与打开", "文字识别", "外观与布局", "快捷键与后台"};
    static final String[] desc = {"选择要检索的本地目录，并缩小文件范围。", "分别设置软件版本和资料索引的更新方式。", "为当前资料库设置空间保护，限制 Java 堆内存。", "选择默认搜索模式、中文分词器和 PDF 阅读器。", "使用本机 Windows OCR，图片和文字留在本机。", "调整搜索窗口的主题、文字和预览比例。", "管理全局快捷键、登录自启、托盘与空闲内存。"};
    Config draft;
    JDialog box;
    JPanel pages;
    JPanel rail;
    CardLayout cards = new CardLayout();
    Btn[] nav = new Btn[tabs.length];
    JLabel heading;
    JLabel sub;
    JLabel location;
    DefaultListModel<File> folders = new DefaultListModel<>();
    JList<File> listing;
    JTextField include;
    JTextField exclude;
    JComboBox<String> memory;
    JComboBox<String> limit;
    JComboBox<String> reserve;
    JComboBox<String> interval;
    JComboBox<String> analyzer;
    OcrChoice language;
    JComboBox<String> pageCount;
    JComboBox<String> batch;
    JComboBox<String> family;
    JComboBox<String> size;
    JComboBox<String> layout;
    JComboBox<String> preview;
    Toggle programUpdates;
    Toggle quickWindow, smartSearch, instantSearch, compactIndex, adaptiveIndex, useJournal, pruneVersions;
    JComboBox<String> typingDelay, cacheMiB;
    Toggle theme;
    JComboBox<String> searchChoice;
    Toggle watch;
    Toggle pdfJump;
    Toggle rememberQueries;
    Toggle trimIdle;
    JComboBox<String> indexSpeed;
    JLabel editorPath;
    JLabel usedText;
    JLabel[] usage;
    JTextArea activity;
    JLabel pending;
    Btn clearOcr;
    Toggle ocr;
    Toggle autoContinue, hanVariants, idVariants, archives, ocrIdle;
    JComboBox<String> ocrIdlePages;

    static class Section extends Btn {
        int id;

        Section(int i, Runnable run) {
            super(tabs[i], 0, run);
            id = i;
            getAccessibleContext().setAccessibleName(tabs[i]);
        }

        protected void paintComponent(Graphics g) {
            Graphics2D a = (Graphics2D)g.create();
            aa(a);
            int mid = getHeight() / 2;
            boolean on = mode == 1;
            Color fg = on ? blue : ink;
            if (on || getModel().isRollover() || hasFocus()) {
                a.setColor(on ? tint : paper);
                a.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
            }
            a.setFont(font(14, on));
            a.setColor(fg);
            FontMetrics fm = a.getFontMetrics();
            a.drawString(tabs[id], 48, mid + (fm.getAscent() - fm.getDescent()) / 2);
            if (on) {
                a.setColor(blue);
                a.fillRoundRect(0, mid - 10, 3, 20, 3, 3);
            }
            a.translate(16, mid - 10);
            a.setStroke(new BasicStroke(1.7F, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            a.setColor(on ? blue : hint);
            switch (id) {
            case 0:
                a.drawPolyline(new int[]{2, 2, 8, 10, 19, 19, 2}, new int[]{16, 4, 4, 6, 6, 16, 16}, 7);
                a.drawLine(3, 9, 18, 9);
                break;

            case 1:
                a.drawOval(2, 2, 16, 16);
                a.drawLine(10, 5, 10, 10);
                a.drawLine(10, 10, 14, 12);
                break;

            case 2:
                a.drawRoundRect(2, 3, 16, 6, 4, 4);
                a.drawRoundRect(2, 12, 16, 6, 4, 4);
                a.fillOval(5, 5, 2, 2);
                a.fillOval(5, 14, 2, 2);
                break;

            case 3:
                a.drawOval(2, 2, 12, 12);
                a.drawLine(13, 13, 18, 18);
                break;

            case 4:
                for (int x : new int[]{2, 18}) for (int y : new int[]{2, 18}) {
                    a.drawLine(x, y, x + (x == 2 ? 4 : -4), y);
                    a.drawLine(x, y, x, y + (y == 2 ? 4 : -4));
                }
                a.drawLine(5, 10, 15, 10);
                break;

            case 6:
                a.drawRoundRect(1, 4, 18, 12, 3, 3);
                for (int x = 5; x <= 15; x += 5) a.drawLine(x, 8, x, 9);
                a.drawLine(6, 13, 14, 13);
                break;
            case 5:
                a.drawRoundRect(2, 3, 16, 14, 4, 4);
                a.drawLine(9, 4, 9, 16);
                a.drawLine(3, 7, 8, 7);
                break;

            }
            a.dispose();
        }
    }

    static class Toggle extends JToggleButton {

        Toggle(boolean state) {
            setSelected(state);
            setBorder(null);
            setContentAreaFilled(false);
            setPreferredSize(new Dimension(48, 30));
            setCursor(new Cursor(Cursor.HAND_CURSOR));
        }

        protected void paintComponent(Graphics g) {
            Graphics2D a = (Graphics2D)g.create();
            aa(a);
            int y = (getHeight() - 24) / 2;
            if (!isEnabled()) a.setComposite(AlphaComposite.SrcOver.derive(0.38f));
            a.setColor(isSelected() ? c(2644698, 4421352) : hint);
            a.fillRoundRect(2, y, 44, 24, 24, 24);
            a.setColor(Color.WHITE);
            a.fillOval(isSelected() ? 25 : 5, y + 3, 18, 18);
            if (hasFocus()) {
                a.setColor(blue);
                a.drawRoundRect(0, y - 2, 47, 27, 26, 26);
            }
            a.dispose();
        }
    }

    static JComboBox<String> pick(int id, String... names) {
        JComboBox<String> x = new JComboBox<>(names);
        if (names.length > 0) x.setSelectedIndex(Math.max(0, Math.min(names.length - 1, id)));
        x.setFont(font(13, false));
        x.setForeground(ink);
        x.setBackground(bg);
        x.setFocusable(true);
        x.setPreferredSize(new Dimension(185, 36));
        x.setBorder(new EmptyBorder(0, 7, 0, 3));
        x.setUI(new BasicComboBoxUI(){

            protected JButton createArrowButton() {
                JButton a = new JButton(){

                    protected void paintComponent(Graphics g) {
                        Graphics2D b = (Graphics2D)g.create();
                        aa(b);
                        b.setColor(hint);
                        b.setStroke(new BasicStroke(1.7F));
                        int m = getWidth() / 2;
                        int n = getHeight() / 2;
                        b.drawPolyline(new int[]{m - 5, m, m + 5}, new int[]{n - 2, n + 3, n - 2}, 3);
                        b.dispose();
                    }
                };
                a.setBorder(null);
                a.setContentAreaFilled(false);
                return a;
            }

            // The default disabled renderer uses system colors, even on a dark surface.
            public void paintCurrentValue(Graphics g, Rectangle bounds, boolean focus) {
                if (x.isEnabled()) {
                    super.paintCurrentValue(g, bounds, focus);
                    return;
                }
                Object item = x.getSelectedItem();
                if (item == null) return;
                JLabel value = label(item.toString(), 13, false, hint);
                value.setBorder(new EmptyBorder(0, 6, 0, 6));
                currentValuePane.paintComponent(g, value, x, bounds.x, bounds.y, bounds.width, bounds.height, true);
            }

            public void paintCurrentValueBackground(Graphics g, Rectangle bounds, boolean focus) {
                g.setColor(focus ? tint : bg);
                g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
            }
        });
        x.setRenderer((l,v,i,sel,focus)->{
            JLabel r = label(v, 13, false, sel ? blue : ink);
            r.setOpaque(true);
            r.setBackground(sel ? tint : bg);
            r.setBorder(new EmptyBorder(7, 6, 7, 6));
            return r;
        });
        return x;
    }

    static int idx(int v, int... items) {
        for (int i = 0; i < items.length; i++) if (v == items[i]) return i;
        return 0;
    }

    static int num(JComboBox<String> x, int... items) {
        return items[x.getSelectedIndex()];
    }

    static JTextField field(String v) {
        JTextField x = new JTextField(v);
        x.setForeground(ink);
        x.setCaretColor(blue);
        x.setBackground(bg);
        x.setFont(font(13, false));
        x.setBorder(new EmptyBorder(9, 10, 9, 10));
        return x;
    }

    static JPanel stack() {
        JPanel s = new JPanel();
        s.setLayout(new BoxLayout(s, BoxLayout.Y_AXIS));
        s.setOpaque(false);
        return s;
    }

    static void put(JPanel parent, JComponent item, int height) {
        item.setAlignmentX(0);
        item.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
        item.setPreferredSize(new Dimension(200, height));
        parent.add(item);
        parent.add(Box.createVerticalStrut(10));
    }

    static void opt(JPanel page, String name, String hintText, JComponent comp) {
        Card r = new Card(14, paper, edge, 15);
        JPanel line = pane(10, 0);
        JPanel words = pane(0, 5);
        words.add(label(name, 14, true, ink), "North");
        words.add(label(hintText, 12, false, hint));
        line.add(words);
        JPanel choice = new JPanel(new GridBagLayout());
        choice.setOpaque(false);
        comp.getAccessibleContext().setAccessibleName(name);
        comp.setToolTipText(hintText);
        choice.add(comp);
        line.add(choice, "East");
        r.add(line);
        put(page, r, 84);
    }

    static void note(JPanel page, String s) {
        JLabel l = label(s, 12, false, hint);
        l.setToolTipText(" " + s);
        l.setBorder(new EmptyBorder(0, 5, 0, 0));
        put(page, l, 25);
    }

    static void entry(JPanel page, String title, JTextField f) {
        Card block = new Card(14, paper, edge, 13);
        JPanel p = pane(0, 7);
        p.add(label(title, 13, true, ink), "North");
        p.add(f);
        block.add(p);
        put(page, block, 93);
    }

    File choose() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("选择本机文件夹");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        return chooser.showOpenDialog(box) == JFileChooser.APPROVE_OPTION ? chooser.getSelectedFile() : null;
    }

    JPanel directory() {
        JPanel p = stack();
        for (File f : draft.dirs) folders.addElement(f);
        listing = new JList<>(folders);
        listing.setBackground(paper);
        listing.setFixedCellHeight(33);
        listing.setCellRenderer((l,v,i,sel,focus)->{
            JLabel r = label("  " + v.getPath(), 13, false, sel ? blue : ink);
            r.setToolTipText(" " + v);
            r.setOpaque(true);
            r.setBackground(sel ? tint : paper);
            return r;
        });
        listing.setSelectedIndex(0);
        Card group = new Card(14, paper, edge, 13);
        JPanel body = pane(0, 7);
        JPanel line = pane(4, 0);
        line.add(label("索引目录", 14, true, ink));
        JPanel ops = row(5);
        ops.add(new Btn("移出", 0, ()->{
            int i = listing.getSelectedIndex();
            if (i >= 0) folders.remove(i);
        }));
        ops.add(new Btn("＋ 添加目录", 1, ()->{
            File f = choose();
            if (f != null && !folders.contains(f)) {
                folders.addElement(f);
                listing.setSelectedValue(f, true);
            }
        }));
        line.add(ops, "East");
        body.add(line, "North");
        body.add(scroll(listing));
        group.add(body);
        put(p, group, 154);
        entry(p, "只包含这些扩展名    ·    留空包含全部，例  pdf, docx, xlsx", include = field(draft.include));
        entry(p, "排除文件名或目录名    ·    逗号分隔，例  *.tmp, ~ $*, 缓存".replace("~ $", "~$"), exclude = field(draft.exclude));
        JPanel policy = pane(6, 0);
        policy.add(new Btn("查看文件类型统计", 1, this::typeSummary), "West");
        Btn common = new Btn("添加常用规则", 1, () -> appendRules(Config.COMMON_EXCLUDES));
        common.setToolTipText("排除常见依赖目录、缓存和临时文件    " + Config.COMMON_EXCLUDES);
        policy.add(new Btn("查看排除建议", 0, () -> LibraryTools.inspect(this)));
        policy.add(common, "East");
        put(p, policy, 38);
        note(p, "移出只停止检索，保留原文件和已有索引。新增目录保存后需更新索引。");
        opt(p, "压缩包内搜索", "读取 ZIP、RAR 和 7z 中的文档。保存后需更新索引。", archives = new Toggle(draft.archives));
        return p;
    }

    static JPanel formatRow(boolean selected, boolean header, String... columns) {
        JPanel line = new JPanel(new GridLayout(1, columns.length, 6, 0));
        line.setBorder(new EmptyBorder(0, 12, 0, 12));
        line.setBackground(header ? bg : selected ? tint : paper);
        for (int i = 0; i < columns.length; ++i) {
            JLabel text = label(columns[i], header ? 12 : 13, !header && i == 0,
                    header ? hint : selected ? blue : ink);
            text.setHorizontalAlignment(i == 0 ? SwingConstants.LEFT : SwingConstants.RIGHT);
            line.add(text);
        }
        return line;
    }

    void appendRules(String rules) {
        Set<String> items = new LinkedHashSet<>();
        for (String value : exclude.getText().split("[,，;；]"))
            if (!value.trim().isEmpty()) items.add(value.trim());
        for (String rule : rules.split(","))
            if (!rule.isEmpty() && items.stream().noneMatch(rule::equalsIgnoreCase)) items.add(rule);
        exclude.setText(String.join(",", items));
        exclude.setCaretPosition(exclude.getText().length());
    }

    void typeSummary() {
        JDialog dialog = new JDialog(box, "索引中的文件类型", true);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) { cancelled.set(true); }
        });
        JPanel body = pane(0, 12);
        body.setBorder(new EmptyBorder(18, 22, 18, 22));
        body.setBackground(bg);
        body.setOpaque(true);
        JPanel top = pane(0, 6);
        JLabel title = label("正在读取索引记录…", 17, true, ink);
        top.add(title, "North");
        top.add(label("按已生效的索引统计，不含文件名补查和 OCR。原文件大小不等于索引占用。", 12, false, hint));
        body.add(top, "North");
        JList<IndexBreakdown.Row> types = new JList<>();
        types.setBackground(paper);
        types.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        types.setFixedCellHeight(35);
        types.setCellRenderer((list, r, i, selected, focused) -> formatRow(selected, false,
            r.label(), String.format("%,d", r.count), String.format("%,d", r.names), r.sizeText()));
        JPanel table = pane(0, 7);
        table.add(formatRow(false, true, "文件类型", "记录数", "仅文件名", "原文件合计"), "North");
        table.add(scroll(types));
        body.add(table);
        JPanel bottom = pane(0, 10);
        bottom.add(label("添加排除规则后，需保存设置并更新索引。不会删除原文件。", 12, false, hint), "North");
        JPanel buttons = row(8);
        Btn add = new Btn("添加排除规则", 1, () -> {
            IndexBreakdown.Row r = types.getSelectedValue();
            if (r != null && !r.rule().isEmpty()) {
                appendRules(r.rule());
                dialog.dispose();
                exclude.requestFocusInWindow();
            }
        });
        add.setEnabled(false);
        types.addListSelectionListener(event -> {
            IndexBreakdown.Row r = types.getSelectedValue();
            String rule = r == null ? "" : r.rule();
            add.setEnabled(!rule.isEmpty());
            add.setText(rule.isEmpty() ? "添加排除规则" : "排除 " + rule);
        });
        buttons.add(new Btn("关闭", 0, dialog::dispose));
        buttons.add(add);
        bottom.add(buttons, "East");
        body.add(bottom, "South");
        dialog.setContentPane(body);
        dialog.getRootPane().registerKeyboardAction(e -> dialog.dispose(),
                KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.setSize(Math.min(700, box.getWidth() - 12), Math.min(540, box.getHeight() - 12));
        dialog.setLocationRelativeTo(box);
        worker.execute(() -> {
            try {
                java.util.List<IndexBreakdown.Row> rows = IndexBreakdown.scan(stale, cancelled::get);
                SwingUtilities.invokeLater(() -> {
                    if (cancelled.get()) return;
                    types.setListData(rows.toArray(new IndexBreakdown.Row[0]));
                    int n = rows.stream().mapToInt(r -> r.count).sum();
                    title.setText(n == 0 ? "暂无可统计的记录，请先更新索引" :
                            String.format("%,d 条索引记录    ·    %,d 组文件类型", n, rows.size()));
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    if (!cancelled.get()) title.setText("未能读取索引，请检查目录后重试");
                });
            }
        });
        dialog.setVisible(true);
        cancelled.set(true);
    }

    Toggle wakeEnabled;
    Toggle closeToTray;
    Toggle startHidden, runAtLogin, loginDelay, backgroundTrim;
    JLabel loginStatus;
    int loginState = StartupRegistration.ERROR;
    boolean loginRead;
    JComboBox<String> wakeKey;
    JLabel comboPreview;
    final Btn[] modifiers = new Btn[4];
    final int[] flags = {8, 2, 1, 4};
    int wakeMods;

    void renderCombo() {
        for (int i = 0; i < flags.length; i++) {
            modifiers[i].mode = (wakeMods & flags[i]) != 0 ? 2 : 0;
            modifiers[i].repaint();
        }
        comboPreview.setText(WindowsHotkey.label(wakeMods, (String)wakeKey.getSelectedItem()));
    }

    void showLoginState(int state) {
        loginState = state;
        boolean known = StartupRegistration.known(state);
        runAtLogin.setSelected(state == StartupRegistration.ON || state == StartupRegistration.DELAYED);
        loginDelay.setSelected(state == StartupRegistration.DELAYED);
        runAtLogin.setEnabled(known);
        loginDelay.setEnabled(known && runAtLogin.isSelected());
        String text = known ? "仅当前 Windows 用户。移动便携目录前请先关闭自启。"
                : state == StartupRegistration.FOREIGN ? "同名启动项不属于此安装，已保留原项。"
                : "启动项不可用。请使用 Windows 便携版并检查用户权限。";
        loginStatus.setText(text);
        loginStatus.setToolTipText(text);
    }

    void readLoginState() {
        if (loginRead) return;
        loginRead = true;
        if (!PortableUpdates.available()) { showLoginState(StartupRegistration.ERROR); return; }
        new SwingWorker<Integer, Void>() {
            protected Integer doInBackground() { return StartupRegistration.read(); }
            protected void done() {
                if (!box.isDisplayable()) return;
                try { showLoginState(get()); }
                catch (Exception unavailable) { showLoginState(StartupRegistration.ERROR); }
            }
        }.execute();
    }

    StartupRegistration.Change loginChange() {
        return StartupRegistration.change(loginState, runAtLogin.isSelected(), loginDelay.isSelected());
    }

    void startupOptions(JPanel page) {
        runAtLogin = new Toggle(false);
        loginDelay = new Toggle(false);
        runAtLogin.setEnabled(false);
        loginDelay.setEnabled(false);
        runAtLogin.addItemListener(e -> loginDelay.setEnabled(runAtLogin.isEnabled() && runAtLogin.isSelected()));
        opt(page, "开机自启", "登录 Windows 后自动运行 FolioDesk，保存设置后生效。", runAtLogin);
        loginStatus = label("正在核对当前用户的启动项…", 12, false, hint);
        loginStatus.setBorder(new EmptyBorder(0, 5, 0, 0));
        put(page, loginStatus, 25);
        opt(page, "登录后延迟 30 秒启动", "只延迟自动启动。手动打开仍立即响应。", loginDelay);
        opt(page, "启动后隐藏到托盘", "首次启动时不弹出主窗口，双击启动器可唤醒。", startHidden = new Toggle(draft.startHidden));
    }

    JPanel hotkeys() {
        JPanel page = stack();
        startupOptions(page);
        opt(page, "关闭窗口时收起到托盘", "点 × 或按 Esc 后继续运行，可从托盘菜单退出。", closeToTray = new Toggle(draft.closeToTray));
        backgroundTrim = new Toggle(draft.trimIdle);
        backgroundTrim.setModel(trimIdle.getModel());
        opt(page, "空闲时释放内存", "后台空闲 5 分钟后释放预览和大型结果。保留索引。", backgroundTrim);
        opt(page, "全局搜索快捷键", "在其他应用中按下组合键，唤醒并选中搜索框。", wakeEnabled = new Toggle(draft.wakeEnabled));
        Card card = new Card(14, paper, edge, 16);
        JPanel body = pane(0, 12);
        JPanel titleBar = pane(8, 0);
        titleBar.add(label("选择组合键", 14, true, ink));
        comboPreview = label("", 14, true, blue);
        titleBar.add(comboPreview, "East");
        body.add(titleBar, "North");
        String[] parts = {"Win", "Ctrl", "Alt", "Shift"};
        JPanel line = row(6);
        wakeMods = draft.wakeMods;
        for (int i = 0; i < flags.length; i++) {
            final int bit = flags[i];
            modifiers[i] = new Btn(parts[i], 0, () -> {
                wakeMods ^= bit;
                renderCombo();
            });
            line.add(modifiers[i]);
        }
        line.add(label("  +  ", 15, true, hint));
        java.util.List<String> values = new ArrayList<>();
        for (char c : "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray()) values.add(String.valueOf(c));
        values.add("Space");
        for (int k = 1; k <= 11; k++) values.add("F" + k);
        wakeKey = pick(values.indexOf(draft.wakeKey), values.toArray(new String[0]));
        wakeKey.setPreferredSize(new Dimension(100, 38));
        wakeKey.setMaximumRowCount(10);
        wakeKey.addActionListener(e -> renderCombo());
        line.add(wakeKey);
        renderCombo();
        body.add(line);
        body.add(label("蓝色按键已选中。保存时检查占用，冲突时原快捷键继续生效。", 12, false, hint), "South");
        card.add(body);
        put(page, card, 148);
        opt(page, "快捷键打开快速浮窗", "关闭时唤醒主窗口。窗口内按 Ctrl + Shift + Q 也能打开浮窗。", quickWindow = new Toggle(draft.quickWindow));
        opt(page, "网页与局域网搜索", "默认关闭。仅共享已保存的一个索引目录。", new Btn("管理共享", 1, () -> SharePanel.show(box)));
        if (PortableUpdates.available())
            opt(page, "资源管理器目录菜单", "仅当前用户，按需启用或移除。只搜索已配置的目录。", new Btn("管理右键菜单", 1, () -> FolderRequests.menu(box)));
        note(page, "部分 Win 组合键由系统保留，可改选其他组合。Ctrl + K 始终用于窗口内搜索。");
        note(page, "完全退出后快捷键失效。系统禁用的自启项需在 Windows 启动应用中恢复。");
        return page;
    }

    JPanel schedulePage() {
        JPanel p = stack();
        if (PortableUpdates.available()) {
            opt(p, "应用自动更新", "每日检查 GitHub 正式版，验证后下次启动生效。", programUpdates = new Toggle(draft.programUpdates));
            opt(p, "FolioDesk   " + PortableUpdates.version(), "软件更新与下方的文件索引更新相互独立。", new Btn("检查应用更新", 1, () -> PortableUpdates.check(false)));
            opt(p, "自动整理旧版本", "保留当前和上一版。跳过无法核对或已修改的文件夹。", pruneVersions = new Toggle(draft.pruneVersions));
        }
        note(p, scheduleDetail());
        opt(p, "定时增量更新", "从上次成功核对开始计时，错过后空闲时补一次。", interval = pick(idx(draft.interval, 0, 15, 30, 60, 180, 360, 1440), "关闭定时", "每 15 分钟", "每 30 分钟", "每小时", "每 3 小时", "每 6 小时", "每 24 小时"));
        opt(p, "目录变化后更新", "少量变动稳定 4 秒后核对，两轮至少间隔 15 秒。", watch = new Toggle(draft.watch));
        opt(p, "读取 NTFS 变更日志", "自动更新时尝试使用 USN。不可用时正常核对目录。", useJournal = new Toggle(draft.useJournal));
        opt(p, "系统忙时降速", "索引期间根据系统负载让出处理时间。", adaptiveIndex = new Toggle(draft.adaptiveIndex));
        note(p, "监控会补查退出期间的改动。临时失败会延迟重试，手动停止或空间不足时暂停。");
        note(p, "批量变动会延后合并。目录改名、离线或事件丢失时重新检查所选目录。");
        note(p, "更新时可在主窗口请求停止。正在解析的文件可能需要一些时间才能结束。");
        return p;
    }

    void showStore() {
        location.setText(draft.store.toString());
        location.setToolTipText(" " + draft.store);
    }

    JPanel resources() {
        JPanel p = stack();
        Card group = new Card(14, paper, edge, 13);
        JPanel body = pane(0, 5);
        JPanel line = pane(5, 0);
        JPanel ops = row(4);
        line.add(label("索引存储位置", 14, true, ink));
        ops.add(new Btn("默认位置", 0, ()->{
            draft.store = home;
            showStore();
        }));
        ops.add(new Btn("选择位置", 1, ()->{
            File f = choose();
            if (f != null) {
                draft.store = f.equals(home) || f.getName().equals("FolioDesk-Index") ? f : new File(f, "FolioDesk-Index");
                showStore();
            }
        }));
        line.add(ops, "East");
        body.add(line, "North");
        location = label("", 12, false, hint);
        showStore();
        body.add(location);
        group.add(body);
        put(p, group, 94);
        Card details = new Card(14, paper, edge, 14);
        JPanel metrics = new JPanel(new GridLayout(2, 3, 10, 10));
        metrics.setOpaque(false);
        usage = new JLabel[6];
        String[] parts = {"索引", "OCR 缓存", "临时文件", "设置与其他", "合计", "最少可用空间"};
        for (int i = 0; i < parts.length; i++) {
            JPanel cell = pane(0, 3);
            cell.add(label(parts[i], 12, false, hint), "North");
            cell.add(usage[i] = label("…", 15, true, i == 4 ? blue : ink));
            metrics.add(cell);
        }
        details.add(metrics);
        put(p, details, 131);
        note(p, "统计当前生效的存储位置，含两种分词库。切换位置后原库保留。");
        opt(p, "资源监控", "查看索引增长、缓存复用、系统负载与任务时长。", new Btn("打开面板", 1, () -> {
            ResourcePanel.show(box);
            if (box.isDisplayable()) loadUsage();
        }));
        opt(p, "压缩索引正文", "只影响后续写入，不会自动重建现有索引。", compactIndex = new Toggle(draft.compactIndex));
        opt(p, "正文复用缓存", "相同文件可复用提取结果。关闭时保留已有缓存。", cacheMiB = pick(idx(draft.cacheMiB, 0, 8, 16, 32, 64, 128, 256),
                "关闭", "8 MiB", "16 MiB", "32 MiB", "64 MiB", "128 MiB", "256 MiB"));
        note(p, "缓存含本机压缩正文，调小上限会淘汰较旧内容，也可在资源监控中清空。");
        opt(p, "Java 堆上限", "不含系统、渲染和独立 OCR 进程的内存。", memory = pick(idx(draft.memory, 768, 1024, 1400, 1792, 2048, 3072), "768 MB", "1,024 MB", "1,400 MB", "1,792 MB", "2,048 MB", "3,072 MB"));
        opt(p, "索引空间保护", "包含所选位置下的分词库、缓存和临时文件。", limit = pick(idx(draft.limit, 256, 512, 1024, 2048, 4096, 8192), "256 MiB", "512 MiB", "1 GiB", "2 GiB", "4 GiB", "8 GiB"));
        opt(p, "磁盘保留空间", "低于此值时请求停止写入，可能短时超出。", reserve = pick(idx(draft.reserve, 2, 5, 10, 12, 20, 30), "2 GiB", "5 GiB", "10 GiB", "12 GiB", "20 GiB", "30 GiB"));
        opt(p, "索引任务速度", "按处理进度让出 CPU 并限制部分读取，不是硬性上限。", indexSpeed = pick(draft.indexSpeed, "节能", "均衡", "全速"));
        opt(p, "后台释放内存", "隐藏或最小化 5 分钟后释放较大的结果，唤醒时按需恢复。", trimIdle = new Toggle(draft.trimIdle));
        note(p, "从主窗口打开“索引体检”，可查看健康状态、清理可确认的残留或检查重复内容。");
        pending = label("", 13, true, blue);
        put(p, pending, 28);
        activity = new JTextArea();
        activity.setBackground(paper);
        activity.setForeground(ink);
        activity.setFont(font(12, false));
        activity.setLineWrap(true);
        activity.setEditable(false);
        activity.setBorder(new EmptyBorder(10, 12, 10, 12));
        put(p, scroll(activity), 159);
        note(p, "仅保留最近 24 次更新摘要，不记录搜索词和文件名。");
        return p;
    }

    void loadUsage() {
        worker.execute(() -> {
            LibraryStatus.Usage u = new LibraryStatus.Usage();
            boolean stopped = LibraryStatus.interrupted();
            boolean canClear = new File(base, "ocr.gz").isFile() || new File(base, "ocr-failures.dat").isFile()
                || new File(base, "ocr-queue.dat").isFile();
            SwingUtilities.invokeLater(() -> {
                if (!box.isDisplayable()) return;
                long[] values = {u.indexes, u.ocr, u.temp, u.other, u.total, u.free};
                for (int i = 0; i < values.length; i++) usage[i].setText(LibraryStatus.size(values[i]));
                indexSize = u.total;
                usedText.setText("  " + LibraryStatus.size(u.total));
                pending.setText(stopped ? "上次更新意外中断，请重新更新索引" : "最近的索引更新");
                activity.setText(u.log.isEmpty() ? "还没有更新记录" : String.join("\n\n", u.log).replace('\t', '\n'));
                activity.setCaretPosition(0);
                clearOcr.setEnabled(canClear);
                rail.repaint();
            });
        });
    }

    void chooseEditor() {
        JFileChooser picker = new JFileChooser();
        picker.setDialogTitle("选择本机 PDF-XChange Editor 的 PDFXEdit.exe");
        picker.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("PDFXEdit.exe", "exe"));
        if (picker.showOpenDialog(box) != JFileChooser.APPROVE_OPTION) return;
        try {
            draft.pdfEditor = PdfOpen.editor(picker.getSelectedFile().getPath()).getPath();
            showEditor();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(box, e.getMessage());
        }
    }

    void showEditor() {
        editorPath.setText(draft.pdfEditor.isEmpty() ? "使用系统默认应用" : draft.pdfEditor);
        editorPath.setToolTipText(" " + editorPath.getText());
        pdfJump.setEnabled(!draft.pdfEditor.isEmpty());
    }

    JPanel languagePage() {
        JPanel p = stack();
        opt(p, "中文分词器", "标准按字切分，Ansj 使用中文词典分词。", analyzer = pick(draft.analyzer == 2 ? 1 : 0, "标准 · 当前推荐", "Ansj 中文分词"));
        opt(p, "默认搜索模式", "也可在主窗口搜索框旁临时切换。", searchChoice = pick(draft.searchMode, MODES));
        opt(p, "智能补查", "词组搜索后核验原文，快速浮窗也可补查编号中段。", smartSearch = new Toggle(draft.smartSearch));
        opt(p, "自动继续核验", "逐批显示结果，随时可停止。关闭后按 Ctrl + J 继续。", autoContinue = new Toggle(draft.autoContinue));
        opt(p, "简繁体互搜", "同时搜索常见简体和繁体写法。", hanVariants = new Toggle(draft.hanVariants));
        opt(p, "兼容型号写法", "查找全角编号、不同连字符和断行的型号。", idVariants = new Toggle(draft.idVariants));
        opt(p, "边输入边搜索", "两个字符起，输入时不记历史。回车执行完整搜索。", instantSearch = new Toggle(draft.instantSearch));
        opt(p, "输入停顿时间", "同时用于主窗口即时搜索和快速浮窗。", typingDelay = pick(idx(draft.typingDelay, 150, 300, 450, 600, 900, 1200, 1800),
                "150 ms", "300 ms", "450 ms", "600 ms", "900 ms", "1.2 秒", "1.8 秒"));
        opt(p, "记住最近搜索", "本机保存最近 30 条搜索词与模式，关闭后可在历史中清空。", rememberQueries = new Toggle(draft.rememberQueries));
        note(p, "自动选择优先快速检索。精确片段适合编号中段、标点和跨行中文。");
        note(p, "按 Ctrl + D 收藏搜索词，Ctrl + H 管理列表。收藏与历史只保存在本机。");
        note(p, "Ctrl + Shift + L 管理筛选方案。拼音和模糊匹配可在搜索框旁选择。");
        note(p, "不同分词器使用独立索引。首次切换后需更新索引，并会额外占用磁盘。");
        note(p, "连续词组与精确片段包含 OCR 和文件名补查。高级语法支持 AND、OR 和通配符。");
        Card reader = new Card(14, paper, edge, 14);
        JPanel body = pane(0, 6);
        JPanel line = pane(5, 0);
        line.add(label("PDF 打开方式", 14, true, ink));
        JPanel options = row(6);
        options.add(new Btn("系统默认", 0, () -> { draft.pdfEditor = ""; showEditor(); }));
        options.add(new Btn("选择 PDF-XChange", 1, this::chooseEditor));
        line.add(options, "East");
        body.add(line, "North");
        body.add(editorPath = label("", 12, false, hint));
        reader.add(body);
        put(p, reader, 94);
        opt(p, "打开首个命中页", "使用 PDF-XChange 时按文字定位，未找到则正常打开。", pdfJump = new Toggle(draft.pdfJump));
        showEditor();
        note(p, "仅影响 FolioDesk。跳页检查前 300 页、50 MiB 以内的 PDF，最多等待 10 秒。");
        return p;
    }

    /** No OCR process is launched until the user asks for an inventory. */
    static final class OcrChoice extends Card {
        static final int SMART = 0, MIX = 1, FIXED = 2, CUSTOM = 3;
        private static final Icon CHECKBOX = new Icon() {
            public int getIconWidth() { return 16; }
            public int getIconHeight() { return 16; }
            public void paintIcon(Component item, Graphics graphics, int x, int y) {
                Graphics2D g = (Graphics2D)graphics.create();
                aa(g);
                g.translate(x, y);
                if (((JCheckBox)item).isSelected()) {
                    g.setColor(c(2710486, 3696600));
                    g.fillRoundRect(0, 0, 16, 16, 6, 6);
                    g.setColor(Color.WHITE);
                    g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g.drawPolyline(new int[]{4, 7, 12}, new int[]{8, 11, 5}, 3);
                } else {
                    g.setColor(hint);
                    g.drawRoundRect(1, 1, 14, 14, 5, 5);
                }
                g.dispose();
            }
        };
        final JComboBox<String> mode, fixed;
        final JCheckBox[] languages = new JCheckBox[3];
        final CardLayout controls = new CardLayout();
        final JPanel options = new JPanel(controls);
        final JLabel status = label("", 13, true, ink);
        final JLabel detail = label("", 12, false, hint);
        final Btn check = new Btn("检测语言包", 1, this::detect);
        SwingWorker<List<String>, Void> probe;
        List<String> installed;
        boolean failed;

        OcrChoice(String value) {
            super(14, paper, edge, 15);
            String key = OcrLanguages.normalize(value);
            int index = OcrLanguages.TAGS.indexOf(key);
            int initial = OcrLanguages.AUTO.equals(key) ? SMART : OcrLanguages.MIXED.equals(key) ? MIX : index >= 0 ? FIXED : CUSTOM;
            JPanel body = pane(0, 7);
            mode = pick(initial, "智能自动", "多语言混合", "固定语言", "自定义组合");
            mode.getAccessibleContext().setAccessibleName("识别模式");
            JPanel top = pane(8, 0);
            top.add(label("识别模式", 14, true, ink));
            top.add(mode, "East");
            body.add(top, "North");

            options.setOpaque(false);
            options.add(label("逐页判断中文、英语和德语，按需补充识别。", 13, false, hint), "" + SMART);
            options.add(label("依次识别中文、英语和德语，按位置合并同页文字。", 13, false, hint), "" + MIX);
            JPanel single = pane(8, 0);
            single.add(label("仅使用指定语言", 13, false, hint));
            fixed = pick(index, "简体中文", "英语 · English", "德语 · Deutsch");
            fixed.getAccessibleContext().setAccessibleName("固定识别语言");
            single.add(centered(fixed), "East");
            options.add(single, "" + FIXED);

            JPanel custom = pane(6, 0);
            custom.add(label("至少选择两种", 13, false, hint));
            JPanel choices = row(4);
            List<String> selected = OcrLanguages.tags(initial == CUSTOM ? key : "mix-zh-en");
            for (int i = 0; i < languages.length; i++) {
                String tag = OcrLanguages.TAGS.get(i);
                JCheckBox item = languages[i] = new JCheckBox(OcrLanguages.label(tag), selected.contains(tag));
                item.setOpaque(false);
                item.setIcon(CHECKBOX);
                item.setCursor(new Cursor(Cursor.HAND_CURSOR));
                item.setFont(font(13, false));
                item.setForeground(ink);
                item.addActionListener(e -> refresh());
                choices.add(item);
            }
            custom.add(centered(choices), "East");
            options.add(custom, "" + CUSTOM);
            body.add(options);

            JPanel bottom = pane(8, 0);
            JPanel report = pane(0, 3);
            report.add(status, "North");
            report.add(detail);
            bottom.add(report);
            check.setToolTipText("检查本机 Windows 离线 OCR 语言包，不会下载安装。");
            bottom.add(centered(check), "East");
            body.add(bottom, "South");
            add(body);
            mode.addActionListener(e -> refresh());
            fixed.addActionListener(e -> refresh());
            refresh();
        }

        private static JPanel centered(JComponent control) {
            JPanel panel = new JPanel(new GridBagLayout());
            panel.setOpaque(false);
            panel.add(control);
            return panel;
        }

        String value() {
            switch (mode.getSelectedIndex()) {
                case FIXED: return OcrLanguages.TAGS.get(fixed.getSelectedIndex());
                case MIX: return OcrLanguages.MIXED;
                case CUSTOM: return OcrLanguages.combination(languages[0].isSelected(),
                        languages[1].isSelected(), languages[2].isSelected());
                default: return OcrLanguages.AUTO;
            }
        }

        void refresh() {
            controls.show(options, Integer.toString(mode.getSelectedIndex()));
            String title = "Windows 离线语言包";
            String message = mode.getSelectedIndex() == FIXED ? "需安装指定语言的文字识别包。" : "跳过缺少的语言，至少需一种可用。";
            if (probe != null) title = "正在检测本机语言包…";
            else if (failed) title = "检测未完成，请重试";
            else if (installed != null) {
                StringJoiner names = new StringJoiner("、");
                for (String tag : OcrLanguages.TAGS) if (installed.contains(tag)) names.add(OcrLanguages.label(tag));
                title = names.length() == 0 ? "未检测到支持的语言包" : "已安装  " + names;
            }
            try {
                String key = value();
                if (installed != null) {
                    List<String> wanted = OcrLanguages.tags(key);
                    if (installed.containsAll(wanted)) message = "当前选择的语言均可用。";
                    else if (Collections.disjoint(installed, wanted)) message = "所选语言不可用，请切换或安装语言包。";
                    else message = "将跳过未安装的语言。";
                }
                if (mode.getSelectedIndex() == CUSTOM && OcrLanguages.MIXED.equals(key)
                        && (installed == null || installed.containsAll(OcrLanguages.TAGS)))
                    message = "全选后将保存为多语言混合。";
            } catch (IllegalArgumentException incomplete) {
                message = "请至少选两种语言，或切换到固定语言。";
            }
            status.setText(title);
            detail.setText(message);
            detail.setToolTipText(message);
        }

        void detect() {
            if (probe != null) return;
            check.setEnabled(false);
            installed = null;
            failed = false;
            probe = new SwingWorker<List<String>, Void>() {
                protected List<String> doInBackground() throws IOException {
                    return OcrSession.installed();
                }

                protected void done() {
                    if (probe != this || isCancelled()) return;
                    probe = null;
                    check.setEnabled(true);
                    try {
                        installed = get();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        failed = true;
                    } catch (java.util.concurrent.ExecutionException error) {
                        failed = true;
                    }
                    refresh();
                }
            };
            refresh();
            worker.execute(probe);
        }

        @Override public void removeNotify() {
            if (probe != null) {
                probe.cancel(true);
                probe = null;
                check.setEnabled(true);
                refresh();
            }
            super.removeNotify();
        }
    }

    JPanel recognition() {
        JPanel p = stack();
        opt(p, "启用离线 OCR", "开启后可在预览区识别图片或 PDF。", ocr = new Toggle(draft.ocr));
        put(p, language = new OcrChoice(draft.language), 176);
        note(p, "智能自动沿用旧结果。要更新单个文件，请在预览区重新识别。");
        note(p, "其他模式只查对应语言组合的结果，切回原模式可继续使用。");
        opt(p, "常规 PDF 页数", "手动未指定页码或更新时立即处理的范围。", pageCount = pick(idx(draft.pages, 1, 3, 5, 10), "前 1 页", "前 3 页", "前 5 页", "前 10 页"));
        opt(p, "每批自动识别", "选「仅手动」时不自动识别，单件上限 50 MiB。", batch = pick(idx(draft.batch, 0, 2, 5, 10, 20), "仅手动", "最多 2 个", "最多 5 个", "最多 10 个", "最多 20 个"));
        opt(p, "空闲时后台识别", "更新后排队，电脑空闲约 1 分钟后逐页识别。", ocrIdle = new Toggle(draft.ocrIdle));
        ocrIdle.addActionListener(e -> {
            if (ocrIdle.isSelected() && batch.getSelectedIndex() == 0) batch.setSelectedIndex(1);
        });
        batch.addActionListener(e -> {
            if (batch.getSelectedIndex() == 0) ocrIdle.setSelected(false);
        });
        opt(p, "后台 PDF 页数", "仅后台队列使用，跳过已识别页。", ocrIdlePages = pick(idx(draft.ocrIdlePages, 10, 30, 100, 300, 512), "前 10 页", "前 30 页", "前 100 页", "前 300 页", "前 512 页"));
        opt(p, "后台进度", "查看、暂停或继续当前资料库的识别任务。", new Btn("后台识别队列", 0, () -> OcrBackground.show(box)));
        note(p, "自动识别会跳过普通文字页。含扫描正文的混合页仍会检查。");
        note(p, "在预览区点击“OCR 页码”可强制重新识别 PDF 页码或范围，每次最多 10 页。");
        opt(p, "识别失败记录", "查看本地失败原因，重试选中的文件或移除记录。", new Btn("查看与重试", 1, () -> LibraryTools.failures(this)));
        clearOcr = new Btn("清除 OCR 缓存", 0, this::removeCache);
        clearOcr.setEnabled(false);
        opt(p, "本地识别结果", "清空后台队列、缓存和失败记录，保留原件和索引。", clearOcr);
        note(p, "缓存最多 1,000 项或 200 万字，单次识别最多 18,000 字。");
        note(p, "逐页识别每份文档最多累积 524,288 字或 512 页。");
        note(p, "关闭 OCR 后保留缓存，搜索时不再使用。");
        return p;
    }

    void removeCache() {
        if (JOptionPane.showConfirmDialog(box, "清除当前库的 OCR 缓存、后台队列和失败记录？以后需重新识别图片和扫描件。\n此操作立即生效，取消设置也无法恢复。",
            "清除本机 OCR 缓存", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        clearOcr.setEnabled(false);
        ++request;
        DeskTabs.invalidate();
        DeskActions.reset();
        PreviewCenter.release();
        ++view;
        continuation = null;
        querying = false;
        hits.clear();
        last = "";
        showHits();
        worker.execute(() -> {
            try {
                clearOcrCache();
                indexSize = LibraryStatus.used();
                SwingUtilities.invokeLater(() -> { stats(); if (box.isDisplayable()) loadUsage(); });
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> {
                    clearOcr.setEnabled(true);
                    JOptionPane.showMessageDialog(box, "缓存被占用或不可写，请稍后再试。");
                });
            }
        });
    }

    JPanel look() {
        JPanel p = stack();
        opt(p, "深色主题", "关闭后切换浅色背景。", theme = new Toggle(draft.dark));
        opt(p, "界面字体", "用于搜索结果、预览与设置。", family = pick(Arrays.asList("Microsoft YaHei UI", "Microsoft YaHei", "SimSun", "DengXian").indexOf(draft.family), "微软雅黑 UI", "微软雅黑", "宋体", "等线"));
        opt(p, "文字大小", "以预览正文字号为基准。", size = pick(draft.scale + 1, "13  ·  紧凑", "14  ·  标准", "15  ·  适中", "16  ·  大号", "17  ·  特大"));
        opt(p, "结果与预览", "也可在主窗口拖动中间分隔条。", layout = pick(draft.layout, "均衡布局", "宽结果列表", "宽正文预览"));
        opt(p, "表格预览上限", "超出后仍可使用默认程序打开。", preview = pick(idx(draft.preview, 1, 3, 5, 10), "1 MiB", "3 MiB", "5 MiB", "10 MiB"));
        return p;
    }

    void collect() throws Exception {
        draft.wakeEnabled = wakeEnabled.isSelected();
        draft.quickWindow = quickWindow.isSelected();
        draft.smartSearch = smartSearch.isSelected();
        draft.autoContinue = autoContinue.isSelected();
        draft.hanVariants = hanVariants.isSelected();
        draft.idVariants = idVariants.isSelected();
        draft.archives = archives.isSelected();
        draft.ocrIdle = ocrIdle.isSelected();
        draft.ocrIdlePages = num(ocrIdlePages, 10, 30, 100, 300, 512);
        draft.instantSearch = instantSearch.isSelected();
        draft.compactIndex = compactIndex.isSelected();
        draft.adaptiveIndex = adaptiveIndex.isSelected();
        draft.useJournal = useJournal.isSelected();
        if (pruneVersions != null) draft.pruneVersions = pruneVersions.isSelected();
        draft.cacheMiB = num(cacheMiB, 0, 8, 16, 32, 64, 128, 256);
        draft.typingDelay = num(typingDelay, 150, 300, 450, 600, 900, 1200, 1800);
        draft.closeToTray = closeToTray.isSelected();
        draft.startHidden = startHidden.isSelected();
        draft.wakeMods = wakeMods;
        draft.wakeKey = (String) wakeKey.getSelectedItem();
        if (draft.wakeEnabled && (wakeMods & 11) == 0) throw new IOException("请至少选择 Win、Ctrl、Alt 中的一项。");
        draft.dirs = Collections.list(folders.elements());
        draft.include = include.getText().trim();
        draft.exclude = exclude.getText().trim();
        draft.memory = num(memory, 768, 1024, 1400, 1792, 2048, 3072);
        draft.limit = num(limit, 256, 512, 1024, 2048, 4096, 8192);
        draft.reserve = num(reserve, 2, 5, 10, 12, 20, 30);
        if (programUpdates != null) draft.programUpdates = programUpdates.isSelected();
        draft.interval = num(interval, 0, 15, 30, 60, 180, 360, 1440);
        draft.preview = num(preview, 1, 3, 5, 10);
        draft.analyzer = num(analyzer, 0, 2);
        draft.searchMode = searchChoice.getSelectedIndex();
        draft.indexSpeed = indexSpeed.getSelectedIndex();
        draft.trimIdle = trimIdle.isSelected();
        draft.rememberQueries = rememberQueries.isSelected();
        draft.phrase = draft.searchMode != Config.ADVANCED;
        draft.watch = watch.isSelected();
        draft.pdfJump = pdfJump.isSelected();
        draft.ocr = ocr.isSelected();
        draft.language = language.value();
        draft.pages = num(pageCount, 1, 3, 5, 10);
        draft.batch = num(batch, 0, 2, 5, 10, 20);
        if (draft.ocr && draft.ocrIdle && draft.batch == 0)
            throw new IOException("启用空闲识别时，请设置每批数量，或关闭空闲识别以仅手动处理。");
        draft.dark = theme.isSelected();
        draft.scale = size.getSelectedIndex() - 1;
        draft.family = new String[]{"Microsoft YaHei UI", "Microsoft YaHei", "SimSun", "DengXian"}[family.getSelectedIndex()];
        draft.layout = layout.getSelectedIndex();
        draft.validate();
    }

    void save() {
        try {
            collect();
            boolean restart = cfg.structural(draft);
            if (restart && JOptionPane.showConfirmDialog(box, "需重新打开搜索窗口。更改目录、存储位置、分词器或压缩包规则后，请更新索引。\n旧索引会保留。是否保存并重新打开？", "应用索引设置", JOptionPane.OK_CANCEL_OPTION) != 0) return;
            if (!restart && querying) {
                request++;
                querying = false;
            }
            WakeSupport.apply(draft, true, loginChange());
            SharePanel.stopSession();
            if (restart) {
                start(draft);
                System.exit(0);
            }
            box.dispose();
            boolean trim = draft.cacheMiB != cfg.cacheMiB && draft.cacheMiB > 0;
            String draftText = input.getText().trim();
            boolean repeat = !last.isEmpty() && last.equals(draftText);
            boolean newSearch = draftText.isEmpty() && !hasFilters();
            DeskTabs.invalidate();
            DeskActions.reset();
            cfg = draft;
            if (cfg.cacheMiB == 0) worker.execute(SearchCandidates::clear);
            if (trim) worker.execute(() -> {
                try { IndexTextCache.trim(draft.cacheMiB); }
                catch (IOException e) {
                    SwingUtilities.invokeLater(() -> meta.setText("缓存整理未完成，请在资源监控中检查"));
                }
            });
            dark = cfg.dark;
            if (newSearch) searchMode = cfg.searchMode;
            continuation = null;
            worker.execute(DeskLibrary::readCache);
            schedule();
            hits.clear();
            last = "";
            notice = "";
            make();
            if (repeat) {
                restoring = true;
                try { submit(); } finally { restoring = false; }
            }
        } catch (Exception e) {
            JOptionPane.showMessageDialog(box, e.getMessage(), "未能保存设置", JOptionPane.WARNING_MESSAGE);
        }
    }

    void tab(int n) {
        for (int i = 0; i < tabs.length; i++) {
            nav[i].mode = i == n ? 1 : 0;
            nav[i].repaint();
        }
        cards.show(pages, "" + n);
        heading.setText(tabs[n]);
        sub.setText(desc[n]);
        if (n == 2 || n == 4) loadUsage();
        if (n == 6) readLoginState();
    }

    DeskSettings() throws Exception {
        draft = Config.load();
        box = new JDialog(frame, "设置中心  ·  FolioDesk", true);
        box.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        JPanel all = pane(22, 0);
        all.setOpaque(true);
        all.setBackground(bg);
        all.setBorder(new EmptyBorder(22, 22, 18, 22));
        rail = stack();
        rail.setPreferredSize(new Dimension(174, 100));
        JPanel cap = pane(10, 0);
        JLabel appIcon = icon(36, true);
        JPanel iconWrap = new JPanel(new GridBagLayout());
        iconWrap.setOpaque(false);
        iconWrap.add(appIcon);
        cap.add(iconWrap, "West");
        cap.add(label("设置中心", 19, true, ink));
        put(rail, cap, 46);
        rail.add(Box.createVerticalStrut(18));
        for (int i = 0; i < tabs.length; i++) {
            final int k = i;
            nav[i] = new Section(k, ()->tab(k));
            put(rail, nav[i], 39);
        }
        rail.add(Box.createVerticalGlue());
        put(rail, label("  本地存储占用", 12, false, hint), 25);
        put(rail, usedText = label("  " + LibraryStatus.size(indexSize), 18, true, ink), 29);
        put(rail, new JComponent(){

            protected void paintComponent(Graphics g) {
                Graphics2D a = (Graphics2D)g.create();
                aa(a);
                int w = getWidth() - 16;
                a.setColor(edge);
                a.fillRoundRect(7, 2, w, 6, 6, 6);
                a.setColor(blue);
                a.fillRoundRect(7, 2, (int)Math.min(w, Math.max(3, w * (indexSize / 1048576.0) / cfg.limit)), 6, 6, 6);
                a.dispose();
            }
        }, 10);
        rail.setPreferredSize(new Dimension(157, rail.getLayout().preferredLayoutSize(rail).height));
        JPanel railWrap = pane(0, 0);
        railWrap.add(rail, "North");
        JScrollPane menu = scroll(railWrap);
        menu.getViewport().setBackground(bg);
        menu.getVerticalScrollBar().setUnitIncrement(27);
        menu.setPreferredSize(new Dimension(179, 100));
        all.add(menu, "West");
        JPanel center = pane(0, 12);
        JPanel header = pane(0, 6);
        heading = label("", 21, true, ink);
        sub = label("", 13, false, hint);
        header.add(heading, "North");
        header.add(sub);
        center.add(header, "North");
        pages = new JPanel(cards);
        pages.setOpaque(false);
        JPanel[] groups = {directory(), schedulePage(), resources(), languagePage(), recognition(), look(), hotkeys()};
        for (int i = 0; i < tabs.length; i++) {
            JPanel group = groups[i];
            JPanel host = pane(0, 0);
            host.add(group, "North");
            JScrollPane sc = scroll(host);
            sc.getViewport().setBackground(bg);
            sc.getVerticalScrollBar().setUnitIncrement(24);
            pages.add(sc, "" + i);
        }
        center.add(pages);
        JPanel foot = pane(0, 0);
        JPanel buttons = row(8);
        buttons.add(new Btn("取消", 0, ()->box.dispose()));
        buttons.add(new Btn(" 保存设置 ", 2, ()->save()));
        foot.add(buttons, "East");
        foot.add(label("普通设置保存后生效", 12, false, hint));
        center.add(foot, "South");
        all.add(center);
        box.setContentPane(all);
        box.getRootPane().registerKeyboardAction((e)->box.dispose(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        box.setSize(Math.min(955, screen.width - 20), Math.min(690, screen.height - 18));
        box.setMinimumSize(new Dimension(808, 515));
        box.setLocationRelativeTo(frame);
        tab(0);
    }
}
