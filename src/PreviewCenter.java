// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.*;

/** One reusable reader. Detaching moves the existing controls, never a second document. */
final class PreviewCenter extends DeskUI {
    static PreviewCenter current;
    PreviewSurface surface;
    final JPanel host = pane(0, 0), stage = pane(0, 6), bar = pane(0, 5);
    final JComponent basic;
    final JTextArea original;
    final JPanel finder = pane(4, 0);
    final JTextField phrase = DeskSettings.field("");
    final JLabel counter = label("", 12, false, hint);
    final Btn format, floatOut, expand;
    final List<Object> marks = new ArrayList<>();
    final List<int[]> offsets = new ArrayList<>();
    int cursor = -1;
    Object focusMark;
    Hit item;
    String initial = "";
    JDialog dialog;
    boolean wide;
    Rectangle windowed;

    static JComponent wrap(JComponent textPane) {
        release();
        current = new PreviewCenter(textPane);
        return current.host;
    }

    static void select(Hit h, String keyword, int mode) {
        if (current != null) current.change(h, keyword, mode);
    }

    static boolean detached() {
        return current != null && current.dialog != null && current.dialog.isShowing();
    }

    static void release() {
        if (current != null) {
            current.dock();
            current.change(null, "", 0);
        }
    }

    static void toggle() {
        if (current != null && current.item != null) current.swap();
    }

    static void find() {
        if (current != null && current.item != null) current.requestFind();
    }

    static void detachOrDock() {
        if (current == null || current.item == null) return;
        if (current.dialog == null) current.detach(false);
        else current.dock();
    }

    static void fullScreen() {
        if (current != null && current.item != null) current.detach(!current.wide);
    }

    static boolean move(int by) {
        return current != null && current.navigate(by);
    }

    static int page(Hit h) {
        return current != null && h == current.item && h != null && h.kind == 1
                ? current.displayedPage() : 0;
    }

    static Btn small(String text, int width, String hintText, Runnable run) {
        Btn button = new Btn(text, 0, run);
        button.setBorder(new EmptyBorder(3, 5, 3, 5));
        button.setPreferredSize(new Dimension(width, 27));
        button.setToolTipText(hintText);
        button.getAccessibleContext().setAccessibleName(hintText);
        return button;
    }

    private PreviewCenter(JComponent textPane) {
        basic = textPane;
        original = content;
        host.setMinimumSize(new Dimension(0, 0));
        JPanel actions = pane(4, 0);
        JPanel tools = row(3);
        tools.add(format = small("原版", 47, "切换图文预览与文字片段", PreviewCenter::toggle));
        tools.add(small("查找", 47, "在预览中查找   Ctrl + F", PreviewCenter::find));
        actions.add(tools, "West");
        tools = row(3);
        tools.add(floatOut = small("独立", 47, "移到独立窗口   Ctrl + Shift + P", PreviewCenter::detachOrDock));
        tools.add(expand = small("全屏", 47, "切换全屏   F11", PreviewCenter::fullScreen));
        actions.add(tools, "East");
        bar.add(actions, "North");
        phrase.getAccessibleContext().setAccessibleName("在预览中查找");
        phrase.setToolTipText("输入连续文字，回车查找，Shift + 回车查找上一处");
        phrase.setPreferredSize(new Dimension(90, 29));
        phrase.setBorder(new EmptyBorder(3, 7, 3, 7));
        phrase.addActionListener(e -> searchHere(1));
        localKey(phrase, "shift ENTER", () -> searchHere(-1));
        localKey(phrase, "ESCAPE", this::hideFind);
        finder.add(phrase);
        JPanel steps = row(3);
        steps.add(counter);
        steps.add(small("↑", 27, "上一处", () -> searchHere(-1)));
        steps.add(small("↓", 27, "下一处", () -> searchHere(1)));
        steps.add(small("×", 27, "关闭查找", this::hideFind));
        finder.add(steps, "East");
        bar.add(finder, "South");
        stage.add(bar, "North");
        stage.add(basic);
        host.add(stage);
        change(null, "", 0);
    }

    private static void localKey(JComponent c, String key, Runnable action) {
        c.getInputMap().put(KeyStroke.getKeyStroke(key), key);
        c.getActionMap().put(key, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { action.run(); }
        });
    }

    private void change(Hit h, String term, int mode) {
        clearMarks();
        closeSurface();
        item = h;
        initial = h == null ? "" : h.matchTerm != null && !h.matchTerm.isEmpty() ? h.matchTerm :
                mode == Config.FRAGMENT || mode == Config.PHRASE ? term : "";
        finder.setVisible(false);
        bar.setVisible(h != null);
        phrase.setText("");
        counter.setText("");
        if (initial == null || initial.length() > 256) initial = "";
        format.setVisible(h != null && DocumentRenderer.supports(h.ext));
        format.setText(formatName());
        if (h == null && dialog != null) dock();
        if (dialog != null) dialog.setTitle(titleText());
    }

    private String formatName() {
        return item == null || item.kind == 1 ? "原版" :
                DocumentRenderer.picture(item.ext) ? "原图" :
                item.ext.startsWith("XLS") ? "表格" : "PPTX".equals(item.ext) ? "幻灯片" : "图文";
    }

    private void closeSurface() {
        if (surface == null) return;
        surface.close();
        stage.remove(surface.panel);
        surface = null;
        stage.add(basic);
        format.setText(formatName());
        format.mode = 0;
        stage.revalidate();
        stage.repaint();
    }

    private void swap() {
        if (!DocumentRenderer.supports(item.ext)) return;
        clearMarks();
        counter.setText("");
        if (surface != null) {
            closeSurface();
            if (finder.isVisible()) searchHere(1);
            return;
        }
        String term = finder.isVisible() ? phrase.getText().trim() : initial;
        surface = new PreviewSurface(this, item, term);
        stage.remove(basic);
        stage.add(surface.panel);
        format.setText("文本");
        format.mode = 1;
        surface.load(0, true, 0);
        stage.revalidate();
        stage.repaint();
    }

    private int displayedPage() { return surface == null ? 0 : surface.page(); }

    void requestFind() {
        if (dialog != null) dialog.toFront();
        if (!finder.isVisible()) {
            phrase.setText(surface == null ? initial : surface.term);
            finder.setVisible(true);
            stage.revalidate();
        }
        phrase.requestFocusInWindow();
        phrase.selectAll();
    }

    private void hideFind() {
        clearMarks();
        phrase.setText("");
        counter.setText("");
        finder.setVisible(false);
        stage.revalidate();
        if (surface == null) original.requestFocusInWindow();
        else format.requestFocusInWindow();
    }

    private void clearMarks() {
        if (focusMark != null) original.getHighlighter().removeHighlight(focusMark);
        focusMark = null;
        for (Object m : marks) original.getHighlighter().removeHighlight(m);
        marks.clear();
        offsets.clear();
        cursor = -1;
        activeTerm = null;
    }

    private String activeTerm;
    private void searchHere(int by) {
        String q = phrase.getText().trim();
        if (q.length() > 256 || q.isEmpty()) {
            clearMarks();
            counter.setText(q.isEmpty() ? "" : "最多 256 字");
            return;
        }
        if (surface != null) { surface.search(q, by); return; }
        if (!q.equals(activeTerm)) {
            clearMarks();
            String text = original.getText();
            try {
                FragmentSearch.Needle needle = PreviewMatch.needle(q);
                for (int at = 0; at < text.length() && offsets.size() < 250;) {
                    int[] match = needle.find(text, at);
                    if (match == null || match[1] <= at) break;
                    offsets.add(match);
                    marks.add(original.getHighlighter().addHighlight(match[0], match[1],
                            new DefaultHighlighter.DefaultHighlightPainter(c(0xBCECE1, 0x185745))));
                    at = match[1];
                }
            } catch (BadLocationException ignored) { clearMarks(); }
            activeTerm = offsets.isEmpty() ? null : q;
        }
        if (!navigate(by)) counter.setText("片段未命中");
    }

    private boolean navigate(int by) {
        if (surface != null) { surface.step(by); return true; }
        if (!finder.isVisible() || offsets.isEmpty()) return false;
        cursor = Math.floorMod((cursor < 0 && by < 0 ? 0 : cursor) + by, offsets.size());
        int[] match = offsets.get(cursor);
        try {
            if (focusMark != null) original.getHighlighter().removeHighlight(focusMark);
            focusMark = original.getHighlighter().addHighlight(match[0], match[1],
                    new DefaultHighlighter.DefaultHighlightPainter(c(0x80C7EA, 0x225C8D)));
            original.setCaretPosition(match[0]);
            Rectangle box = original.modelToView(match[0]);
            if (box != null) original.scrollRectToVisible(box);
            counter.setText((cursor + 1) + "/" + offsets.size() + (offsets.size() == 250 ? "+" : ""));
            return true;
        } catch (BadLocationException ignored) { clearMarks(); return false; }
    }

    private String titleText() { return item == null ? "FolioDesk" : item.name + "  ·  FolioDesk"; }

    private void detach(boolean full) {
        if (wide && !full && windowed == null) { dock(); return; }
        boolean shown = dialog == null ? frame.isShowing() : dialog.isShowing();
        GraphicsConfiguration monitor = dialog == null ? frame.getGraphicsConfiguration() : dialog.getGraphicsConfiguration();
        Rectangle area = monitor.getBounds();
        Rectangle rect;
        if (dialog != null) {
            if (!wide) windowed = dialog.getBounds();
            dialog.remove(stage);
            dialog.dispose();
        }
        wide = full;
        dialog = new JDialog(frame, titleText(), false);
        final JDialog window = dialog;
        dialog.setUndecorated(wide);
        dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { if (dialog == window) dock(); }
        });
        JPanel place = pane(0, 0);
        place.setBorder(new EmptyBorder(12, 14, 14, 14));
        place.setOpaque(true);
        place.setBackground(paper);
        bind(place, "F11", PreviewCenter::fullScreen);
        bind(place, "control F", PreviewCenter::find);
        bind(place, "control shift P", PreviewCenter::detachOrDock);
        bind(place, "F3", () -> { if (!move(1)) moveMatch(1); });
        bind(place, "shift F3", () -> { if (!move(-1)) moveMatch(-1); });
        bind(place, "ESCAPE", () -> {
            if (finder.isVisible()) hideFind();
            else if (wide) detach(false);
            else dock();
        });
        place.add(stage);
        dialog.setContentPane(place);
        if (wide) rect = area;
        else if (windowed != null) rect = windowed;
        else {
            int w = Math.min(965, area.width - 80), h = Math.min(890, area.height - 100);
            rect = new Rectangle(area.x + (area.width - w) / 2, area.y + (area.height - h) / 2, w, h);
        }
        dialog.setMinimumSize(new Dimension(394, 280));
        dialog.setBounds(rect);
        floatOut.setText("停靠");
        floatOut.setToolTipText("返回搜索窗口   Ctrl + Shift + P");
        floatOut.getAccessibleContext().setAccessibleName(floatOut.getToolTipText());
        expand.setText(wide ? "还原" : "全屏");
        host.removeAll();
        host.add(label("预览已移至独立窗口", 13, false, hint), "North");
        host.add(new Btn("返回当前窗口", 1, this::dock), "South");
        host.revalidate();
        host.repaint();
        if (shown) dialog.setVisible(true);
        else { dialog.addNotify(); dialog.validate(); }
    }

    private void dock() {
        if (dialog == null) return;
        JDialog old = dialog;
        dialog = null;
        wide = false;
        windowed = null;
        floatOut.setText("独立");
        floatOut.setToolTipText("移到独立窗口   Ctrl + Shift + P");
        floatOut.getAccessibleContext().setAccessibleName(floatOut.getToolTipText());
        expand.setText("全屏");
        host.removeAll();
        host.add(stage);
        old.dispose();
        host.revalidate();
        host.repaint();
    }
}
