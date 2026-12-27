// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Keep query state in memory only. Tabs share a single, serial index worker. */
final class DeskTabs extends DeskUI {
    static final int LIMIT = 8;
    private static final List<Tab> tabs = new ArrayList<>();
    private static Tab current;
    private static JPanel strip;
    private static boolean changing;
    private static final Timer typeTimer = new Timer(450, e -> runInstant());
    private static boolean composing;
    static boolean instant;

    private static final class Tab {
        String draft = "", submitted = "", note = "", statusLine = "", selectedPath;
        final List<String> marked = new ArrayList<>();
        int mode, type, range, order, scope, effective, priorAge;
        long cutoff, frozen;
        File subdir;
        QueryFilters rules = QueryFilters.EMPTY, applied = QueryFilters.EMPTY;
        List<Hit> list = new ArrayList<>();
        DeskSearch.Cursor cursor;
        SearchReport report;
        Job job;
        Runnable pending;
        String pendingTerm;
        int pendingHits;
        long pendingBytes, lastUsed;
        boolean reload;
        Tab() { mode = cfg.searchMode; }
    }

    static final class Job {
        private final Tab tab;
        private volatile boolean cancelled;
        private boolean activeAtFinish;
        boolean wasActive() { return activeAtFinish; }
        final String term;
        Job(Tab t) { tab = t; term = input.getText().trim(); }
        boolean cancelled() { return cancelled || Thread.currentThread().isInterrupted(); }
        boolean foreground() { return !cancelled && tab == current && tab.job == this; }
        void finish(List<Hit> output, DeskSearch.Cursor next, Runnable render) {
            int weight = output.size();
            if (cancelled || tab.job != this) return;
            activeAtFinish = tab == current;
            tab.job = null;
            if (tab == current) render.run();
            else if (weight <= 500 && tab.list.size() + weight <= 750) {
                tab.pendingHits = weight;
                tab.pendingBytes = cost(output, next);
                tab.pending = render;
                tab.pendingTerm = term;
            } else {
                tab.pendingTerm = term;
                release(tab);
            }
            if (!activeAtFinish) budget();
            redraw();
        }
    }

    static Job startQuery() {
        cancel();
        current.job = new Job(current);
        redraw();
        return current.job;
    }

    static void cancel() {
        typeTimer.stop();
        if (current == null) return;
        boolean wasBusy = current.job != null;
        if (wasBusy) current.job.cancelled = true;
        current.job = null;
        current.pending = null;
        current.pendingTerm = null;
        current.reload = false;
        if (wasBusy) redraw();
    }

    static boolean anyQuery() {
        for (Tab t : tabs) if (t.job != null) return true;
        return false;
    }

    private static void release(Tab t) {
        if (t.job != null) t.job.cancelled = true;
        String query = t.job != null ? t.job.term : t.pendingTerm != null ? t.pendingTerm : t.submitted;
        t.reload |= !query.isEmpty() && query.equals(t.draft.trim());
        t.pendingTerm = null;
        t.pendingHits = 0;
        t.pendingBytes = 0;
        t.job = null;
        t.pending = null;
        t.cursor = null;
        t.report = null;
        t.list = new ArrayList<>();
        t.marked.clear();
        t.selectedPath = null;
        t.submitted = t.note = t.statusLine = "";
    }

    static void invalidate() {
        cancel();
        for (Tab t : tabs) if (t != current) release(t);
        redraw();
    }

    static void trim() {
        for (Tab t : tabs) if (t != current && t.job == null && t.cursor == null) release(t);
        redraw();
    }

    static void attach(JTextField field) {
        typeTimer.setRepeats(false);
        field.addInputMethodListener(new InputMethodListener() {
            @Override public void inputMethodTextChanged(InputMethodEvent e) {
                composing = e.getText() != null && e.getText().getEndIndex() - e.getText().getBeginIndex() > e.getCommittedCharacterCount();
                if (composing) typeTimer.stop();
                else SwingUtilities.invokeLater(() -> { if (input == field) edited(); });
            }
            @Override public void caretPositionChanged(InputMethodEvent e) {}
        });
    }

    static void edited() {
        if (changing || current == null) return;
        current.draft = input.getText();
        if (!cfg.instantSearch || settings || busy || composing || !input.isFocusOwner()) return;
        typeTimer.stop();
        if (querying) searchOrCancel();
        typeTimer.setInitialDelay(cfg.typingDelay);
        typeTimer.restart();
    }

    static void runInstant() {
        if (!cfg.instantSearch || settings || busy || changing || composing || !input.isFocusOwner()) return;
        String t = input.getText().trim();
        if (!instantTerm(t)) return;
        if (t.equals(last)) return;
        // Never feed half-written expressions or accidental IME input into history.
        instant = true;
        try { submit(); } finally { instant = false; }
    }

    static boolean instantTerm(String text) {
        return text.isEmpty() || (text.length() <= 256 && text.codePointCount(0, text.length()) >= 2);
    }

    static void stopTyping() { typeTimer.stop(); }

    static JPanel bar() {
        if (current == null) tabs.add(current = new Tab());
        typeTimer.stop();
        composing = false;
        JPanel line = pane(10, 0);
        JPanel left = pane(5, 0);
        strip = new JPanel(new GridLayout(1, 0, 5, 0));
        strip.setOpaque(false);
        JPanel band = pane(0, 0);
        band.add(strip);
        Btn plus = small("＋", 0, DeskTabs::add, "新建搜索标签   Ctrl + T");
        plus.setPreferredSize(new Dimension(32, 29));
        left.add(band);
        left.add(plus, "East");
        JPanel fit = new JPanel(new BorderLayout()) {
            @Override public void doLayout() {
                int width = Math.min(getWidth(), 37 + 152 * tabs.size());
                left.setBounds(0, 0, width, getHeight());
            }
        };
        fit.setOpaque(false);
        fit.add(left);
        line.add(fit);
        line.add(DeskActions.buttons(), "East");
        redraw();
        return line;
    }

    static Btn small(String text, int style, Runnable action, String tipText) {
        Btn b = new Btn(text, style, action);
        b.setBorder(new EmptyBorder(6, 9, 6, 9));
        b.setFont(font(12, false));
        b.setToolTipText(tipText);
        b.getAccessibleContext().setAccessibleName(tipText);
        return b;
    }

    private static void redraw() {
        if (strip == null) return;
        strip.removeAll();
        for (Tab t : tabs) {
            boolean active = t == current;
            String name = t == current && input != null ? input.getText().trim() : t.draft.trim();
            if (name.isEmpty()) name = "新搜索";
            String full = (t.job != null ? "…  " : t.pending != null ? "●  " : "") + name;
            JPanel group = pane(0, 0);
            group.setOpaque(true);
            group.setBackground(active ? tint : bg);
            JButton tab = new JButton();
            tab.putClientProperty("html.disable", true);
            tab.setText(full);
            tab.setFont(font(13, active));
            tab.setForeground(active ? blue : ink);
            tab.setContentAreaFilled(false);
            tab.setHorizontalAlignment(SwingConstants.LEADING);
            tab.setBorder(new EmptyBorder(4, 9, 4, 3));
            tab.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            tab.setToolTipText(htmlSafe(name));
            tab.addActionListener(e -> activate(t));
            tab.addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { if (SwingUtilities.isMiddleMouseButton(e)) close(t); }
            });
            group.add(tab);
            if (tabs.size() > 1) {
                Btn close = small("×", active ? 1 : 0, () -> close(t), "关闭标签   Ctrl + W");
                close.setBorder(new EmptyBorder(4, 6, 4, 6));
                group.add(close, "East");
            }
            strip.add(group);
        }
        strip.revalidate();
        strip.repaint();
    }

    private static boolean available() {
        if (busy || settings) return false;
        if (tabs.size() < LIMIT) return true;
        QueryPanel.feedback("最多打开 8 个标签，请先关闭不再使用的搜索。");
        return false;
    }

    static int countTabs() { return tabs.size(); }

    static boolean blank() {
        return !querying && input.getText().isEmpty() && last.isEmpty() && !hasFilters() && hits.isEmpty();
    }

    static boolean add() {
        if (!available()) return false;
        Tab t = new Tab();
        tabs.add(t);
        activate(t);
        return true;
    }

    static void cycle(int step) {
        if (tabs.size() > 1) activate(tabs.get(Math.floorMod(tabs.indexOf(current) + step, tabs.size())));
    }

    static void closeCurrent() { close(current); }

    private static void close(Tab t) {
        if (busy || settings || !tabs.contains(t)) return;
        if (tabs.size() == 1) {
            if (t.draft.isEmpty() && last.isEmpty()) return;
            Tab empty = new Tab();
            tabs.add(empty);
        }
        int i = tabs.indexOf(t);
        if (t == current) activate(tabs.get(i == tabs.size() - 1 ? i - 1 : i + 1));
        release(t);
        tabs.remove(t);
        redraw();
    }

    private static void capture() {
        Tab t = current;
        t.draft = input.getText();
        t.submitted = last;
        t.mode = searchMode;
        t.type = filter;
        t.range = age;
        t.order = sort;
        t.scope = folderScope;
        t.subdir = subfolder;
        t.rules = advancedFilters;
        t.applied = displayedFilters;
        t.effective = displayedMode;
        t.priorAge = displayedAge;
        t.frozen = displayedCutoff;
        t.cutoff = queryCutoff;
        t.cursor = continuation;
        t.note = notice;
        t.statusLine = status;
        t.selectedPath = selected == null ? null : selected.path;
        t.marked.clear();
        for (Hit item : results.getSelectedValuesList()) t.marked.add(item.path);
        t.report = DeskActions.report;
        t.list = hits;
        t.lastUsed = System.nanoTime();
    }

    private static long cost(List<Hit> items, DeskSearch.Cursor cursor) {
        long bytes = cursor == null ? 0 : cursor.retainedBytes();
        for (Hit h : items) {
            bytes += 640 + 2L * (h.path.length() + h.name.length());
            if (h.markup != null) bytes += (h.markup.text == null ? 0 : 2L * h.markup.text.length()) + 64L * h.markup.ranges.size();
            if (h.preview != null) bytes += 2L * h.preview.length();
            if (h.inline != null) bytes += 2L * h.inline.length();
        }
        return bytes;
    }

    /** Per-profile soft budget, independent of the visible tab. Resume without adding to history. */
    private static void budget() {
        List<Tab> rest = new ArrayList<>(tabs);
        rest.remove(current);
        rest.sort((a, b) -> Long.compare(b.lastUsed, a.lastUsed));
        int rows = 0;
        long used = 0;
        for (Tab t : rest) {
            int count = t.list.size() + t.pendingHits;
            long bytes = cost(t.list, t.cursor) + t.pendingBytes;
            if (rows + count > 2000 || used + bytes > 8 * MB) release(t);
            else { rows += count; used += bytes; }
        }
    }

    static int retainedRows() {
        int count = 0;
        for (Tab t : tabs) if (t != current) count += t.list.size() + t.pendingHits;
        return count;
    }

    static void syncControls() {
        updatingPickers = true;
        try {
            modePicker.setSelectedIndex(searchMode);
            agePicker.setSelectedIndex(age);
            orderPicker.setSelectedIndex(sort);
            populateRoots();
            refreshFilterButton();
        } finally { updatingPickers = false; }
    }

    private static void activate(Tab t) {
        if (busy || settings || t == current) return;
        typeTimer.stop();
        ++view;
        ++request;
        capture();
        current = t;
        budget();
        DeskActions.reset();
        changing = true;
        try {
            searchMode = t.mode;
            filter = t.type;
            age = t.range;
            sort = t.order;
            folderScope = t.scope;
            subfolder = t.subdir;
            advancedFilters = t.rules;
            displayedFilters = t.applied;
            displayedMode = t.effective;
            displayedAge = t.priorAge;
            displayedCutoff = t.frozen;
            queryCutoff = t.cutoff;
            continuation = t.cursor;
            DeskActions.report = t.report;
            keyword = last = t.submitted;
            status = t.statusLine;
            notice = t.note;
            hits = t.list;
            t.list = new ArrayList<>();
            t.cursor = null;
            t.report = null;
            input.setText(t.draft);
            syncControls();
            searching(t.job != null);
            showTabRows(t.marked, t.selectedPath, false);
            t.marked.clear();
            if (t.job != null) meta.setText("正在搜索…");
            Runnable apply = t.pending;
            t.pending = null;
            t.pendingTerm = null;
            t.pendingHits = 0;
            t.pendingBytes = 0;
            if (apply != null) apply.run();
            else if (t.reload && !t.draft.trim().isEmpty()) {
                restoring = true;
                try { submit(); } finally { restoring = false; }
            }
            t.reload = false;
        } finally { changing = false; }
        redraw();
        input.requestFocusInWindow();
    }
}
