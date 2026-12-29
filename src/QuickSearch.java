// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.*;

/** A transient index-only view. No previews, disk history or background OCR. */
final class QuickSearch extends DeskUI {
    static JDialog box;
    static JTextField field;
    static JList<Hit> list;
    private static JLabel state;
    private static boolean composing;
    private static volatile int sequence;
    private static final Timer debounce = new Timer(450, e -> runNow());

    static boolean visible() { return box != null && box.isShowing(); }

    static void hide() {
        ++sequence;
        debounce.stop();
        if (box == null) return;
        box.setVisible(false);
        field.setText("");
        list.setListData(new Hit[0]);
        composing = false;
    }

    static void dispose() {
        hide();
        if (box != null) box.dispose();
        box = null;
        list = null;
        field = null;
        state = null;
    }

    static void show() {
        if (busy || settings) { WakeSupport.showSearch(); return; }
        WakeSupport.stopFocus();
        if (box == null) create();
        if (!visible()) {
            Rectangle bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            PointerInfo pointer = MouseInfo.getPointerInfo();
            if (pointer != null) {
                GraphicsConfiguration screen = pointer.getDevice().getDefaultConfiguration();
                bounds = screen.getBounds();
                Insets pad = Toolkit.getDefaultToolkit().getScreenInsets(screen);
                bounds = new Rectangle(bounds.x + pad.left, bounds.y + pad.top,
                        bounds.width - pad.left - pad.right, bounds.height - pad.top - pad.bottom);
            }
            int width = Math.min(700, bounds.width - 32);
            int height = Math.min(504, bounds.height - 32);
            box.setBounds(bounds.x + (bounds.width - width) / 2, bounds.y + (bounds.height - height) / 3, width, height);
            state.setText("输入至少两个字符，在所有已索引目录中搜索");
            box.setVisible(true);
        }
        box.toFront();
        WindowsHotkey.foreground(box);
        box.requestFocus();
        focus();
    }

    private static void focus() {
        SwingUtilities.invokeLater(() -> {
            if (visible()) { field.requestFocusInWindow(); field.selectAll(); }
        });
    }

    static void create() {
        debounce.setRepeats(false);
        box = new JDialog((Window) null, "快速搜索  ·  FolioDesk", Dialog.ModalityType.MODELESS);
        box.setUndecorated(true);
        box.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        box.setIconImage(frame.getIconImage());
        box.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { hide(); }
        });
        box.addWindowFocusListener(new WindowAdapter() {
            @Override public void windowGainedFocus(WindowEvent e) { focus(); }
            @Override public void windowLostFocus(WindowEvent e) {
                SwingUtilities.invokeLater(() -> {
                    if (visible() && box == e.getWindow() && !box.isFocused()) hide();
                });
            }
        });
        JPanel shell = pane(0, 12);
        shell.setOpaque(true);
        shell.setBackground(bg);
        shell.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(edge),
                new EmptyBorder(16, 18, 14, 18)));
        box.setContentPane(shell);
        JPanel top = pane(0, 11);
        JPanel titleBar = pane(10, 0);
        titleBar.add(icon(26, true), "West");
        titleBar.add(label("快速搜索    /    全部目录", 14, true, ink));
        titleBar.add(DeskTabs.small("×", 0, QuickSearch::hide, "关闭浮窗   Esc"), "East");
        top.add(titleBar, "North");
        Card search = new Card(14, paper, edge, 9);
        JPanel line = pane(12, 0);
        field = QueryPanel.field("", "输入连续词组，按上下键选择，回车打开");
        field.setFont(font(18, false));
        field.setBorder(new EmptyBorder(0, 6, 0, 0));
        line.add(field);
        line.add(new Btn("完整搜索", 2, QuickSearch::full), "East");
        search.add(line);
        top.add(search);
        shell.add(top, "North");
        list = new JList<>();
        list.setFocusable(false);
        list.setBackground(paper);
        list.setCellRenderer(new Render());
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setFixedCellHeight(72);
        list.getAccessibleContext().setAccessibleName("快速搜索结果");
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.getClickCount() != 2) return;
                int index = list.locationToIndex(e.getPoint());
                if (index >= 0 && list.getCellBounds(index, index).contains(e.getPoint())) openSelected();
            }
        });
        Card container = new Card(12, paper, null, 5);
        container.add(scroll(list));
        shell.add(container);
        JPanel foot = pane(12, 0);
        foot.add(state = label("", 12, false, hint));
        foot.add(label("↑ ↓ 选择     Enter 打开     Ctrl + Enter 完整搜索", 12, false, hint), "East");
        shell.add(foot, "South");
        field.getDocument().addDocumentListener(new DocumentListener() {
            public void changedUpdate(DocumentEvent e) { edited(); }
            public void insertUpdate(DocumentEvent e) { edited(); }
            public void removeUpdate(DocumentEvent e) { edited(); }
        });
        field.addInputMethodListener(new InputMethodListener() {
            @Override public void inputMethodTextChanged(InputMethodEvent e) {
                composing = e.getText() != null && e.getText().getEndIndex() - e.getText().getBeginIndex() > e.getCommittedCharacterCount();
                if (composing) debounce.stop();
                else SwingUtilities.invokeLater(() -> { if (visible() && e.getSource() == field) edited(); });
            }
            @Override public void caretPositionChanged(InputMethodEvent e) {}
        });
        field.addActionListener(e -> openSelected());
        bind(shell, "ESCAPE", QuickSearch::hide);
        key("DOWN", () -> select(1));
        key("UP", () -> select(-1));
        key("control ENTER", QuickSearch::full);
    }

    private static void key(String name, Runnable callback) {
        field.getInputMap().put(KeyStroke.getKeyStroke(name), name);
        field.getActionMap().put(name, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { callback.run(); }
        });
    }

    private static void select(int delta) {
        int n = list.getModel().getSize();
        if (n == 0) return;
        int next = Math.floorMod(list.getSelectedIndex() + delta, n);
        list.setSelectedIndex(next);
        list.ensureIndexIsVisible(next);
    }

    private static void edited() {
        ++sequence;
        debounce.stop();
        if (!visible()) return;
        list.setListData(new Hit[0]);
        String q = field.getText().trim();
        boolean shortTerm = q.codePointCount(0, q.length()) < 2;
        state.setText(shortTerm ? "输入至少两个字符" : q.length() > 256 ? "较长关键词请用完整搜索" : "等待输入…");
        if (shortTerm || q.length() > 256 || composing) return;
        debounce.setInitialDelay(cfg.typingDelay);
        debounce.restart();
    }

    static void runNow() {
        debounce.stop();
        if (busy || settings || !visible() || composing) return;
        String q = field.getText().trim();
        if (q.length() > 256 || q.codePointCount(0, q.length()) < 2) return;
        int id = ++sequence;
        state.setText("正在搜索…");
        worker.execute(() -> {
            if (sequence != id) return;
            try {
                DeskSearch query = new DeskSearch(() -> sequence != id);
                DeskSearch.Options o = new DeskSearch.Options();
                o.resultLimit = 12;
                o.quickPanel = true;
                o.smart = cfg.smartSearch;
                o.hanVariants = cfg.hanVariants;
                o.idVariants = cfg.idVariants;
                query.run(q, Config.PHRASE, stale, names, n -> {}, null, o);
                if (sequence != id) return;
                List<Hit> rows = new ArrayList<>(query.hits);
                SearchRank.sort(rows, q);
                Hit[] best = rows.subList(0, Math.min(8, rows.size())).toArray(new Hit[0]);
                SwingUtilities.invokeLater(() -> {
                    if (sequence != id || !visible()) return;
                    list.setListData(best);
                    if (best.length > 0) list.setSelectedIndex(0);
                    boolean partial = query.truncated || query.totalSkipped > 0;
                    state.setText(best.length == 0 ? partial ? "仅查了部分候选，可用完整搜索" : "暂无结果，可尝试完整搜索" :
                            "精选 " + best.length + " 项   ·   " + query.ms + " ms"
                                    + (partial ? "   ·   部分结果" : ""));
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    if (sequence == id && visible()) state.setText("快速搜索失败，请尝试完整搜索");
                });
            }
        });
    }

    private static void openSelected() {
        if (composing) return;
        Hit h = list.getSelectedValue();
        if (h == null) { full(); return; }
        String term = field.getText().trim();
        hide();
        openHit(h, false, term);
    }

    static void full() {
        if (!visible() || composing || busy || settings) return;
        String term = field.getText().trim();
        if (!term.isEmpty() && !DeskTabs.blank() && countFull()) {
            state.setText("请先关闭一个标签，最多 8 个");
            return;
        }
        WakeSupport.showSearch();
        if (term.isEmpty()) return;
        if (!DeskTabs.blank() && !DeskTabs.add()) return;
        searchMode = Config.PHRASE;
        DeskTabs.syncControls();
        input.setText(term);
        submit();
    }

    private static boolean countFull() { return DeskTabs.countTabs() >= DeskTabs.LIMIT; }
}
