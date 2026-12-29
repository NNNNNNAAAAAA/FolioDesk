// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.awt.geom.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.text.*;
import static javax.swing.SwingUtilities.invokeLater;

/** Search window. Swing callbacks stay on the EDT. A single worker serializes disk work. */
public class DeskUI extends DeskLibrary {
    static final String TITLE = "FolioDesk  ·  本地搜索";
    static JFrame frame;
    static boolean dark = true;
    static Color bg;
    static Color paper;
    static Color ink;
    static Color hint;
    static Color edge;
    static Color blue;
    static Color tint;
    static Color mark;

    static Font font(int s, boolean b) {
        return new Font(cfg.family, b ? Font.BOLD : Font.PLAIN, s + cfg.scale);
    }

    static Color c(int l, int d) {
        return new Color(dark ? d : l);
    }
    static final ExecutorService worker = Executors.newSingleThreadExecutor();
    static final String[] types = {"全部", "PDF", "表格", "文档", "演示", "其他"};
    static volatile int request = 0;
    static volatile int view = 0;
    static int filter = 0;
    static int total = 0;
    static volatile long indexSize;
    static final String[] MODES = {"连续词组", "精确片段", "高级语法", "自动选择", "正则表达式", "多词组合", "拼音搜索", "模糊匹配"};
    static int searchMode = Config.PHRASE;
    static int displayedMode = Config.PHRASE;
    static QueryFilters advancedFilters = QueryFilters.EMPTY;
    static QueryFilters displayedFilters = QueryFilters.EMPTY;
    static int displayedAge;
    static long displayedCutoff;
    static Btn filterButton, nextBatch;
    static DeskSearch.Cursor continuation;
    static long queryCutoff;
    static boolean restoring;
    static int sort = 0;
    static int age = 0;
    static int folderScope = 0;
    static long editedAt;
    static JLabel detail;
    static JLabel matchesLabel;
    static JLabel readerLabel;
    static JLabel searchHint;
    static JLabel syncLabel;
    static Btn previous, following, searchButton;
    static JComboBox<String> modePicker, typePicker, agePicker, scopePicker, orderPicker;
    static File subfolder;
    static JSplitPane split;
    static boolean previewHidden;
    static int priorDivider;
    static Btn helpAction;
    static boolean updatingPickers;
    static Object currentHighlight;
    static String notice = "";
    static String lastUpdate = "";
    static String deferredTerm;
    static int deferredMode;
    static final List<int[]> highlights = new ArrayList<>();
    static int highlightIndex;
    static volatile int openRequest;
    static final ExecutorService opener = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FolioDesk open document");
        t.setDaemon(true);
        return t;
    });
    static volatile boolean busy = false;
    static String last = "";
    static String status = "";
    static String keyword = "";
    static JTextField input;
    static JTextArea content;
    static JLabel tip;
    static JLabel meta;
    static JLabel title;
    static JLabel where;
    static JLabel info;
    static JList<Hit> results;
    static List<Hit> hits = new ArrayList<>();
    static List<Btn> chips;
    static Btn open;
    static Btn folder;
    static Hit selected;

    static void aa(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    static class Card extends JPanel {
        int radius;
        Color fill;
        Color line;

        Card(int r, Color color, Color outline, int pad) {
            super(new BorderLayout());
            radius = r;
            fill = color;
            line = outline;
            setOpaque(false);
            setBorder(new EmptyBorder(pad, pad, pad, pad));
        }

        protected void paintComponent(Graphics g) {
            Graphics2D a = (Graphics2D)g.create();
            aa(a);
            a.setColor(fill);
            a.fillRoundRect(0, 0, getWidth(), getHeight(), radius, radius);
            if (line != null) {
                a.setColor(line);
                a.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
            }
            a.dispose();
        }
    }

    static class Btn extends JButton {
        int mode;

        Btn(String s, int m, Runnable run) {
            super(s);
            mode = m;
            setFont(font(13, m == 2));
            setContentAreaFilled(false);
            setBorder(new EmptyBorder(9, 13, 9, 13));
            setFocusPainted(false);
            setRolloverEnabled(true);
            setCursor(new Cursor(Cursor.HAND_CURSOR));
            addActionListener((e)->run.run());
        }

        protected void paintComponent(Graphics g) {
            Graphics2D a = (Graphics2D)g.create();
            aa(a);
            boolean hover = getModel().isRollover() || hasFocus();
            a.setColor(mode == 2 && isEnabled() ? c(2710486, 3696600) : mode == 1 || hover ? tint : bg);
            a.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
            a.setColor(!isEnabled() ? hint : mode == 2 ? Color.WHITE : mode == 1 || hover ? blue : ink);
            FontMetrics fm = a.getFontMetrics();
            a.drawString(getText(), (getWidth() - fm.stringWidth(getText())) / 2, (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
            a.dispose();
        }
    }

    static JPanel row(int gap) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, gap, 0));
        p.setOpaque(false);
        return p;
    }

    static JPanel pane(int h, int v) {
        JPanel p = new JPanel(new BorderLayout(h, v));
        p.setOpaque(false);
        return p;
    }

    static JLabel label(String s, int n, boolean bold, Color color) {
        JLabel l = new JLabel();
        l.putClientProperty("html.disable", true);
        l.setFont(font(n, bold));
        l.setForeground(color);
        l.setText(s);
        return l;
    }

    static JLabel icon(int size, boolean logo) {
        JLabel p = new JLabel(){

            protected void paintComponent(Graphics g) {
                Graphics2D a = (Graphics2D)g.create();
                aa(a);
                a.scale(size / 40.0, size / 40.0);
                a.setColor(blue);
                if (logo) {
                    a.setColor(c(2710486, 3696600));
                    a.fillRoundRect(0, 0, 40, 40, 13, 13);
                    a.setColor(Color.WHITE);
                }
                a.setStroke(new BasicStroke(3.2F, 1, 1));
                a.drawOval(9, 8, 17, 17);
                a.drawLine(24, 23, 31, 31);
                if (logo) {
                    a.setStroke(new BasicStroke(2, 1, 1));
                    a.drawLine(14, 15, 21, 15);
                    a.drawLine(14, 19, 18, 19);
                }
                a.dispose();
            }
        };
        p.setPreferredSize(new Dimension(size, size));
        return p;
    }
    static File extra;
    static Set<String> stale = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    static File absent;
    static List<String> names = Collections.emptyList();

    static String pathFor(Object id) {
        String s = id.toString();
        return s.startsWith("file://") ? s.substring(7).replace('/', '\\') : s;
    }

    static void readNames() throws Exception {
        if (absent.isFile()) for (String s : Files.readAllLines(absent.toPath(), StandardCharsets.UTF_8)) if (cfg.scoped(new File(s))) stale.add(s);
        names = new ArrayList<>();
        if (extra.isFile()) for (String row : Files.readAllLines(extra.toPath(), StandardCharsets.UTF_8)) if (row.contains("\t") && valid(row.split("\t")[0])) names.add(row);
    }

    /** WatchService supplied a verified set of file changes. Keep unaffected fallback entries. */
    static void coverage(IndexDelta delta) throws Exception {
        if (delta == null) { coverage(); return; }
        check();
        queue.clear();
        if (delta.files.isEmpty()) { IndexJournal.commit(); return; }
        List<String> missing = new ArrayList<>(names.size());
        for (String row : names) {
            int tab = row.indexOf('\t');
            if (tab > 0 && !delta.files.contains(new File(row.substring(0, tab)))) missing.add(row);
        }
        Set<String> remaining = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        remaining.addAll(stale);
        for (File file : delta.files) {
            check();
            String path = file.getPath();
            remaining.remove(path);
            if (!valid(path) || Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            if (!canRead(file)) throw new IOException("变更文件暂时不可用，请稍后更新索引。");
            java.nio.file.attribute.BasicFileAttributes a = Files.readAttributes(file.toPath(),
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink()) continue;
            if (!delta.indexed.contains(file))
                missing.add(path + "\t" + a.lastModifiedTime().toMillis() + "\t" + ((a.size() + 1023) / 1024));
            if (cfg.ocr && queue.size() < OcrBackground.collectLimit() && a.size() <= 50 * MB && imageFile(path) && OcrBackground.wanted(file))
                queue.add(file);
        }
        guard();
        check();
        saveCoverage(missing, remaining);
    }

    static void coverage() throws Exception {
        final Set<String> seen = allPaths();
        List<String> missing = new ArrayList<>();
        int[] ct = new int[3];
        queue.clear();
        for (File root : cfg.dirs) Files.walkFileTree(root.toPath(), new java.nio.file.SimpleFileVisitor<java.nio.file.Path>(){

            public java.nio.file.FileVisitResult preVisitDirectory(java.nio.file.Path path, java.nio.file.attribute.BasicFileAttributes a) throws IOException {
                if (stop) return java.nio.file.FileVisitResult.TERMINATE;
                if (cfg.blocked(path.toString()) || a.isOther() || a.isSymbolicLink() || !path.toRealPath().startsWith(root.toPath())) {
                    ct[2]++;
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }
                IndexJournal.directory(path);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            public java.nio.file.FileVisitResult visitFile(java.nio.file.Path path, java.nio.file.attribute.BasicFileAttributes a) {
                if (!a.isRegularFile() || a.isSymbolicLink()) return java.nio.file.FileVisitResult.CONTINUE;
                if (stop) return java.nio.file.FileVisitResult.TERMINATE;
                String s = path.toString();
                if (!cfg.accepts(s)) return java.nio.file.FileVisitResult.CONTINUE;
                if (cfg.ocr && queue.size() < OcrBackground.collectLimit() && a.size() <= 50 * MB && imageFile(s) && OcrBackground.wanted(path.toFile())) queue.add(path.toFile());
                ct[0]++;
                if (!seen.remove(s)) missing.add(s + "\t" + a.lastModifiedTime().toMillis() + "\t" + ((a.size() + 1023) / 1024));
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            public java.nio.file.FileVisitResult visitFileFailed(java.nio.file.Path path, IOException e) {
                ct[1]++;
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });

        check();
        guard();
        check();
        if (ct[1] > 0) throw new IOException("部分目录无法读取，文件名补查未更新。");
        saveCoverage(missing, seen);
    }

    private static void saveCoverage(List<String> missing, Set<String> seen) throws Exception {
        LibraryStatus.replace(extra.toPath(), missing);
        names = missing;
        LibraryStatus.replace(absent.toPath(), new ArrayList<>(seen));
        stale = seen;

        LibraryStatus.replace(new File(base, "stats.txt").toPath(), Collections.singletonList(
            (count() - stale.size() + names.size()) + "\t" + (bytes(dir) + extra.length()) + "\t" + System.currentTimeMillis()));
        IndexJournal.commit();
    }

    static class Hit {
        Object doc;
        String name;
        String path;
        String date;
        String ext;
        String size;
        long time;
        int kind;
        long kb;
        String preview;
        String inline;
        String source = "索引";
        boolean ocrMatch;
        boolean ocrPreview;
        int matchCount;
        int indexScore;
        int ocrPage;
        boolean countComplete;
        String matchTerm;
        SearchMatch markup;

        Hit(Object d) throws Exception {
            doc = d;
            indexScore = ((Number)call(d, "getScore")).intValue();
            name = "" + call(d, "getFilename");
            path = new File("" + call(d, "getPathStr")).getPath();
            Object dt = call(d, "getLastModified");
            time = dt instanceof Date ? ((Date)dt).getTime() : 0;
            finish(((Number)call(d, "getSizeInKB")).longValue());
        }

        Hit(String file, long modified, long sizeKB) {
            path = file;
            name = new File(path).getName();
            time = modified;
            finish(sizeKB);
        }

        void finish(long kb) {
            this.kb = kb;
            int dot = name.lastIndexOf('.');
            ext = dot < 0 ? "" : name.substring(dot + 1).toUpperCase(Locale.ROOT);
            kind = QueryFilters.kind(ext);
            date = time == 0 ? "" : String.format("%tF", new Date(time));
            size = kb >= 1024 ? String.format("%.1f MB", kb / 1024.0) : kb + " KB";
        }
    }

    static String fit(FontMetrics fm, String s, int w, boolean tail) {
        if (fm.stringWidth(s) <= w) return s;
        int a = 0;
        int b = s.length();
        while (a < b) {
            int k = (a + b + 1) / 2;
            if (fm.stringWidth(tail ? s.substring(s.length() - k) : s.substring(0, k)) < w - 16) a = k; else b = k - 1;
        }
        return tail ? "…" + s.substring(s.length() - a) : s.substring(0, a) + "…";
    }

    static class Render extends JComponent implements ListCellRenderer<Hit> {
        Hit h;
        boolean active;

        public Component getListCellRendererComponent(JList<? extends Hit> l, Hit hit, int i, boolean sel, boolean focus) {
            h = hit;
            active = sel;
            return this;
        }

        protected void paintComponent(Graphics g) {
            Graphics2D a = (Graphics2D)g.create();
            aa(a);
            int w = getWidth();
            a.setColor(active ? tint : paper);
            a.fillRoundRect(0, 1, w, 70, 12, 12);
            Color ac = new Color(new int[]{0, 13977412, 1278048, 3696325, 13068068, 6517133}[h.kind]);
            a.setColor(ac);
            a.fillRoundRect(12, 17, 42, 38, 10, 10);
            a.setColor(Color.WHITE);
            a.setFont(new Font("Segoe UI", Font.BOLD, 11));
            String ext = h.ext.length() > 4 || h.ext.isEmpty() ? "FILE" : h.ext;
            a.drawString(ext, 33 - a.getFontMetrics().stringWidth(ext) / 2, 40);
            a.setFont(font(14, true));
            a.setColor(active ? blue : ink);
            String prefix = DeskActions.groupPrefix(h);
            a.drawString(fit(a.getFontMetrics(), prefix + h.name, w - 168, false), 66, 29);
            a.setFont(font(12, false));
            a.setColor(hint);
            String preview = h.inline;
            String detail = preview == null ? new File(relativeLabel(h.path)).getParent() : preview;
            if (detail != null) a.drawString(fit(a.getFontMetrics(), detail, w - 168, preview == null), 66, 51);
            a.drawString(h.date, w - 14 - a.getFontMetrics().stringWidth(h.date), 29);
            String right = h.matchCount > 0 ? (h.countComplete ? "" : "≥") + h.matchCount + " 处"
                    : h.ocrMatch ? "OCR" : h.size;
            if (h.ocrMatch || h.matchCount > 0) a.setColor(blue);
            a.drawString(right, w - 14 - a.getFontMetrics().stringWidth(right), 51);
            a.dispose();
        }
    }

    static JScrollPane scroll(JComponent x) {
        JScrollPane p = new JScrollPane(x);
        p.setBorder(null);
        p.getViewport().setBackground(paper);
        p.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        JScrollBar b = p.getVerticalScrollBar();
        b.setPreferredSize(new Dimension(9, 0));
        b.setUI(new javax.swing.plaf.basic.BasicScrollBarUI(){

            protected void configureScrollBarColors() {
                thumbColor = edge;
                trackColor = paper;
            }

            JButton tiny() {
                JButton b = new JButton();
                b.setPreferredSize(new Dimension(0, 0));
                return b;
            }

            protected JButton createDecreaseButton(int i) {
                return tiny();
            }

            protected JButton createIncreaseButton(int i) {
                return tiny();
            }
        });
        return p;
    }

    static void make() {
        if (input != null) {
            DeskTabs.invalidate();
            DeskActions.reset();
            QuickSearch.dispose();
            PreviewCenter.release();
        }
        previewHidden = false;
        bg = c(15922682, 1054498);
        paper = c(16777215, 1647409);
        ink = c(1648957, 15134199);
        hint = c(6320523, 10465220);
        edge = c(14476270, 3424854);
        blue = c(2710486, 8432383);
        tint = c(15397119, 2438736);
        mark = c(16769931, 7625238);
        String keep = input == null ? "" : input.getText();
        JPanel main = pane(0, 12);
        main.setOpaque(true);
        main.setBackground(bg);
        main.setBorder(new EmptyBorder(14, 20, 12, 20));
        JPanel upper = pane(0, 7);
        JPanel head = new JPanel(new BorderLayout(15, 0)) {
            @Override public void doLayout() {
                if (syncLabel != null) syncLabel.setVisible(getWidth() >= 930);
                super.doLayout();
            }
        };
        head.setOpaque(false);
        JPanel identity = pane(0, 3);
        identity.add(label("FolioDesk", 20, true, ink), "Center");
        String scopeName = cfg.dirs.size() == 1 ? cfg.dirs.get(0).getName() : cfg.dirs.size() + " 个本地目录";
        JLabel dirLabel = label("本地文档    /    " + scopeName, 12, false, hint);
        if (cfg.dirs.size() == 1) dirLabel.setToolTipText(" " + cfg.dirs.get(0));
        identity.add(dirLabel, "South");
        head.add(icon(42, true), "West");
        head.add(identity);
        JPanel tools = row(6);
        tools.setBorder(new EmptyBorder(6, 0, 0, 0));
        tools.add(syncLabel = label("", 12, false, hint));
        Btn saved = new Btn("收藏与历史", 0, () -> QueryPanel.library(false));
        saved.setToolTipText("Ctrl + D 收藏当前查询，Ctrl + H 查看列表");
        tools.add(saved);
        Btn health = new Btn("索引体检", 0, () -> LibraryTools.inspect(null));
        health.setToolTipText("检查索引、查找重复内容或查看排除建议");
        tools.add(health);
        tools.add(new Btn("设置中心", 1, DeskUI::options));
        tools.add(updateButton = new Btn(busy ? "停止任务" : "更新索引", 2, ()->refresh()));
        head.add(tools, "East");
        upper.add(head, "North");
        Card box = new Card(18, paper, edge, 10);
        JPanel line = pane(10, 0);
        line.add(icon(34, false), "West");
        input = new JTextField(keep){

            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                if (getText().isEmpty()) {
                    Graphics2D a = (Graphics2D)g.create();
                    aa(a);
                    a.setColor(hint);
                    a.setFont(font(15, false));
                    String prompt = new String[]{"输入中文词组、关键词或文件名", "输入部分编号、型号或原文片段",
                        "例如 合同 AND 采购 或 4820*", "输入词组或型号，自动选择搜索方式",
                        "例如 [A-Z]{2}-[0-9]{4}", "例如 采购 合同 -草稿", "例如 cght 或 caigouhetong", "输入一个词，允许一个字符偏差"}[searchMode];
                    a.drawString(fit(a.getFontMetrics(), prompt, getWidth() - 6, false), 3, (getHeight() + a.getFontMetrics().getAscent() - a.getFontMetrics().getDescent()) / 2);
                    a.dispose();
                }
            }
        };
        input.setFont(font(17, false));
        input.setCaretColor(blue);
        input.setForeground(ink);
        input.setBackground(paper);
        input.setBorder(null);
        input.getAccessibleContext().setAccessibleName("搜索本地文档");
        DeskTabs.attach(input);
        input.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void changedUpdate(javax.swing.event.DocumentEvent e) {
                editedAt = System.nanoTime();
                if (nextBatch != null) nextBatch.setVisible(!querying && !busy && continuation != null && last.equals(input.getText().trim()));
                DeskTabs.edited();
            }
            public void insertUpdate(javax.swing.event.DocumentEvent e) { changedUpdate(e); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { changedUpdate(e); }
        });
        input.addActionListener((e)->submit());
        input.getInputMap().put(KeyStroke.getKeyStroke("DOWN"), "first");
        input.getActionMap().put("first", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (results.getModel().getSize() > 0) results.requestFocusInWindow();
            }
        });
        line.add(input);
        JPanel right = row(8);
        modePicker = DeskSettings.pick(searchMode, MODES);
        modePicker.getAccessibleContext().setAccessibleName("搜索模式");
        modePicker.setPreferredSize(new Dimension(136, 38));
        modePicker.setToolTipText("自动选择适合日常检索。精确片段、正则和多词组合会核验原文。");
        modePicker.addActionListener(e -> {
            if (updatingPickers) return;
            searchMode = modePicker.getSelectedIndex();
            if (searchMode == Config.ADVANCED) advancedFilters = advancedFilters.fileRulesOnly();
            continuation = null;
            refreshFilterButton();
            input.repaint();
            input.requestFocusInWindow();
            hits.clear();
            last = notice = "";
            showHits();
            submit();
        });
        right.add(modePicker);
        searchButton = new Btn("  搜索  ", 2, DeskUI::searchOrCancel);
        right.add(searchButton);
        line.add(right, "East");
        box.add(line);
        JPanel searchArea = pane(0, 8);
        searchArea.add(DeskTabs.bar(), "North");
        searchArea.add(box);
        upper.add(searchArea);
        JPanel buttons = row(5);
        chips = new ArrayList<>();
        for (int i = 0; i < types.length; i++) {
            final int k = i;
            Btn b = new Btn(types[i], i == filter ? 1 : 0, ()->{
                filter = k;
                applyScope();
            });
            chips.add(b);
            buttons.add(b);
        }
        JPanel filters = row(4);
        filters.add(filterButton = new Btn("筛选", 0, QueryPanel::filters));
        refreshFilterButton();
        scopePicker = compact(0, new String[]{"所有目录"}, 134, "筛选索引目录");
        populateRoots();
        scopePicker.addActionListener(e -> {
            if (updatingPickers || scopePicker.getSelectedIndex() < 0) return;
            int index = scopePicker.getSelectedIndex();
            if (index <= cfg.dirs.size()) {
                folderScope = index;
                if (subfolder != null) {
                    subfolder = null;
                    populateRoots();
                }
            }
            scopeTip();
            applyScope();
        });
        filters.add(scopePicker);
        agePicker = compact(age, new String[]{"不限时间","近 7 天","近 30 天","近一年"}, 120, "按文件修改时间筛选");
        agePicker.addActionListener(e -> {
            if (updatingPickers) return;
            age = agePicker.getSelectedIndex();
            applyScope();
        });
        filters.add(agePicker);
        orderPicker = compact(sort, new String[]{"相关度","最新修改","名称顺序","文件大小","已知命中数"}, 120, "结果排序");
        orderPicker.addActionListener(e -> {
            if (updatingPickers) return;
            sort = orderPicker.getSelectedIndex();
            DeskActions.resetGroups();
            showHits(true);
        });
        filters.add(orderPicker);
        typePicker = compact(filter, types, 155, "按文件类型筛选");
        typePicker.addActionListener(e -> {
            if (updatingPickers) return;
            filter = typePicker.getSelectedIndex();
            applyScope();
        });
        JPanel collapsible = new JPanel(new CardLayout());
        collapsible.setOpaque(false);
        collapsible.add(buttons, "chips");
        JPanel compactTypes = row(4);
        compactTypes.add(typePicker);
        collapsible.add(compactTypes, "compact");
        JPanel bar = new JPanel(new BorderLayout(8, 0)) {
            @Override public void doLayout() {
                super.doLayout();
                String layout = buttons.getPreferredSize().width > collapsible.getWidth() ? "compact" : "chips";
                ((CardLayout)collapsible.getLayout()).show(collapsible, layout);
            }
        };
        bar.setOpaque(false);
        bar.add(collapsible);
        bar.add(filters, "East");
        upper.add(bar, "South");
        main.add(upper, "North");
        Card left = new Card(18, paper, edge, 10);
        meta = label("", 13, true, hint);
        JPanel summary = pane(0, 4);
        summary.setBorder(new EmptyBorder(4, 8, 8, 6));
        JPanel headline = pane(7, 0);
        headline.add(meta);
        nextBatch = new Btn("继续核验", 1, () -> submit(true));
        nextBatch.setBorder(new EmptyBorder(4, 9, 4, 9));
        nextBatch.setToolTipText("保留本页命中，继续核对下一批候选文件。Ctrl + J");
        nextBatch.setVisible(false);
        JPanel toolsRight = row(4);
        toolsRight.add(DeskActions.makeReportButton());
        toolsRight.add(nextBatch);
        headline.add(toolsRight, "East");
        summary.add(headline, "North");
        summary.add(detail = label("", 12, false, hint), "South");
        detail.setVisible(false);
        left.add(summary, "North");
        results = new JList<>();
        results.setFont(font(14, false));
        results.setFixedCellHeight(72);
        results.setFixedCellWidth(250);
        results.setCellRenderer(new Render());
        results.setBackground(paper);
        results.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        results.addListSelectionListener((e)->{
            if (!e.getValueIsAdjusting() && !replacingRows) {
                int lead = results.getLeadSelectionIndex();
                Hit focused = lead >= 0 && lead < results.getModel().getSize() && results.isSelectedIndex(lead)
                        ? results.getModel().getElementAt(lead) : results.getSelectedValue();
                preview(focused);
                DeskActions.selectionChanged();
            }
        });
        results.addMouseListener(new MouseAdapter(){

            void popup(MouseEvent e) {
                if (!e.isPopupTrigger()) return;
                int i = results.locationToIndex(e.getPoint());
                if (i < 0 || !results.getCellBounds(i, i).contains(e.getPoint())) return;
                if (!results.isSelectedIndex(i)) results.setSelectedIndex(i);
                else if (results.getSelectionModel() instanceof DefaultListSelectionModel)
                    ((DefaultListSelectionModel)results.getSelectionModel()).moveLeadSelectionIndex(i);
                Hit hit = selected;
                JPopupMenu menu = new JPopupMenu();
                JMenuItem item = menu.add("打开文件");
                item.setEnabled(allowed(selected));
                item.addActionListener(event -> { if (hit == selected) launch(false); });
                menu.add("打开所在位置").addActionListener(event -> { if (hit == selected) launch(true); });
                menu.add("复制文件路径").addActionListener(event -> { if (hit == selected) copyPath(); });
                DeskActions.appendFileActions(menu);
                menu.show(results, e.getX(), e.getY());
            }

            public void mousePressed(MouseEvent e) { popup(e); }
            public void mouseReleased(MouseEvent e) { popup(e); }

            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() != 2 || !SwingUtilities.isLeftMouseButton(e)) return;
                int i = results.locationToIndex(e.getPoint());
                if (i >= 0 && results.getCellBounds(i, i).contains(e.getPoint()))
                    openHit(results.getModel().getElementAt(i), false, null);
            }
        });
        results.getInputMap().put(KeyStroke.getKeyStroke("ENTER"), "open");
        results.getActionMap().put("open", new AbstractAction(){

            public void actionPerformed(ActionEvent e) {
                launch(false);
            }
        });
        JPanel cards = new JPanel(new CardLayout());
        cards.setOpaque(false);
        cards.add(scroll(results), "data");
        JPanel empty = new JPanel(new GridBagLayout());
        empty.setOpaque(false);
        JPanel center = pane(0, 14);
        tip = label("试试其他关键词", 17, true, ink);
        tip.setHorizontalAlignment(0);
        center.add(tip, "North");
        JPanel quick = row(8);
        for (String s : new String[]{"合同", "采购", "发票"}) quick.add(new Btn(s, 1, ()->{
            input.setText(s);
            resetFilters();
            submit();
        }));
        JPanel actions = new JPanel(new GridBagLayout());
        actions.setOpaque(false);
        JPanel shortcuts = pane(0, 8);
        shortcuts.add(quick, "North");
        shortcuts.add(helpAction = new Btn("改用精确片段", 1, DeskUI::changeScope), "South");
        actions.add(shortcuts);
        center.add(actions);
        searchHint = label("", 12, false, hint);
        searchHint.setHorizontalAlignment(SwingConstants.CENTER);
        center.add(searchHint, "South");
        empty.add(center);
        cards.add(empty, "none");
        left.add(cards);
        Card side = new Card(18, paper, edge, 14);
        JPanel top = pane(0, 8);
        JPanel navigator = pane(4, 0);
        navigator.add(readerLabel = label("正文预览", 13, true, blue));
        JPanel find = row(4);
        find.add(matchesLabel = label("", 12, false, blue));
        matchesLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        matchesLabel.getAccessibleContext().setAccessibleName("查看命中位置");
        matchesLabel.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                if (SwingUtilities.isLeftMouseButton(event)) MatchLocations.openList();
            }
        });
        find.add(previous = new Btn("↑", 0, () -> moveMatch(-1)));
        find.add(following = new Btn("↓", 0, () -> moveMatch(1)));
        previous.setToolTipText("上一个命中位置  Shift + F3");
        following.setToolTipText("下一个命中位置  F3");
        for (Btn b : new Btn[]{previous, following}) {
            b.setPreferredSize(new Dimension(30, 26));
            b.getAccessibleContext().setAccessibleName(b.getToolTipText());
        }
        navigator.add(find, "East");
        top.add(navigator, "North");
        title = label("", 16, true, ink);
        top.add(title);
        where = label("", 12, false, hint);
        top.add(where, "South");
        top.setBorder(new EmptyBorder(0, 0, 8, 0));
        side.add(top, "North");
        content = new JTextArea();
        content.setEditable(false);
        content.setFont(font(14, false));
        content.setLineWrap(true);
        content.setWrapStyleWord(true);
        content.setBackground(paper);
        content.setForeground(ink);
        content.setCaretColor(ink);
        content.setSelectionColor(tint);
        content.setSelectedTextColor(ink);
        content.setBorder(new EmptyBorder(5, 0, 0, 7));
        side.add(PreviewCenter.wrap(scroll(content)));
        JPanel bottom = row(5);
        bottom.setBorder(new EmptyBorder(8, 0, 0, 0));
        open = new Btn("打开文件", 2, ()->launch(false));
        folder = new Btn("所在位置", 1, ()->launch(true));
        bottom.add(open);
        bottom.add(folder);
        scan = new Btn("OCR", 1, ()->manual());
        scan.setToolTipText("本地识别当前图片，或选择 PDF 页码。失败项目可在设置中心重试。");
        bottom.add(scan);
        for (Btn b : new Btn[]{open, folder, scan}) b.setBorder(new EmptyBorder(9, 10, 9, 10));
        side.add(bottom, "South");
        left.setMinimumSize(new Dimension(385, 150));
        side.setMinimumSize(new Dimension(310, 150));
        split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, side);
        split.setBorder(null);
        split.setBackground(bg);
        split.setDividerSize(14);
        split.setResizeWeight(0.57);
        split.setContinuousLayout(true);
        split.setUI(new javax.swing.plaf.basic.BasicSplitPaneUI(){

            public javax.swing.plaf.basic.BasicSplitPaneDivider createDefaultDivider() {
                return new javax.swing.plaf.basic.BasicSplitPaneDivider(this){

                    public void paint(Graphics g) {
                        g.setColor(bg);
                        g.fillRect(0, 0, getWidth(), getHeight());
                        g.setColor(edge);
                        g.fillRoundRect(5, getHeight() / 2 - 15, 4, 30, 4, 4);
                    }
                };
            }
        });
        split.setBorder(new EmptyBorder(0, 0, 0, 0));
        main.add(split);
        info = label("", 12, false, hint);
        main.add(info, "South");
        main.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "hide");
        main.getActionMap().put("hide", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (cfg.closeToTray) WakeSupport.closeWindow();
                else frame.setExtendedState(frame.getExtendedState() | Frame.ICONIFIED);
            }
        });
        main.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("control COMMA"), "preferences");
        main.getActionMap().put("preferences", new AbstractAction(){

            public void actionPerformed(ActionEvent e) {
                options();
            }
        });
        main.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("control K"), "focus");
        main.getActionMap().put("focus", new AbstractAction(){

            public void actionPerformed(ActionEvent e) {
                input.requestFocusInWindow();
                input.selectAll();
            }
        });
        bindSearch(main, "control G", MatchLocations::openList);
        bindSearch(main, "control D", QueryPanel::bookmark);
        bindSearch(main, "control H", () -> QueryPanel.library(true));
        bindSearch(main, "control L", QueryPanel::filters);
        bindSearch(main, "control J", () -> { if (!querying && continuation != null && !busy) submit(true); });
        bindSearch(main, "F3", () -> moveMatch(1));
        bindSearch(main, "shift F3", () -> moveMatch(-1));
        bindSearch(main, "control shift C", () -> DeskActions.clipboard(true));
        bindSearch(main, "control ENTER", () -> launch(true));
        bindSearch(main, "control F", () -> { showPreview(); PreviewCenter.find(); });
        bindSearch(main, "F11", () -> { showPreview(); PreviewCenter.fullScreen(); });
        bindSearch(main, "control shift P", () -> { showPreview(); PreviewCenter.detachOrDock(); });
        bindSearch(main, "alt P", DeskUI::togglePreview);
        bindSearch(main, "control T", DeskTabs::add);
        bindSearch(main, "control W", DeskTabs::closeCurrent);
        bindSearch(main, "control PAGE_DOWN", () -> DeskTabs.cycle(1));
        bindSearch(main, "control PAGE_UP", () -> DeskTabs.cycle(-1));
        bindSearch(main, "control shift L", FilterPresets::showList);
        bindSearch(main, "control shift E", DeskActions::export);
        bindSearch(main, "control shift Q", QuickSearch::show);
        frame.setContentPane(main);
        frame.validate();
        split.setDividerLocation((int)((frame.getWidth() - 88) * (cfg.layout == 1 ? 0.66 : cfg.layout == 2 ? 0.43 : 0.56)));
        showHits();
        input.requestFocusInWindow();
        frame.repaint();
    }

    static JComboBox<String> compact(int value, String[] choices, int width, String hintText) {
        JComboBox<String> combo = DeskSettings.pick(value, choices);
        combo.setPreferredSize(new Dimension(width + Math.max(0, cfg.scale) * 6, 36));
        combo.getAccessibleContext().setAccessibleName(hintText);
        combo.setToolTipText(hintText);
        return combo;
    }

    private static void bindSearch(JComponent target, String key, Runnable action) {
        bind(target, key, action);
        // Focused text component shortcuts (for example Ctrl+H) win over window bindings.
        for (JComponent child : new JComponent[]{input, content, results}) {
            child.getInputMap().put(KeyStroke.getKeyStroke(key), key);
            child.getActionMap().put(key, target.getActionMap().get(key));
        }
    }

    static void bind(JComponent target, String key, Runnable action) {
        target.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key), key);
        target.getActionMap().put(key, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { action.run(); }
        });
    }

    static void copyPath() {
        if (selected == null) return;
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                new java.awt.datatransfer.StringSelection(selected.path), null);
            meta.setText("已复制文件路径");
        } catch (IllegalStateException ex) { meta.setText("剪贴板正在使用，请重试"); }
    }

    static void stats() {
        String autoMode = autoPaused ? "自动更新已暂停" : monitor != null && monitor.offline ? "监控不可用" :
            cfg.watch ? "监控已开启" : cfg.interval == 0 ? "手动更新" : "每 " + cfg.interval + " 分钟";
        String stats = String.format("索引记录  %,d    ·    %s / %,d MiB    ·    %s    ·    OCR %s    ·    %s",
            total, LibraryStatus.size(indexSize), cfg.limit, autoMode, OcrBackground.label(), WakeSupport.label());
        if (SharePanel.activeSession()) stats = "共享中    ·    " + stats;
        info.setText(busy ? stage + (IndexThrottle.isSlowed() ? "    ·    系统忙，已降速" : "") : stats);
        info.setToolTipText(" " + info.getText());
        long now = System.currentTimeMillis();
        String stamp = scheduleState == null ? lastUpdate : scheduleState.label(cfg, now, autoPaused);
        syncLabel.setText(busy ? "" : stamp);
        syncLabel.setForeground(!busy && scheduleState != null && (autoPaused || scheduleState.interrupted
                || scheduleState.failures > 0 || scheduleState.due(cfg, now)) ? blue : hint);
        syncLabel.setToolTipText(" " + scheduleDetail() + (lastUpdate.isEmpty() ? "" : "    ·    " + lastUpdate));
    }

    static void togglePreview() {
        if (previewHidden) { showPreview(); return; }
        priorDivider = split.getDividerLocation();
        previewHidden = true;
        PreviewCenter.release();
        split.getRightComponent().setVisible(false);
        split.setDividerSize(0);
        split.setDividerLocation(1.0);
        DeskActions.previewLabel();
        split.revalidate();
    }

    static void showPreview() {
        if (!previewHidden) return;
        previewHidden = false;
        split.getRightComponent().setVisible(true);
        split.setDividerSize(14);
        split.setDividerLocation(Math.min(priorDivider, Math.max(385, split.getWidth() - 325)));
        DeskActions.previewLabel();
        split.revalidate();
        preview(selected);
    }

    static void populateRoots() {
        boolean old = updatingPickers;
        updatingPickers = true;
        try {
            DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>();
            model.addElement("所有目录");
            for (File dir : cfg.dirs) {
                boolean duplicate = cfg.dirs.stream().anyMatch(other -> !other.equals(dir)
                        && other.getName().equalsIgnoreCase(dir.getName()));
                model.addElement(duplicate || dir.getName().isEmpty() ? dir.getPath() : dir.getName());
            }
            if (folderScope < 0 || folderScope > cfg.dirs.size()) folderScope = 0;
            if (subfolder != null) model.addElement("子目录 · " + subfolder.getName());
            scopePicker.setModel(model);
            scopePicker.setSelectedIndex(subfolder == null ? folderScope : model.getSize() - 1);
            scopeTip();
        } finally { updatingPickers = old; }
    }

    static File selectedRoot() {
        if (subfolder != null) return subfolder;
        return folderScope > 0 && folderScope <= cfg.dirs.size() ? cfg.dirs.get(folderScope - 1) : null;
    }

    static void scopeTip() {
        File root = selectedRoot();
        if (scopePicker != null) scopePicker.setToolTipText(root == null ? "筛选索引目录" : " " + root.getPath());
    }

    static void refreshFilterButton() {
        if (filterButton == null) return;
        filterButton.setText(advancedFilters.active() ? "已筛选" : "筛选");
        filterButton.mode = advancedFilters.active() ? 1 : 0;
        filterButton.setToolTipText("按路径、扩展名、大小和排除词筛选   Ctrl + L");
        filterButton.repaint();
    }

    static void applyScope() {
        DeskActions.reset();
        continuation = null;
        refreshFilterButton();
        if (advancedFilters != displayedFilters || !last.equals(input.getText().trim())) {
            hits.clear();
            last = notice = "";
        }
        showHits();
        submit();
    }

    static void resetFilters() {
        updatingPickers = true;
        try {
            folderScope = age = filter = 0;
            subfolder = null;
            advancedFilters = QueryFilters.EMPTY;
            continuation = null;
            refreshFilterButton();
            if (scopePicker != null) populateRoots();
            scopeTip();
            agePicker.setSelectedIndex(0);
        } finally { updatingPickers = false; }
    }

    static boolean hasFilters() {
        return subfolder != null || filter != 0 || age != 0 || folderScope != 0 || advancedFilters.active();
    }

    static void changeScope() {
        if (hasFilters()) {
            resetFilters();
            applyScope();
        } else modePicker.setSelectedIndex(Config.FRAGMENT);
    }

    private static boolean replacingRows;

    static void showHits() { showHits(false); }

    static void showHits(boolean keepSelection) {
        List<String> marked = new ArrayList<>();
        if (keepSelection) for (Hit hit : results.getSelectedValuesList()) marked.add(hit.path);
        showTabRows(marked, keepSelection && selected != null ? selected.path : null, keepSelection);
    }

    static void showTabRows(List<String> marked, String leadPath, boolean keepPreview) {
        stats();
        tip.setText(busy ? "正在处理本地文档" : last.isEmpty() ? "从本地文档中查找内容" :
            hits.isEmpty() ? "没有找到匹配内容" : "当前筛选条件下没有结果");
        String[] suggestions = {"查找编号中段？试试「精确片段」", "按原文核对编号、标点和中文片段",
            "可组合 AND、OR 和通配符", "根据内容选择连续词组或精确片段",
            "例如 [A-Z]{2}-[0-9]{4}，不匹配空文本", "用空格分隔必含词，减号后写排除词",
            "输入全拼或首字母，例如 cght", "允许一个错字、漏字、多字或相邻换位"};
        searchHint.setText(busy ? "可输入关键词，完成后搜索" : suggestions[searchMode]);
        ArrayList<Hit> show = new ArrayList<>();
        int[] ct = new int[types.length];
        long cutoff = age == displayedAge ? displayedCutoff : QueryFilters.cutoff(age, System.currentTimeMillis());
        File scope = selectedRoot();
        for (Hit h : hits) {
            if (h.time < cutoff || (scope != null && !new File(h.path).toPath().startsWith(scope.toPath()))) continue;
            ct[0]++;
            ct[h.kind]++;
            if (filter == 0 || filter == h.kind) show.add(h);
        }
        if (sort == 1) show.sort((a,b) -> Long.compare(b.time, a.time));
        else if (sort == 2) show.sort((a,b) -> a.name.compareToIgnoreCase(b.name));
        else if (sort == 3) show.sort((a,b) -> Long.compare(b.kb, a.kb));
        else if (sort == 4) show.sort((a,b) -> Integer.compare(b.matchCount, a.matchCount));
        else if (!last.isEmpty()) SearchRank.sort(show, last);
        for (int i = 0; i < 6; i++) {
            Btn b = chips.get(i);
            b.mode = filter == i ? 1 : 0;
            b.setText(types[i] + (!hits.isEmpty() && (filter == 0 || filter == i) ? "  " + ct[i] : ""));
            b.repaint();
        }
        updatingPickers = true;
        try {
            String[] labels = new String[types.length];
            for (int i = 0; i < types.length; i++) labels[i] = chips.get(i).getText();
            typePicker.setModel(new DefaultComboBoxModel<>(labels));
            typePicker.setSelectedIndex(filter);
        } finally { updatingPickers = false; }
        boolean filtered = hasFilters();
        boolean canContinue = continuation != null && last.equals(input.getText().trim());
        nextBatch.setVisible(canContinue && !busy && !querying);
        if (canContinue && show.isEmpty()) tip.setText("这批暂无匹配，可继续核验");
        helpAction.setVisible(!busy && !last.isEmpty() && (filtered || searchMode == Config.PHRASE));
        helpAction.setText(filtered ? "清除筛选条件" : "改用精确片段");
        meta.setText(last.isEmpty() ? "搜索结果" : show.size() + " 个结果    ·    " + status);
        meta.setToolTipText(" " + meta.getText());
        detail.setVisible(!notice.isEmpty());
        detail.setText(notice);
        detail.setToolTipText(" " + notice);
        List<Hit> visible = DeskActions.visible(show);
        // A supplement may arrive while the user is reading an original page or selecting files.
        // Keep both the lead and the selection. Do not unload and reload an unchanged preview.
        Set<String> paths = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        paths.addAll(marked);
        int lead = -1;
        replacingRows = true;
        try {
            results.setListData(visible.toArray(new Hit[0]));
            if (!paths.isEmpty()) {
                int[] rows = new int[visible.size()];
                int n = 0;
                for (int i = 0; i < visible.size(); i++) {
                    Hit h = visible.get(i);
                    if (paths.contains(h.path)) {
                        rows[n++] = i;
                        if (h.path.equalsIgnoreCase(leadPath)) lead = i;
                    }
                }
                if (n > 0) {
                    results.setSelectedIndices(Arrays.copyOf(rows, n));
                    if (lead < 0) lead = rows[0];
                    if (results.getSelectionModel() instanceof DefaultListSelectionModel)
                        ((DefaultListSelectionModel)results.getSelectionModel()).moveLeadSelectionIndex(lead);
                }
            }
            if (lead < 0 && !visible.isEmpty()) results.setSelectedIndex(lead = 0);
        } finally { replacingRows = false; }
        DeskActions.selectionChanged();
        Container cards = results.getParent().getParent().getParent();
        ((CardLayout)cards.getLayout()).show(cards, visible.isEmpty() ? "none" : "data");
        Hit target = lead < 0 ? null : visible.get(lead);
        if (!keepPreview || target == null || selected != target) preview(target);
        if (lead >= 0) results.ensureIndexIsVisible(lead);
    }

    static void searching(boolean on) {
        querying = on;
        searchButton.setText(on ? "  停止  " : "  搜索  ");
    }

    static void searchOrCancel() {
        if (!querying) { submit(); return; }
        ++request;
        DeskTabs.cancel();
        searching(false);
        nextBatch.setVisible(continuation != null && last.equals(input.getText().trim()));
        meta.setText(last.isEmpty() ? "已停止搜索" : "已停止搜索，保留已有结果");
        if (notice.startsWith("正在继续核验") || notice.contains("正在继续核验，"))
            detail.setText(notice = continuation == null ? "已停止" : "已停止，按 Ctrl + J 继续核验");
        input.requestFocusInWindow();
    }

    static void submit() { submit(false); }

    static void submit(boolean more) {
        DeskTabs.stopTyping();
        String term = input.getText().trim();
        if (more && (querying || busy || continuation == null || !last.equals(term))) {
            if (!busy && !querying && !term.isEmpty() && !term.equals(last)) submit();
            return;
        }
        if (busy) {
            deferredTerm = term;
            deferredMode = searchMode;
            meta.setText(term.isEmpty() ? "已取消待搜索内容" : "已排队，当前任务结束后搜索");
            return;
        }
        ++request;
        DeskTabs.cancel();
        DeskActions.resetGroups();
        if (!more) DeskActions.clearReport();
        int mode = searchMode;
        File scope = selectedRoot();
        final boolean instantQuery = DeskTabs.instant;
        final boolean restored = restoring || instantQuery;
        final int type = filter;
        final int ageAtSearch = age;
        final QueryFilters filters = advancedFilters;
        if (!more) {
            continuation = null;
            queryCutoff = QueryFilters.cutoff(age, System.currentTimeMillis());
        }
        final long cutoff = queryCutoff;
        editedAt = System.nanoTime();
        notice = "";
        nextBatch.setVisible(false);
        int limit = mode == Config.FRAGMENT || mode >= Config.REGEX
                ? FragmentSearch.MAX_LENGTH : 1024;
        if (term.isEmpty() || term.length() > limit) {
            searching(false);
            hits.clear();
            last = "";
            if (!term.isEmpty()) notice = "请缩短搜索词，当前模式最多 " + limit + " 个字符";
            showHits();
            return;
        }
        DeskTabs.Job job = DeskTabs.startQuery();
        DeskSearch.Options options = new DeskSearch.Options();
        options.smart = cfg.smartSearch && !instantQuery;
        options.autoContinue = cfg.autoContinue && !instantQuery;
        options.hanVariants = cfg.hanVariants;
        options.idVariants = cfg.idVariants;
        if (!more && options.smart) options.quick = partial -> {
            List<Hit> initial = new ArrayList<>(partial);
            invokeLater(() -> {
                if (!job.foreground() || initial.isEmpty()) return;
                last = keyword = term;
                displayedMode = Config.PHRASE;
                displayedFilters = filters;
                displayedAge = ageAtSearch;
                displayedCutoff = cutoff;
                hits = initial;
                status = "索引命中，正在补查";
                showHits();
            });
        };
        options.cursor = more ? continuation : null;
        if (mode != Config.ADVANCED) {
            options.caseSensitive = filters.sensitive;
            options.wholeWords = filters.words;
            options.exclude = filters.exclude;
        }
        if (type != 0 || age != 0 || filters.active()) {
            options.filter = (file, modified, bytes) -> filters.accept(file, modified, bytes, cutoff, type);
            options.filterKey = filters.key(type, cutoff);
        }
        final String phase = more ? "正在继续核验" : "正在搜索";
        searching(true);
        meta.setText(phase + "…");
        detail.setVisible(false);
        // Yield the single index worker after every page. This allows queued previews
        // and searches in other tabs to run before the next batch touches any files.
        final List<Hit> collected = more ? new ArrayList<>(hits) : new ArrayList<>();
        class Pages implements Runnable {
            long elapsed;
            int pages;

            void render(DeskSearch task, boolean pending) {
                boolean sameQuery = keyword.equals(term);
                searching(pending);
                last = keyword = term;
                displayedMode = task.effectiveMode;
                displayedFilters = filters;
                displayedAge = ageAtSearch;
                displayedCutoff = cutoff;
                status = MODES[displayedMode] + "   ·   " + elapsed + " ms";
                notice = task.note == null ? "" : task.note;
                if (notice.equals("智能补查新增 0 份") && task.next == null && task.totalSkipped == 0) notice = "";
                if (pending) notice = "正在继续核验，可随时停止";
                else if (notice.startsWith("本批已核验 ") && task.next != null)
                    notice = "可继续核验下一批";
                if (task.totalChecked > 0) {
                    String count = "累计核验 " + task.totalChecked + " 份";
                    if (task.totalSkipped > 0) count += "，跳过 " + task.totalSkipped + " 次";
                    notice = notice.isEmpty() ? count : count + "   ·   " + notice;
                }
                if (notice.isEmpty() && task.report.total() > 0)
                    notice = "有 " + task.report.total() + " 次跳过，点击明细核对";
                continuation = task.next;
                DeskActions.report = task.report;
                hits = pending ? new ArrayList<>(collected) : collected;
                showHits(more || pages > 1 || sameQuery && task.supplemented);
                if (!pending && !more && !restored && cfg.rememberQueries && job.wasActive()) QueryPanel.remember(term, mode);
            }

            void accept(DeskSearch task) {
                if (job.cancelled()) return;
                elapsed += task.ms;
                pages++;
                collected.addAll(task.hits);
                if (options.autoContinue && task.next != null && pages < DeskSearch.BATCHES) {
                    if (job.foreground()) render(task, true);
                    options.cursor = task.next;
                    worker.execute(this);
                } else job.finish(collected, task.next, () -> render(task, false));
            }

            public void run() {
                if (job.cancelled()) return;
                try {
                    DeskSearch task = new DeskSearch(job::cancelled);
                    int batch = pages + 1;
                    task.run(term, mode, stale, names, percent -> invokeLater(() -> {
                        if (job.foreground() && querying && batch == pages + 1)
                            meta.setText((batch == 1 ? phase : "正在核验第 " + batch + " 批") + "   " + percent + "%");
                    }), scope, options);
                    invokeLater(() -> accept(task));
                } catch (Throwable ex) {
                    invokeLater(() -> job.finish(collected, null, () -> {
                        searching(false);
                        if (!more && pages == 0) hits.clear();
                        else if (!collected.isEmpty()) hits = collected;
                        last = term;
                        continuation = null;
                        status = more || pages > 0 ? "继续核验失败，已保留原结果" : "搜索未完成";
                        notice = ex instanceof IllegalArgumentException && ex.getMessage() != null ? ex.getMessage()
                                : mode == Config.ADVANCED ? "请检查查询语法或缩短关键词"
                                : more ? "请重新提交查询" : "请检查索引状态，必要时重新更新索引";
                        showHits(true);
                    }));
                }
            }
        }
        worker.submit(new Pages());
    }

    static boolean allowed(Hit h) {
        return h != null && (h.ext.matches("PDF|DOCX?|XLSX?|PPTX?|CSV|RTF|TXT|WPS|WPT|ET|ETT|DPS|DPT|OFD|UO[FTSP]|XMIND|MM|ODT|ODS|ODP|PNG|JPE?G|BMP|GIF|TIF{1,2}|MP4|MP3")
                || FormatSupport.isArchive(h.ext) && cfg != null && cfg.archives);
    }

    // The PDF text locator accepts a plain, case-insensitive substring only.
    static boolean plainPdfLookup(Hit h) {
        return !h.ocrPreview && !h.ocrMatch && !"文件名".equals(h.source)
                && (h.markup == null || !h.markup.filename)
                && (displayedMode == Config.PHRASE || displayedMode == Config.FRAGMENT)
                && !displayedFilters.sensitive && !displayedFilters.words;
    }

    static void launch(boolean locate) {
        openHit(selected, locate, null);
    }

    static void openHit(Hit h, boolean locate, String quickTerm) {
        if (h == null || busy) return;
        int ticket = ++openRequest;
        String term = quickTerm != null ? quickTerm : h.matchTerm != null && !h.matchTerm.isEmpty() ? h.matchTerm :
            displayedMode == Config.PHRASE || displayedMode == Config.FRAGMENT ? keyword : "";
        Config cfgAtClick = cfg;
        boolean folderOnly = locate || !allowed(h);
        boolean reader = !folderOnly && h.kind == 1 && !cfgAtClick.pdfEditor.isEmpty();
        int viewed = quickTerm == null ? PreviewCenter.page(h) : 0;
        boolean textLookup = viewed <= 0 && !term.isEmpty() && (quickTerm == null ? plainPdfLookup(h)
                : !h.ocrMatch && !"文件名".equals(h.source) && (h.markup == null || !h.markup.filename));
        int pageAtClick = h.ocrMatch && cfgAtClick.ocr ? h.ocrPage : 0;
        boolean jump = reader && cfgAtClick.pdfJump && (viewed > 0 || textLookup || pageAtClick > 0);
        File file = new File(h.path);
        if (jump && quickTerm == null) meta.setText("正在定位首个 PDF 命中页…");
        worker.execute(() -> {
            if (ticket != openRequest) return;
            int recognizedPage = jump && pageAtClick > 0 && cache.containsKey(id(file)) ? pageAtClick : 0;
            opener.execute(() -> {
                if (ticket != openRequest) return;
                try {
                    if (!canRead(file)) throw new FileNotFoundException();
                    if (folderOnly) {
                        new ProcessBuilder(System.getenv("SystemRoot") + "\\explorer.exe", "/select,", file.getPath()).start();
                    } else if (reader) {
                        File exe = PdfOpen.editor(cfgAtClick.pdfEditor);
                        int page = 0;
                        if (jump && (h.time <= 0 || h.time == file.lastModified())) {
                            page = viewed > 0 ? viewed : recognizedPage;
                            if (textLookup) page = PdfOpen.findPage(file, term, () -> ticket != openRequest);
                            if (h.time > 0 && h.time != file.lastModified()) page = 0;
                        }
                        if (ticket != openRequest || cfgAtClick != cfg || !canRead(file)) return;
                        new ProcessBuilder(PdfOpen.command(exe, file, page)).directory(exe.getParentFile()).start();
                        String message = page > 0 ? "已请求打开 PDF 第 " + page + " 页" :
                                jump ? "未定位到命中页，已正常打开 PDF" : "已用 PDF-XChange 打开";
                        invokeLater(() -> { if (ticket == openRequest && h == selected) meta.setText(message); });
                    } else Desktop.getDesktop().open(file);
                } catch (Exception e) {
                    invokeLater(() -> {
                        if (ticket != openRequest) return;
                        meta.setText("打开失败");
                        JOptionPane.showMessageDialog(frame, reader ?
                            "无法打开 PDF。请检查文件位置及设置中心选择的 PDF-XChange Editor。" :
                            "文件可能已移动，或没有关联的打开程序。");
                    });
                }
            });
        });
    }

    static void moveMatch(int direction) {
        if (direction != 0 && !previewHidden && PreviewCenter.move(direction)) return;
        if (highlights.isEmpty()) return;
        highlightIndex = Math.floorMod(highlightIndex + direction, highlights.size());
        matchesLabel.setText((highlightIndex + 1) + " / " + highlights.size());
        int[] range = highlights.get(highlightIndex);
        content.setCaretPosition(range[0]);
        try {
            Highlighter highlighter = content.getHighlighter();
            if (currentHighlight != null) highlighter.removeHighlight(currentHighlight);
            currentHighlight = highlighter.addHighlight(range[0], range[1],
                new DefaultHighlighter.DefaultHighlightPainter(c(0xFFCA5C, 0xAD5B09)));
            Rectangle rect = content.modelToView(range[0]);
            if (rect != null) {
                int space = Math.max(0, content.getVisibleRect().height / 3);
                content.scrollRectToVisible(new Rectangle(rect.x, Math.max(0, rect.y - space), rect.width, rect.height + space * 2));
            }
        } catch (BadLocationException ignored) {}
    }

    static String relativeLabel(String path) {
        java.nio.file.Path target = new File(path).toPath();
        for (File root : cfg.dirs) {
            java.nio.file.Path dir = root.toPath();
            if (dir.getParent() != null && target.startsWith(dir))
                return dir.getParent().relativize(target).toString();
        }
        return path;
    }

    static void preview(Hit h) {
        int token = ++view;
        selected = h;
        if (!previewHidden) PreviewCenter.select(h, keyword, displayedMode);
        scan.setEnabled(h != null && imageFile(h.name) && !busy);
        scan.setText(h != null && h.kind == 1 ? "OCR 页码" : "OCR");
        open.setToolTipText(h != null && h.kind == 1 && !cfg.pdfEditor.isEmpty() ?
            (cfg.pdfJump && (plainPdfLookup(h) || h.ocrMatch && h.ocrPage > 0)
                    ? "尝试用 PDF-XChange 打开命中页" : "使用 PDF-XChange 打开") : "使用系统默认应用打开");
        open.setEnabled(allowed(h));
        folder.setEnabled(h != null);
        title.setText(h == null ? "选中文件查看内容" : h.name);
        title.setToolTipText(h == null ? null : htmlSafe(h.name));
        where.setText(h == null ? "" : relativeLabel(h.path));
        where.setToolTipText(h == null ? null : htmlSafe(h.path));
        content.getHighlighter().removeAllHighlights();
        currentHighlight = null;
        highlights.clear();
        highlightIndex = 0;
        previous.setEnabled(false);
        following.setEnabled(false);
        readerLabel.setText("正文预览");
        matchesLabel.setText("");
        matchesLabel.setToolTipText("点击查看命中位置和上下文，最多 250 处。Ctrl + G");
        if (h == null) {
            content.setText("自动选择   输入中文、型号或编号，自动选择检索方式\n\n精确片段   核对原文，支持标点和跨行中文\n\n多词组合   采购 合同 -草稿\n\n正则表达式   [A-Z]{2}-[0-9]{4}\n\n高级语法   4820* 或 合同 AND 采购\n\nF3 切换命中    Ctrl + L 筛选\nCtrl + D 收藏    Ctrl + H 历史");
            content.setCaretPosition(0);
            return;
        }
        if (previewHidden) { content.setText(""); return; }
        content.setText("正在读取预览…");
        String key = h.matchTerm != null && !h.matchTerm.isEmpty() ? h.matchTerm : keyword;
        int mode = displayedMode;
        worker.execute(() -> {
            if (view != token) return;
            PreviewText p = PreviewText.read(h, key, mode);
            invokeLater(() -> {
                if (view != token) return;
                readerLabel.setText(p.source);
                readerLabel.setToolTipText(" " + p.source + "   ·   " + h.size +
                        (h.matchCount > 0 ? "   ·   " + (h.countComplete ? "" : "至少 ") + h.matchCount + " 处命中" : ""));
                if (h.matchCount <= 0 && !p.ranges.isEmpty()) {
                    h.matchCount = p.ranges.size();
                    h.countComplete = false;
                    results.repaint();
                }
                content.setText(p.text);
                content.setCaretPosition(0);
                for (int[] range : p.ranges) {
                    try {
                        content.getHighlighter().addHighlight(range[0], range[1],
                            new DefaultHighlighter.DefaultHighlightPainter(mark));
                        highlights.add(range);
                    } catch (BadLocationException ignored) {}
                }
                previous.setEnabled(highlights.size() > 1);
                following.setEnabled(highlights.size() > 1);
                moveMatch(0);
            });
        });
    }

    static String htmlSafe(String s) {
        return " " + s;
    }
    static Btn scan;
    static Btn updateButton;
    static javax.swing.Timer auto;
    static IndexSchedule scheduleState;
    private static long statusMinute;

    static String scheduleDetail() {
        return scheduleState == null ? "更新后可查看最近核对时间" :
                scheduleState.detail(cfg, System.currentTimeMillis(), autoPaused);
    }
    static volatile boolean settings = false;
    static volatile boolean querying = false;

    static FolderMonitor monitor;
    static boolean autoPaused;
    private static long retryMonitor;

    private static void connectMonitor() {
        if (monitor != null) monitor.close();
        monitor = cfg.watch && !cfg.dirs.isEmpty() ? new FolderMonitor(cfg) : null;
        retryMonitor = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
    }

    private static boolean focusIdle() {
        return editedAt != 0 && System.nanoTime() - editedAt >= TimeUnit.MINUTES.toNanos(10);
    }

    static void schedule() {
        OcrBackground.schedule();
        if (auto != null) { auto.stop(); auto = null; }
        // Rules and roots require a restart. Saving a theme or interval must not
        // discard pending file events or start another full directory check.
        if ((cfg.watch && !cfg.dirs.isEmpty()) != (monitor != null)) connectMonitor();
        if (cfg.dirs.isEmpty() || (cfg.interval == 0 && monitor == null)) {
            autoPaused = false;
            return;
        }
        if (editedAt == 0) editedAt = System.nanoTime();
        auto = new javax.swing.Timer(monitor == null ? 15000 : 2000, e -> {
            if (monitor != null && monitor.offline) {
                if (!busy && !settings && System.nanoTime() - retryMonitor >= 0) connectMonitor();
                stats();
            }
            if (busy || DeskTabs.anyQuery() || QuickSearch.visible() || PreviewCenter.detached()
                    || settings || autoPaused || cfg.dirs.isEmpty() || scheduleState == null) return;
            long wall = System.currentTimeMillis();
            if (scheduleState.backingOff(wall)) return;
            long now = System.nanoTime();
            boolean timed = scheduleState.due(cfg, wall);
            boolean quick = !timed && monitor != null && monitor.fast();
            long quiet = TimeUnit.SECONDS.toNanos(quick ? 5 : 60);
            if ((frame.isFocused() && !focusIdle()) || (editedAt != 0 && now - editedAt < quiet)) return;
            if (timed || (monitor != null && monitor.due(now))) refresh(true, !timed, false);
        });
        auto.start();
    }

    static void options() {
        if (busy || settings) return;
        QuickSearch.hide();
        if (querying) searchOrCancel();
        settings = true;
        try {
            new DeskSettings().box.setVisible(true);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(frame, "无法打开设置  " + e.getMessage());
        } finally {
            settings = false;
        }
    }

    static void begin(String action) {
        DeskTabs.invalidate();
        DeskActions.reset();
        QuickSearch.hide();
        stop = space = false;
        stage = action;
        busy = true;
        continuation = null;
        nextBatch.setVisible(false);
        request++;
        view++;
        searching(false);
        deferredTerm = null;
        updateButton.setText("停止任务");
        stats();
    }

    static void done(String message) {
        busy = false;
        updateButton.setText("更新索引");
        stats();
        meta.setText(message);
        if (deferredTerm != null && !deferredTerm.isEmpty() && deferredTerm.equals(input.getText().trim())
                && deferredMode == searchMode) submit();
        deferredTerm = null;
    }

    static void manual() {
        if (selected == null || busy) return;
        if (!cfg.ocr) {
            options();
            return;
        }
        Hit h = selected;
        String pages = h.kind == 1 ? LibraryTools.pages() : "";
        if (pages == null || busy || selected != h) return;
        begin("正在本机识别  " + h.name);
        worker.submit(()->{
            try {
                OcrSession.Report report = new OcrSession.Report();
                String text = recognize(new File(h.path), pages, report);
                indexSize = LibraryStatus.used();
                invokeLater(()->{
                    if (!text.isEmpty() || h.ocrMatch) {
                        h.preview = h.inline = h.matchTerm = null;
                        h.markup = null;
                        h.ocrPage = h.matchCount = 0;
                        h.countComplete = h.ocrMatch = false;
                        h.ocrPreview = true;
                        h.source = "OCR";
                        results.repaint();
                    }
                    done(report.status(text));
                    preview(selected);
                });
            } catch (Throwable e) {
                invokeLater(()->{
                    done("识别未完成");
                    if (!stop && frame.isShowing()) JOptionPane.showMessageDialog(frame, e instanceof IOException ? e.getMessage() : "此文件无法识别，请检查格式与可用内存。");
                });
            }
        });
    }

    static void refresh() { refresh(false); }

    static void refresh(boolean background) { refresh(background, false, false); }

    static void refresh(boolean background, boolean changedOnly, boolean repair) {
        if (cfg.dirs.isEmpty()) {
            if (!background) options();
            return;
        }
        if (busy) {
            if (background) return;
            stop = true;
            stage = "正在请求停止，请等待当前文件处理结束";
            stats();
            return;
        }
        IndexDelta pending = monitor == null ? null : monitor.beginUpdate();
        final IndexSchedule previous = scheduleState;
        autoPaused = false;
        begin(repair ? "正在修复索引" : "正在准备增量更新");
        hits.clear();
        final String previousQuery = last;
        last = notice = "";
        showHits();
        meta.setText("正在核对工作目录…");
        worker.submit(() -> {
            long started = System.nanoTime();
            boolean success = false;
            boolean began = false;
            IndexSchedule clock = previous != null ? previous :
                IndexSchedule.load(cfg, System.currentTimeMillis(), LibraryStatus.interrupted(), active.size() == cfg.dirs.size());
            boolean reconcile = clock.interrupted || clock.failures > 0;
            int ok = 0, fail = 0;
            boolean ocrFull = false;
            String message;
            String action;
            try {
                guard();
                check();
                LibraryStatus.begin();
                began = true;
                if (repair) repair();
                else if (background && !reconcile) updateScheduled(changedOnly ? pending : null);
                else update();
                check();
                stage = "正在核对索引和文件名";
                coverage(!repair && background ? appliedDelta : null);
                if (cfg.ocrIdle && cfg.ocr && !queue.isEmpty()) {
                    OcrBackground.enqueue(queue);
                    queue.clear();
                }
                for (File f : queue) {
                    check();
                    stage = "正在本机识别  " + (ok + fail + 1) + " / " + queue.size();
                    try {
                        recognizeQueued(f);
                        ok++;
                    } catch (OcrCapacity full) {
                        ocrFull = true;
                        break;
                    } catch (Exception e) {
                        check();
                        fail++;
                    }
                }
                check();
                boolean partial = !repair && background && appliedDelta != null;
                action = repair ? "已修复" : partial && changedOnly && pending != null ? "局部更新" :
                        partial ? "已核对变更日志" : "已更新";
                message = (partial ? "已核对 " + appliedDelta.files.size() + " 个文件变动" : action + " " + rootsDone + " 个目录") +
                    (indexWarnings == 0 ? "" : "  ·  解析警告 " + indexWarnings) +
                    (ok + fail == 0 ? "" : "  ·  OCR 已检查 " + (ok + fail) + " 份，失败 " + fail + " 份");
                if (ocrFull) {
                    action += "  ·  OCR 缓存已满";
                    message += "  ·  OCR 缓存已满，本批已停止，原有结果已保留";
                }
                success = true;
            } catch (Throwable e) {
                action = space ? "空间不足" : stop ? "已停止" : "未完成";
                message = space ? "触发空间保护，请检查存储与资源" :
                    stop ? "更新已停止，可再次点击更新索引继续" :
                    e instanceof IOException ? e.getMessage() : "更新未完成，请检查目录或内存";
                if (message == null || message.trim().isEmpty()) message = "更新未完成，请检查目录与可用空间";
            } finally {
                if (!success) IndexJournal.abort();
                queue.clear();
            }

            int n = total;
            try { n = Math.max(0, count() - stale.size() + names.size()); }
            catch (Exception ignored) {}
            if (began && !LibraryStatus.record(action, rootsDone, n, names.size(), indexWarnings, ok, fail,
                    System.nanoTime() - started)) message += "  ·  摘要写入失败";
            // A whole-scope USN replay also counts, even when it found zero changes.
            // A small WatchService-only batch must never starve the daily check.
            final boolean paused = !success && (stop || space) && (monitor != null || cfg.interval > 0);
            final IndexSchedule latestSchedule = clock.finish(System.currentTimeMillis(), success,
                    !changedOnly || pending == null || appliedDelta == null, paused);
            if (!latestSchedule.saved()) message += "  ·  未能保存更新进度";
            final int newCount = n;
            final String result = message;
            final boolean complete = success;
            final String latest = began ? LibraryStatus.mostRecent() : action;
            final long b = LibraryStatus.used();
            invokeLater(() -> {
                if (monitor != null) monitor.endUpdate(complete, System.nanoTime());
                if (complete && monitor != null && monitor.offline) connectMonitor();
                scheduleState = latestSchedule;
                autoPaused = paused;
                total = newCount;
                indexSize = b;
                lastUpdate = latest;
                // Don't search unsubmitted edits or put a cleared query back in history on refresh.
                boolean resume = deferredTerm == null && complete && !previousQuery.isEmpty()
                        && previousQuery.equals(input.getText().trim());
                if (resume) {
                    deferredTerm = previousQuery;
                    deferredMode = searchMode;
                }
                restoring = resume;
                try { done(result); } finally { restoring = false; }
                if (!complete) {
                    detail.setVisible(true);
                    detail.setText(autoPaused ? "自动更新已暂停，请手动更新重试" :
                            cfg.watch || cfg.interval > 0 ? scheduleDetail() : "可继续搜索，重新更新后核对文件变化");
                    meta.setToolTipText(" " + result);
                }
            });
        });
    }

    static RandomAccessFile handle;
    static FileLock lock;

    static void window(boolean visible) {
        frame = new JFrame(TITLE);
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter(){

            public void windowClosing(WindowEvent e) {
                WakeSupport.closeWindow();
            }
        });
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        frame.setMinimumSize(new Dimension(835, 540));
        frame.setSize(Math.min(1170, screen.width - 36), Math.min(770, screen.height - 36));
        frame.setLocationRelativeTo(null);
        make();
        BufferedImage ico = new BufferedImage(42, 42, BufferedImage.TYPE_INT_ARGB);
        JLabel g = icon(42, true);
        g.setSize(42, 42);
        g.paint(ico.getGraphics());
        frame.setIconImage(ico);
        if (visible) {
            frame.setVisible(true);
            input.requestFocusInWindow();
        } else {
            frame.addNotify();
            frame.validate();
        }
    }

    static boolean startInTray(Config config, boolean settingsFirst, String directory, boolean show) {
        return config.startHidden && !settingsFirst && directory == null && !show;
    }

    public static void main(String[] args) {
        try {
            Files.createDirectories(home.toPath());
            String directory = null;
            for (String arg : args) if (arg.startsWith(FolderRequests.ARG)) directory = FolderRequests.decode(arg);
            final String folderArg = directory;
            boolean login = Arrays.asList(args).contains("--login");
            handle = new RandomAccessFile(new File(home, "run.lock"), "rw");
            for (int i = 0; i < 20 && lock == null; i++) {
                lock = handle.getChannel().tryLock();
                // A delayed sign-in launch must never interrupt an existing session.
                if (lock == null && login) return;
                if (lock == null && folderArg != null) { FolderRequests.post(folderArg); return; }
                if (lock == null) Thread.sleep(150);
            }
            if (lock == null && WakeSupport.requestExisting()) return;
            if (lock == null) throw new IOException("搜索窗口已打开，请从任务栏切换。");
            init();
            dark = cfg.dark;
            searchMode = cfg.searchMode;
            lastUpdate = LibraryStatus.mostRecent();
            scheduleState = IndexSchedule.load(cfg, System.currentTimeMillis(), LibraryStatus.interrupted(),
                    active.size() == cfg.dirs.size() && loadWarnings == 0);
            extra = new File(base, "names.tsv");
            absent = new File(base, "absent.txt");
            readNames();
            total = Math.max(0, count() - stale.size() + names.size());
            indexSize = LibraryStatus.used();
            boolean optionsFirst = cfg.dirs.isEmpty() || Arrays.asList(args).contains("settings");
            boolean hidden = startInTray(cfg, optionsFirst, folderArg, Arrays.asList(args).contains("--show"));
            SwingUtilities.invokeAndWait(()->{
                window(!hidden);
                {
                    WakeSupport.start();
                    if (optionsFirst) invokeLater(()->options());
                    else if (folderArg != null) invokeLater(() -> FolderRequests.openDirectory(folderArg));
                    schedule();
                    PortableUpdates.schedule();
                    IdleMemory.start();
                    new javax.swing.Timer(1200, (e)->{
                        WakeSupport.receiveRequest();
                        FolderRequests.receive();
                        long minute = System.currentTimeMillis() / 60000L;
                        if (busy || minute != statusMinute || info.getText().startsWith("共享中") != SharePanel.activeSession()) stats();
                        statusMinute = minute;
                    }).start();
                    if (cfg.dirs.isEmpty()) meta.setText("打开设置中心，添加本地文件夹");
                    else if (loadWarnings > 0) meta.setText("部分旧索引无法加载，请检查并更新索引");
                    else if (active.size() < cfg.dirs.size()) meta.setText("有目录尚未建索引，请点击右上角「更新索引」");
                }
            });
        } catch (Throwable e) {
            e.printStackTrace();
            JOptionPane.showMessageDialog(null, e instanceof IOException ? e.getMessage() : "无法打开索引，请检查可用空间和目录。");
            System.exit(1);
        }
    }
}
