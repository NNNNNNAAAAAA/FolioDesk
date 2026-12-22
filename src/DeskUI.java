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
    static long indexSize;
    static boolean exact = true;
    static boolean recent = false;
    static boolean busy = false;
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
    static Set<String> stale = new HashSet<>();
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
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            public java.nio.file.FileVisitResult visitFile(java.nio.file.Path path, java.nio.file.attribute.BasicFileAttributes a) {
                if (!a.isRegularFile() || a.isSymbolicLink()) return java.nio.file.FileVisitResult.CONTINUE;
                if (stop) return java.nio.file.FileVisitResult.TERMINATE;
                String s = path.toString();
                if (!cfg.accepts(s)) return java.nio.file.FileVisitResult.CONTINUE;
                if (cfg.ocr && queue.size() < cfg.batch && a.size() < 50 * MB && imageFile(s) && !cache.containsKey(id(path.toFile()))) queue.add(path.toFile());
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
        Files.write(extra.toPath(), missing, StandardCharsets.UTF_8);
        names = missing;
        Files.write(absent.toPath(), seen, StandardCharsets.UTF_8);
        stale = seen;

        Files.write(new File(base, "stats.txt").toPath(), ((count() - stale.size() + names.size()) + "\t" + (bytes(dir) + extra.length()) + "\t" + System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
    }

    static void addNames(List<Hit> found, String term) throws Exception {
        if (names.isEmpty()) return;
        String key = term.toLowerCase(Locale.ROOT);
        for (String row : names) {
            int end = row.indexOf('\t');
            if (end < 0 || !row.substring(row.lastIndexOf('\\') + 1, end).toLowerCase(Locale.ROOT).contains(key)) continue;
            found.add(new Hit(row.split("\t")));
        }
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

        Hit(Object d) throws Exception {
            doc = d;
            name = "" + call(d, "getFilename");
            path = new File("" + call(d, "getPathStr")).getPath();
            Object dt = call(d, "getLastModified");
            time = dt instanceof Date ? ((Date)dt).getTime() : 0;
            finish(((Number)call(d, "getSizeInKB")).longValue());
        }

        Hit(String[] fields) {
            path = fields[0];
            name = new File(path).getName();
            time = Long.parseLong(fields[1]);
            finish(Long.parseLong(fields[2]));
        }

        void finish(long kb) {
            int dot = name.lastIndexOf('.');
            ext = dot < 0 ? "" : name.substring(dot + 1).toUpperCase(Locale.ROOT);
            kind = ext.equals("PDF") ? 1 : ext.matches("XLS[XMB]?|CSV|ET|ODS") ? 2 : ext.matches("DOC[XM]?|RTF|TXT|WPS|ODT|MD") ? 3 : ext.matches("PPT[XM]?|DPS|ODP") ? 4 : 5;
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
            a.drawString(fit(a.getFontMetrics(), h.name, w - 168, false), 66, 29);
            a.setFont(font(12, false));
            a.setColor(hint);
            String path = new File(h.path).getParent();
            if (path != null) a.drawString(fit(a.getFontMetrics(), path, w - 168, true), 66, 51);
            a.drawString(h.date, w - 14 - a.getFontMetrics().stringWidth(h.date), 29);
            a.drawString(h.size, w - 14 - a.getFontMetrics().stringWidth(h.size), 51);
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
        bg = c(15922682, 1054498);
        paper = c(16777215, 1647409);
        ink = c(1648957, 15134199);
        hint = c(6320523, 10465220);
        edge = c(14476270, 3424854);
        blue = c(2710486, 8432383);
        tint = c(15397119, 2438736);
        mark = c(16769931, 7625238);
        String keep = input == null ? "" : input.getText();
        JPanel main = pane(0, 18);
        main.setOpaque(true);
        main.setBackground(bg);
        main.setBorder(new EmptyBorder(24, 28, 20, 28));
        JPanel upper = pane(0, 18);
        JPanel head = pane(15, 0);
        JPanel identity = pane(0, 3);
        identity.add(label("FolioDesk", 20, true, ink), "Center");
        identity.add(label("DocFetcher     /     " + (cfg.dirs.size() == 1 ? cfg.dirs.get(0) : cfg.dirs.size() + " 个本地目录"), 12, false, hint), "South");
        head.add(icon(42, true), "West");
        head.add(identity);
        JPanel tools = row(6);
        tools.setBorder(new EmptyBorder(6, 0, 0, 0));
        tools.add(new Btn("设置中心", 1, ()->options()));
        tools.add(updateButton = new Btn(busy ? "停止任务" : "更新索引", 2, ()->refresh()));
        head.add(tools, "East");
        upper.add(head, "North");
        Card box = new Card(20, paper, edge, 10);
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
                    a.drawString("输入关键词、文件名或编号，按回车搜索", 3, (getHeight() + a.getFontMetrics().getAscent() - a.getFontMetrics().getDescent()) / 2);
                    a.dispose();
                }
            }
        };
        input.setFont(font(17, false));
        input.setCaretColor(blue);
        input.setForeground(ink);
        input.setBackground(paper);
        input.setBorder(null);
        input.addActionListener((e)->submit());
        line.add(input);
        JPanel right = row(8);
        Btn mode = new Btn(exact ? "连续词组" : "高级语法", 0, ()->{
            exact = !exact;
            make();
            if (!input.getText().trim().isEmpty()) submit();
        });
        mode.setToolTipText("点击切换。高级语法支持通配符、AND、OR 等 DocFetcher 查询。");
        right.add(mode);
        right.add(new Btn("   搜索   ", 2, ()->submit()));
        line.add(right, "East");
        box.add(line);
        upper.add(box);
        JPanel bar = pane(8, 0);
        JPanel buttons = row(5);
        chips = new ArrayList<>();
        for (int i = 0; i < types.length; i++) {
            final int k = i;
            Btn b = new Btn(types[i], i == filter ? 1 : 0, ()->{
                filter = k;
                showHits();
            });
            chips.add(b);
            buttons.add(b);
        }
        bar.add(buttons);
        bar.add(new Btn(recent ? "最新修改  ↓" : "按相关度", 0, ()->{
            recent = !recent;
            make();
        }), "East");
        upper.add(bar, "South");
        main.add(upper, "North");
        Card left = new Card(18, paper, edge, 10);
        meta = label("", 13, true, hint);
        meta.setBorder(new EmptyBorder(5, 9, 13, 5));
        left.add(meta, "North");
        results = new JList<>();
        results.setFont(font(14, false));
        results.setFixedCellHeight(72);
        results.setFixedCellWidth(250);
        results.setCellRenderer(new Render());
        results.setBackground(paper);
        results.setSelectionMode(0);
        results.addListSelectionListener((e)->{
            if (!e.getValueIsAdjusting()) preview(results.getSelectedValue());
        });
        results.addMouseListener(new MouseAdapter(){

            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && results.getSelectedIndex() >= 0 && results.getCellBounds(results.getSelectedIndex(), results.getSelectedIndex()).contains(e.getPoint())) launch(false);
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
            filter = 0;
            submit();
        }));
        center.add(quick);
        empty.add(center);
        cards.add(empty, "none");
        left.add(cards);
        Card side = new Card(18, paper, edge, 20);
        JPanel top = pane(0, 8);
        top.add(label("正文预览", 13, true, blue), "North");
        title = label("", 16, true, ink);
        top.add(title);
        where = label("", 12, false, hint);
        top.add(where, "South");
        top.setBorder(new EmptyBorder(0, 0, 16, 0));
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
        side.add(scroll(content));
        JPanel bottom = row(8);
        bottom.setBorder(new EmptyBorder(14, 0, 0, 0));
        open = new Btn("打开文件", 2, ()->launch(false));
        folder = new Btn("所在位置", 1, ()->launch(true));
        bottom.add(open);
        bottom.add(folder);
        scan = new Btn("OCR", 1, ()->manual());
        scan.setToolTipText("识别当前图片或 PDF，未启用时打开设置中心");
        bottom.add(scan);
        side.add(bottom, "South");
        left.setMinimumSize(new Dimension(385, 150));
        side.setMinimumSize(new Dimension(292, 150));
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, side);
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
        frame.setContentPane(main);
        frame.validate();
        split.setDividerLocation((int)((frame.getWidth() - 88) * (cfg.layout == 1 ? 0.66 : cfg.layout == 2 ? 0.43 : 0.56)));
        showHits();
        input.requestFocusInWindow();
        frame.repaint();
    }

    static void stats() {
        info.setText(busy ? stage : String.format("索引记录   %,d     ·     %.1f MB     /     %s MB          %s          OCR %s          %s", total, indexSize / 1048576.0, cfg.limit, cfg.interval == 0 ? "手动更新" : "每 " + cfg.interval + " 分钟更新", cfg.ocr ? "已启用" : "已关闭", WakeSupport.label()));
    }

    static void showHits() {
        stats();
        tip.setText(last.isEmpty() ? "从本地文档中查找内容" : "试试其他关键词或文件类型");
        ArrayList<Hit> show = new ArrayList<>();
        int[] ct = new int[6];
        for (Hit h : hits) {
            ct[0]++;
            ct[h.kind]++;
            if (filter == 0 || filter == h.kind) show.add(h);
        }
        if (recent) show.sort((a,b)->Long.compare(b.time, a.time));
        for (int i = 0; i < 6; i++) {
            Btn b = chips.get(i);
            b.mode = filter == i ? 1 : 0;
            b.setText(types[i] + (hits.size() > 0 ? "  " + ct[i] : ""));
            b.repaint();
        }
        meta.setText(last.isEmpty() ? "搜索结果" : show.size() + " 个结果    ·    " + status);
        results.setListData(show.toArray(new Hit[0]));
        Container cards = results.getParent().getParent().getParent();
        ((CardLayout)cards.getLayout()).show(cards, show.isEmpty() ? "none" : "data");
        if (show.isEmpty()) preview(null); else {
            results.setSelectedIndex(0);
            results.ensureIndexIsVisible(0);
        }
    }

    static void submit() {
        if (busy) return;
        int gen = ++request;
        String term = input.getText().trim();
        boolean quote = exact;
        if (term.isEmpty()) {
            querying = false;
            hits.clear();
            last = "";
            showHits();
            return;
        }
        querying = true;
        meta.setText("正在搜索…");
        worker.submit(()->{
            try {
                long start = System.nanoTime();
                String q = quote ? "\"" + term.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : term;
                List<?> docs = query(q);
                List<Hit> found = new ArrayList<>();
                for (Object d : docs) {
                    if (gen != request) return;
                    if (found.size() >= 5000) break;
                    Hit item = new Hit(d);
                    if (valid(item.path) && !stale.contains(item.path)) found.add(item);
                }
                if (quote) {
                    addNames(found, term);
                    mergeOCR(found, term);
                }
                String timing = Math.round((System.nanoTime() - start) / 1000000.0) + " ms" + (docs.size() > 5000 ? "  ·  仅展示前 5,000 条" : "");
                invokeLater(()->{
                    if (gen == request) {
                        querying = false;
                        last = term;
                        keyword = term;
                        status = timing;
                        hits = found;
                        showHits();
                    }
                });
            } catch (Throwable ex) {
                invokeLater(()->{
                    if (gen == request) {
                        querying = false;
                        hits.clear();
                        last = term;
                        status = "请检查查询语法或缩短关键词";
                        showHits();
                    }
                });
            }
        });
    }

    static boolean allowed(Hit h) {
        return h != null && h.ext.matches("PDF|DOCX?|XLSX?|PPTX?|CSV|RTF|TXT|WPS|ET|DPS|ODT|ODS|ODP|PNG|JPE?G|BMP|GIF|TIF{1,2}|MP4|MP3");
    }

    static void launch(boolean locate) {
        Hit h = selected;
        if (h == null || busy) return;
        try {
            File f = new File(h.path).getCanonicalFile();
            if (!canRead(f)) throw new IOException();
            if (locate || !allowed(h)) new ProcessBuilder(System.getenv("SystemRoot") + "\\explorer.exe", "/select,", f.getPath()).start(); else Desktop.getDesktop().open(f);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(frame, "文件可能已移动，或没有关联的打开程序。");
        }
    }

    static void preview(Hit h) {
        int token = ++view;
        selected = h;
        scan.setEnabled(h != null && imageFile(h.name));
        open.setEnabled(allowed(h));
        folder.setEnabled(h != null);
        title.setText(h == null ? "选中文件查看内容" : h.name);
        title.setToolTipText(h == null ? null : htmlSafe(h.name));
        where.setText(h == null ? "" : h.path);
        where.setToolTipText(h == null ? null : htmlSafe(h.path));
        content.getHighlighter().removeAllHighlights();
        if (h == null) {
            content.setText("双击结果可用系统默认应用打开文档。\n\n连续词组适合中文短语。切换到高级语法后，可试试 4820* 或 合同 AND 采购。\n\n在设置中心启用 OCR 后，可选中图片或 PDF，点击下方 OCR 识别文字。");
            return;
        }
        String ocrText = cfg.ocr ? cache.get(id(new File(h.path))) : null;
        if (ocrText == null && (h.doc == null || h.kind == 5)) {
            content.setText("此格式仅显示名称和位置。");
            return;
        }
        if (ocrText == null && ((Number)safeSize(h)).longValue() > (h.kind == 2 ? cfg.preview * 1024 : 51200)) {
            content.setText("此文件较大，已跳过自动预览以节省内存。可点击下方按钮打开原文件。");
            return;
        }
        content.setText("正在读取预览…");
        String key = keyword;
        worker.submit(()->{
            if (view != token) return;
            String text = "";
            if (ocrText != null) text = ocrText; else try {
                if (!canRead(new File(h.path))) throw new IOException();
                Object hs = call(h.doc, "getHighlightedText");
                text = (String)call(hs, "getString");
            } catch (Throwable ignored) {
            }
            if (text == null || text.trim().isEmpty()) text = "没有可预览的正文。文件可能是扫描件、受保护，或只有文件名匹配。";
            String lower = text.toLowerCase(Locale.ROOT);
            String k = key.toLowerCase(Locale.ROOT);
            int hit = k.isEmpty() ? -1 : lower.indexOf(k);
            int from = Math.max(0, hit - 450);
            int to = Math.min(text.length(), from + 16000);
            String part = (from > 0 ? "…" : "") + text.substring(from, to).replace("\r", "") + (to < text.length() ? "…" : "");
            invokeLater(()->{
                if (view != token) return;
                content.setText(part);
                content.setCaretPosition(0);
                String local = part.toLowerCase(Locale.ROOT);
                int i = 0;
                int n = 0;
                int first = -1;
                while (!k.isEmpty() && (i = local.indexOf(k, i)) >= 0 && n++ < 250) {
                    try {
                        if (first < 0) first = i;
                        content.getHighlighter().addHighlight(i, i + k.length(), new DefaultHighlighter.DefaultHighlightPainter(mark));
                    } catch (Exception ignored) {
                    }
                    i += k.length();
                }
                if (first >= 0 && first < part.length()) content.setCaretPosition(Math.min(part.length(), first + 60));
            });
        });
    }

    static Object safeSize(Hit h) {
        try {
            return call(h.doc, "getSizeInKB");
        } catch (Exception e) {
            return 0;
        }
    }

    static String htmlSafe(String s) {
        return " " + s;
    }
    static Btn scan;
    static Btn updateButton;
    static javax.swing.Timer auto;
    static long next;
    static volatile boolean settings = false;
    static volatile boolean querying = false;

    static void schedule() {
        if (auto != null) auto.stop();
        if (cfg.interval == 0) return;
        next = System.currentTimeMillis() + cfg.interval * 60000L;
        auto = new javax.swing.Timer(30000, (e)->{
            if (!busy && !querying && !settings && System.currentTimeMillis() >= next) refresh();
        });
        auto.start();
    }

    static void options() {
        if (busy || settings) return;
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
        stop = space = false;
        stage = action;
        busy = true;
        request++;
        view++;
        querying = false;
        updateButton.setText("停止任务");
        stats();
    }

    static void done(String message) {
        busy = false;
        updateButton.setText("更新索引");
        stats();
        meta.setText(message);
        next = System.currentTimeMillis() + cfg.interval * 60000L;
    }

    static void manual() {
        if (selected == null || busy) return;
        if (!cfg.ocr) {
            options();
            return;
        }
        Hit h = selected;
        begin("正在本机识别  " + h.name);
        worker.submit(()->{
            try {
                String text = recognize(new File(h.path));
                indexSize = bytes(cfg.store);
                invokeLater(()->{
                    done(text.isEmpty() ? "未识别到文字" : "OCR 已完成，可用连续词组检索");
                    preview(selected);
                });
            } catch (Throwable e) {
                invokeLater(()->{
                    done("识别未完成");
                    JOptionPane.showMessageDialog(frame, e instanceof IOException ? e.getMessage() : "此文件无法识别，请检查格式与可用内存。");
                });
            }
        });
    }

    static void mergeOCR(List<Hit> found, String term) {
        if (!cfg.ocr) return;
        Set<String> have = new HashSet<>();
        for (Hit h : found) have.add(h.path);
        for (Map.Entry<String, String> x : cache.entrySet()) {
            if (!x.getValue().toLowerCase(Locale.ROOT).contains(term.toLowerCase(Locale.ROOT))) continue;
            String path = x.getKey().split("\t", 5)[4];
            File f = new File(path);
            if (have.contains(path) || !f.isFile() || !valid(path) || !x.getKey().equals(id(f))) continue;
            found.add(new Hit(new String[]{path, "" + f.lastModified(), "" + ((f.length() + 1023) / 1024)}));
            have.add(path);
        }
    }

    static void refresh() {
        if (cfg.dirs.isEmpty()) {
            options();
            return;
        }
        if (busy) {
            stop = true;
            stage = "正在请求停止，请等待当前文件处理结束";
            stats();
            return;
        }
        begin("正在准备增量更新");
        hits.clear();
        last = "";
        showHits();
        meta.setText("正在核对工作目录…");
        worker.submit(()->{
            try {
                update();
                check();
                stage = "正在核对索引和文件名";
                coverage();
                int ok = 0;
                int fail = 0;
                for (File f : queue) {
                    check();
                    stage = "正在本机识别  " + (ok + fail + 1) + " / " + queue.size();
                    try {
                        recognize(f);
                        ok++;
                    } catch (Exception e) {
                        fail++;
                    }
                }
                check();
                int n = count() - stale.size() + names.size();
                long b = bytes(cfg.store);
                String msg = "已更新" + (ok + fail == 0 ? "" : "    OCR 完成 " + ok + " 个，跳过 " + fail + " 个");
                invokeLater(()->{
                    total = n;
                    indexSize = b;
                    done(msg);
                    if (!input.getText().trim().isEmpty()) submit();
                });
            } catch (Throwable e) {
                invokeLater(()->{
                    done(space ? "已达到空间保护值" : stop ? "已请求停止。建议下次完整更新" : "更新未完成，请检查目录或内存");
                    if (!stop && e instanceof IOException) JOptionPane.showMessageDialog(frame, e.getMessage());
                });
            } finally {
                queue.clear();
            }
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

    public static void main(String[] args) {
        try {
            Files.createDirectories(home.toPath());
            handle = new RandomAccessFile(new File(home, "run.lock"), "rw");
            for (int i = 0; i < 20 && lock == null; i++) {
                lock = handle.getChannel().tryLock();
                if (lock == null) Thread.sleep(150);
            }
            if (lock == null && WakeSupport.requestExisting()) return;
            if (lock == null) throw new IOException("搜索窗口已打开，请从任务栏切换。");
            init();
            dark = cfg.dark;
            exact = cfg.phrase;
            extra = new File(base, "names.tsv");
            absent = new File(base, "absent.txt");
            readNames();
            total = Math.max(0, count() - stale.size() + names.size());
            indexSize = bytes(cfg.store);
            boolean optionsFirst = cfg.dirs.isEmpty() || Arrays.asList(args).contains("settings");
            SwingUtilities.invokeAndWait(()->{
                window(true);
                {
                    WakeSupport.start();
                    if (optionsFirst) invokeLater(()->options());
                    schedule();
                    PortableUpdates.schedule();
                    new javax.swing.Timer(1200, (e)->{
                        WakeSupport.receiveRequest();
                        if (busy) stats();
                    }).start();
                    if (cfg.dirs.isEmpty()) meta.setText("打开设置中心，添加本地文件夹"); else if (active.size() < cfg.dirs.size()) meta.setText("有目录尚未建索引，请点击右上角「更新索引」");
                }
            });
        } catch (Throwable e) {
            e.printStackTrace();
            JOptionPane.showMessageDialog(null, e instanceof IOException ? e.getMessage() : "无法打开索引，请检查可用空间和目录。");
            System.exit(1);
        }
    }
}
