// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.util.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;

/** Modal settings editor. Changes are checked before saving or restarting the JVM. */
public class DeskSettings extends DeskUI {
    static final String[] tabs = {"目录与规则", "自动更新", "存储与资源", "中文搜索", "文字识别", "外观与布局", "快捷键与后台"};
    static final String[] desc = {"选择要检索的本地目录，并缩小文件范围。", "仅在搜索窗口打开时运行，不添加 Windows 启动项。", "为当前资料库设置空间保护，限制 Java 堆内存。", "选择分词方式和默认查询模式。", "使用本机 Windows OCR，图片和文字留在本机。", "调整搜索窗口的主题、文字和预览比例。", "无需切换窗口，直接唤醒 FolioDesk 搜索。"};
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
    JComboBox<String> language;
    JComboBox<String> pageCount;
    JComboBox<String> batch;
    JComboBox<String> family;
    JComboBox<String> size;
    JComboBox<String> layout;
    JComboBox<String> preview;
    Toggle programUpdates;
    Toggle theme;
    Toggle phrase;
    Toggle ocr;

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
        x.setSelectedIndex(Math.max(0, id));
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
        note(p, "移出只停止检索，保留原文件和已有索引。新增目录保存后需更新索引。");
        return p;
    }

    Toggle wakeEnabled;
    Toggle closeToTray;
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

    JPanel hotkeys() {
        JPanel page = stack();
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
        opt(page, "关闭窗口时收起到托盘", "点 × 或按 Esc 后继续运行，可从托盘菜单退出。", closeToTray = new Toggle(draft.closeToTray));
        note(page, "部分 Win 组合键由系统保留，可改选其他组合。Ctrl + K 始终用于窗口内搜索。");
        note(page, "完全退出后快捷键失效。不会添加开机启动项。");
        return page;
    }

    JPanel schedulePage() {
        JPanel p = stack();
        if (PortableUpdates.available()) {
            opt(p, "应用自动更新", "每日检查 GitHub 正式版，验证后下次启动生效。", programUpdates = new Toggle(draft.programUpdates));
            opt(p, "FolioDesk   " + PortableUpdates.version(), "软件更新与下方的文件索引更新相互独立。", new Btn("检查应用更新", 1, () -> PortableUpdates.check(false)));
        }
        opt(p, "增量更新频率", "搜索或识别进行中时延后，单次只运行一项任务。", interval = pick(idx(draft.interval, 0, 15, 30, 60, 180, 360, 1440), "仅手动", "每 15 分钟", "每 30 分钟", "每小时", "每 3 小时", "每 6 小时", "每 24 小时"));
        opt(p, "大表格预览上限", "超出后仍可使用默认程序打开。", preview = pick(idx(draft.preview, 1, 3, 5, 10), "1 MB", "3 MB", "5 MB", "10 MB"));
        note(p, "后台更新会扫描目录变化。海量文件建议每 3 小时以上，或保持手动。");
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
        opt(p, "Java 堆上限", "不含系统、渲染和独立 OCR 进程的内存。", memory = pick(idx(draft.memory, 768, 1024, 1400, 1792, 2048, 3072), "768 MB", "1,024 MB", "1,400 MB", "1,792 MB", "2,048 MB", "3,072 MB"));
        opt(p, "索引空间保护", "包含所选位置下的分词库、缓存和临时文件。", limit = pick(idx(draft.limit, 256, 512, 1024, 2048, 4096, 8192), "256 MB", "512 MB", "1 GB", "2 GB", "4 GB", "8 GB"));
        opt(p, "磁盘保留空间", "低于此值时请求停止写入，可能短时超出。", reserve = pick(idx(draft.reserve, 2, 5, 10, 12, 20, 30), "2 GB", "5 GB", "10 GB", "12 GB", "20 GB", "30 GB"));
        note(p, "切换位置使用独立索引，原库保留。返回原位置可直接复用。");
        return p;
    }

    JPanel languagePage() {
        JPanel p = stack();
        opt(p, "中文分词器", "标准按字切分，Ansj 使用中文词典分词。", analyzer = pick(draft.analyzer == 2 ? 1 : 0, "标准 · 当前推荐", "Ansj 中文分词"));
        opt(p, "默认连续词组", "关闭后默认使用高级查询语法。", phrase = new Toggle(draft.phrase));
        note(p, "不同分词器使用独立索引。首次切换后需更新索引，并会额外占用磁盘。");
        note(p, "连续词组支持 OCR 文本与补充文件名。高级语法支持 AND、OR 和通配符。");
        return p;
    }

    JPanel recognition() {
        JPanel p = stack();
        opt(p, "启用离线 OCR", "开启后可在预览区识别图片或 PDF。", ocr = new Toggle(draft.ocr));
        opt(p, "识别语言", "使用已安装的 Windows 语言包。", language = pick(Arrays.asList("zh-Hans-CN", "en-US", "de-DE").indexOf(draft.language), "简体中文", "English", "Deutsch"));
        opt(p, "每个 PDF 识别页数", "从第一页开始，每次只渲染一页。", pageCount = pick(idx(draft.pages, 1, 3, 5, 10), "前 1 页", "前 3 页", "前 5 页", "前 10 页"));
        opt(p, "每次更新自动识别", "仅处理未缓存的图片及 PDF，单文件不超过 50 MB。", batch = pick(idx(draft.batch, 0, 2, 5, 10, 20), "仅手动", "最多 2 个", "最多 5 个", "最多 10 个", "最多 20 个"));
        note(p, "本地压缩缓存最多 1,000 项或 200 万字，每项最多 18,000 字。关闭后不参与检索。");
        return p;
    }

    JPanel look() {
        JPanel p = stack();
        opt(p, "深色主题", "关闭后切换浅色背景。", theme = new Toggle(draft.dark));
        opt(p, "界面字体", "用于搜索结果、预览与设置。", family = pick(Arrays.asList("Microsoft YaHei UI", "Microsoft YaHei", "SimSun", "DengXian").indexOf(draft.family), "微软雅黑 UI", "微软雅黑", "宋体", "等线"));
        opt(p, "文字大小", "以预览正文字号为基准。", size = pick(draft.scale + 1, "13  ·  紧凑", "14  ·  标准", "15  ·  适中", "16  ·  大号", "17  ·  特大"));
        opt(p, "结果与预览", "也可在主窗口拖动中间分隔条。", layout = pick(draft.layout, "均衡布局", "宽结果列表", "宽正文预览"));
        return p;
    }

    void collect() throws Exception {
        draft.wakeEnabled = wakeEnabled.isSelected();
        draft.closeToTray = closeToTray.isSelected();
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
        draft.phrase = phrase.isSelected();
        draft.ocr = ocr.isSelected();
        draft.language = new String[]{"zh-Hans-CN", "en-US", "de-DE"}[language.getSelectedIndex()];
        draft.pages = num(pageCount, 1, 3, 5, 10);
        draft.batch = num(batch, 0, 2, 5, 10, 20);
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
            if (restart && JOptionPane.showConfirmDialog(box, "需重新打开搜索窗口。新增目录、存储位置或分词器需更新索引。\n旧索引会保留。是否保存并重新打开？", "应用索引设置", JOptionPane.OK_CANCEL_OPTION) != 0) return;
            if (!restart && querying) {
                request++;
                querying = false;
            }
            WakeSupport.apply(draft, true);
            if (restart) {
                start(draft);
                System.exit(0);
            }
            box.dispose();
            cfg = draft;
            dark = cfg.dark;
            exact = cfg.phrase;
            readCache();
            schedule();
            hits.clear();
            last = "";
            filter = 0;
            make();
            if (!input.getText().trim().isEmpty()) submit();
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
        put(rail, label("  本地索引占用", 12, false, hint), 25);
        put(rail, label(String.format("  %.1f MB", indexSize / 1048576.0), 18, true, ink), 29);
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
        all.add(rail, "West");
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
        foot.add(label("只影响本地搜索窗口", 12, false, hint));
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
