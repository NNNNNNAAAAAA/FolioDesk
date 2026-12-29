// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.event.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** A single page and a bounded map of locations, shared by docked and floating readers. */
final class PreviewSurface extends DeskUI {
    final PreviewCenter owner;
    final Hit hit;
    final JPanel panel = pane(0, 5);
    final Picture image = new Picture();
    final JScrollPane scroll = scroll(image);
    final JTextField pageNumber = DeskSettings.field("1");
    final JLabel outOf = label("/ –", 12, false, hint);
    final JLabel note = label("", 12, false, hint);
    final Btn prev, next, fit, contents, ocr, priorHit, nextHit;
    private String scanWarning = "";
    private boolean scanCapped;
    private double zoom;
    final PreviewPipe.Session renderer = new PreviewPipe.Session();
    private PreviewPipe task;
    private VisualPage result;
    private List<VisualPage.Spot> places = new ArrayList<>();
    private boolean loading, locating, closed;
    private int index = -1;
    String term;

    PreviewSurface(PreviewCenter parent, Hit item, String initial) {
        owner = parent;
        hit = item;
        term = initial == null || initial.length() > 256 ? "" : initial;
        JPanel pages = row(2);
        pages.add(prev = PreviewCenter.small("←", 24, "上一页", () -> turn(-1)));
        pageNumber.setPreferredSize(new Dimension(41, 27));
        pageNumber.setHorizontalAlignment(JTextField.CENTER);
        pageNumber.setBorder(new EmptyBorder(1, 3, 1, 3));
        pageNumber.setToolTipText("输入页码后按回车");
        pageNumber.getAccessibleContext().setAccessibleName("预览页码");
        pageNumber.addActionListener(e -> enterPage());
        pages.add(pageNumber);
        pages.add(outOf);
        pages.add(next = PreviewCenter.small("→", 24, "下一页", () -> turn(1)));
        JPanel scale = row(2);
        scale.add(PreviewCenter.small("−", 22, "缩小", () -> resize(-1)));
        scale.add(fit = PreviewCenter.small("适宽", 48, "适合可用宽度", () -> resize(0)));
        scale.add(PreviewCenter.small("＋", 22, "放大", () -> resize(1)));
        JPanel header = pane(3, 0);
        header.add(pages, "West");
        header.add(scale, "East");
        if (hit.ext.matches("DOCX?|XLSX?|TXT|CSV|MD|LOG")) {
            zoom = .65;
            fit.setText("65%");
        }
        bind(panel, "control EQUALS", () -> resize(1));
        bind(panel, "control ADD", () -> resize(1));
        bind(panel, "control MINUS", () -> resize(-1));
        bind(panel, "control SUBTRACT", () -> resize(-1));
        bind(panel, "control 0", () -> resize(0));
        panel.add(header, "North");
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        scroll.getHorizontalScrollBar().setPreferredSize(new Dimension(0, 10));
        scroll.getHorizontalScrollBar().setUI(new PreviewBar());
        scroll.getVerticalScrollBar().setUI(new PreviewBar());
        scroll.getHorizontalScrollBar().setUnitIncrement(27);
        scroll.getVerticalScrollBar().setUnitIncrement(27);
        scroll.getViewport().setBackground(bg);
        scroll.getViewport().addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) {
                if (zoom == 0 && !closed) refreshPicture(true);
            }
        });
        panel.add(scroll);
        JPanel footer = pane(3, 0);
        JPanel navigation = row(2);
        navigation.add(contents = PreviewCenter.small("定位", 48, "工作表、命中页与位置", this::showPlaces));
        navigation.add(priorHit = PreviewCenter.small("↑", 26, "上一处命中   Shift + F3", () -> step(-1)));
        navigation.add(nextHit = PreviewCenter.small("↓", 26, "下一处命中   F3", () -> step(1)));
        footer.add(navigation, "West");
        note.putClientProperty("html.disable", true);
        note.setMinimumSize(new Dimension(0, 0));
        note.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        note.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { showPlaces(); }
        });
        footer.add(note);
        footer.add(ocr = PreviewCenter.small("词框", 45, "重新识别本页并定位，不写入索引", () -> {
            if (task != null && !loading && !locating) task.forgetWords();
            boxes();
        }), "East");
        ocr.setVisible(cfg.ocr && (hit.kind == 1 || DocumentRenderer.picture(hit.ext)));
        panel.add(footer, "South");
        panel.setMinimumSize(new Dimension(0, 0));
        next.setEnabled(false);
        prev.setEnabled(false);
        contents.setEnabled(false);
        priorHit.setEnabled(false);
        nextHit.setEnabled(false);
        ocr.setEnabled(false);
    }

    private boolean live(PreviewPipe request) {
        return !closed && request == task && owner.item == hit;
    }

    void close() {
        closed = true;
        renderer.close();
        if (task != null) task.cancel();
        result = null;
        places = new ArrayList<>();
    }

    int page() { return result == null || loading ? 0 : result.page; }

    void load(int wanted, boolean scanAll, int occurrence) {
        if (closed) return;
        if (task != null) task.cancel();
        PreviewPipe request = new PreviewPipe(hit, term, wanted, scanAll, renderer);
        task = request;
        loading = true;
        locating = false;
        index = -1;
        if (scanAll) {
            places = new ArrayList<>();
            scanWarning = "";
            scanCapped = false;
        }
        result = null;
        image.setPreferredSize(new Dimension(1, 1));
        image.revalidate();
        image.repaint();
        pageNumber.setText(wanted > 0 ? Integer.toString(wanted) : "");
        pageNumber.setEnabled(false);
        outOf.setText("/ –");
        prev.setEnabled(false);
        next.setEnabled(false);
        contents.setEnabled(false);
        priorHit.setEnabled(false);
        nextHit.setEnabled(false);
        ocr.setEnabled(false);
        message("正在读取原件…");
        owner.counter.setText("");
        request.preview(value -> {
            if (!live(request)) return;
            result = value;
            loading = false;
            pageNumber.setText(Integer.toString(result.page));
            pageNumber.setEnabled(result.total > 1);
            outOf.setText("/ " + result.total);
            next.setEnabled(result.page < result.total);
            prev.setEnabled(result.page > 1);
            contents.setText(result.tabs.isEmpty() ? "定位" : "工作表");
            contents.setPreferredSize(new Dimension(result.tabs.isEmpty() ? 48 : 65, 27));
            ocr.setEnabled(ocr.isVisible());
            if (hit.kind == 1 && !scanAll) {
                // Retain OCR occurrence order until the new page has fresh
                // boxes. Only native text can supersede an OCR page here.
                places.removeIf(spot -> spot.page == value.page && (!spot.ocr || !value.matches.isEmpty()));
                for (VisualPage.Spot spot : places)
                    if (spot.page == value.page && spot.ocr) spot.boxes.clear();
                places.addAll(value.matches);
                if (value.warning.isEmpty()) value.warning = scanWarning;
                value.capped |= scanCapped;
            } else places = new ArrayList<>(value.matches);
            if (scanAll) {
                scanWarning = value.warning;
                scanCapped = value.capped;
            }
            for (int n : request.cached.keySet()) {
                if (n > value.total || places.size() >= VisualPage.MATCHES) break;
                if (places.stream().anyMatch(spot -> spot.page == n)) continue;
                VisualPage.Spot page = new VisualPage.Spot(n, "OCR · 第 " + n + " 页");
                page.ocr = true;
                places.add(page);
            }
            // A reverse search starts at the last hit in the document.
            if (scanAll && occurrence < 0 && !places.isEmpty()) {
                int lastPage = places.stream().mapToInt(p -> p.page).max().getAsInt();
                if (lastPage != result.page) { load(lastPage, false, -1); return; }
            }
            arrange(occurrence);
            if (!term.isEmpty() && ocr.isVisible() && (request.cached.containsKey(result.page)
                    || DocumentRenderer.picture(hit.ext))
                    && places.stream().noneMatch(p -> p.page == value.page && !p.ocr)) boxes(occurrence);
        }, failure -> {
            if (!live(request)) return;
            loading = false;
            message(failure);
            image.repaint();
        });
    }

    private void arrange(int occurrence) {
        places.sort(Comparator.comparingInt(p -> p.page));
        if (places.size() > VisualPage.MATCHES) {
            // A manually opened page can fall beyond the initial scan.
            // Preserve its live boxes even when the global list is full.
            for (int i = places.size() - 1; i >= 0 && places.size() > VisualPage.MATCHES; i--)
                if (places.get(i).page != result.page) places.remove(i);
            if (places.size() > VisualPage.MATCHES) places.subList(VisualPage.MATCHES, places.size()).clear();
            scanCapped = result.capped = true;
        }
        int first = -1, last = -1;
        for (int i = 0; i < places.size(); i++) {
            if (places.get(i).page != result.page) continue;
            if (first < 0) first = i;
            last = i;
        }
        index = first < 0 ? -1 : occurrence < 0 ? last : Math.min(first + occurrence, last);
        contents.setEnabled(!result.tabs.isEmpty() || !places.isEmpty());
        priorHit.setEnabled(places.size() > 1 || index < 0 && !places.isEmpty());
        nextHit.setEnabled(priorHit.isEnabled());
        updateNote();
        scroll.getViewport().setViewPosition(new Point());
        refreshPicture(true);
    }

    private void message(String text) {
        note.setText(text);
        note.setToolTipText(" " + text);
    }

    private void updateNote() {
        if (result == null) return;
        String count = places.isEmpty() ? term.isEmpty() ? "" : "未定位" :
                (index < 0 ? "" : (index + 1) + "/") + places.size() + (result.capped ? "+" : "");
        String label = index < 0 ? result.title : places.get(index).label;
        String text = count.isEmpty() ? label : count + "   " + label;
        if (result.capped || result.warning.contains("部分") || result.warning.contains("上限")
                || result.warning.startsWith("文字层")) text = "⚠  " + text;
        note.setText(text);
        note.setToolTipText(" " + (result.warning.isEmpty() ? "" : result.warning + "   ·   ") + label);
        owner.counter.setText(count);
    }

    private void boxes() { boxes(0); }

    private void boxes(int occurrence) {
        if (loading || locating || closed || result == null || !ocr.isVisible()) return;
        if (term.isEmpty()) { owner.requestFind(); message("请先输入查找词"); return; }
        PreviewPipe request = task;
        VisualPage page = result;
        locating = true;
        ocr.setEnabled(false);
        message("正在定位本页文字…");
        request.boxes(page.image, page.page, term, PreviewPipe.BOX_BUDGET, found -> {
            if (!live(request) || page != result) return;
            locating = false;
            ocr.setEnabled(true);
            boolean typed = places.stream().anyMatch(point -> point.page == page.page && !point.ocr);
            if (!found.isEmpty() && !typed) {
                places.removeIf(point -> point.page == page.page && point.ocr);
                places.addAll(found);
                arrange(occurrence);
            } else if (typed) {
                updateNote();
                message("本页使用文字层定位");
            } else {
                updateNote();
                message("本页未定位到可靠词框");
            }
        }, error -> {
            if (!live(request)) return;
            locating = false;
            ocr.setEnabled(true);
            message(error);
        });
    }

    void search(String text, int by) {
        if (term.equals(text) && result != null) { step(by); return; }
        term = text;
        if (!loading && result != null && DocumentRenderer.picture(hit.ext) && ocr.isVisible()) {
            // Search the current page again without decoding the image or
            // starting another OCR process for a different keyword.
            task.cancelBoxes();
            locating = false;
            ocr.setEnabled(true);
            places.clear();
            arrange(0);
            if (!term.isEmpty()) boxes(by < 0 ? -1 : 0);
            return;
        }
        load(0, true, by < 0 ? -1 : 0);
    }

    void step(int by) {
        if (loading || result == null || places.isEmpty()) return;
        int target;
        if (index >= 0) target = Math.floorMod(index + by, places.size());
        else {
            target = by < 0 ? places.size() - 1 : 0;
            if (by > 0) {
                for (int i = 0; i < places.size(); i++) if (places.get(i).page > result.page) { target = i; break; }
            } else {
                for (int i = places.size() - 1; i >= 0; i--) if (places.get(i).page < result.page) { target = i; break; }
            }
        }
        go(target);
    }

    private void go(int i) {
        if (i < 0 || i >= places.size() || result == null || closed) return;
        VisualPage.Spot spot = places.get(i);
        if (spot.page != result.page) {
            int occurrence = 0;
            for (int k = i - 1; k >= 0 && places.get(k).page == spot.page; k--) occurrence++;
            load(spot.page, false, occurrence);
        } else {
            index = i;
            updateNote();
            focus();
        }
    }

    private void turn(int by) {
        if (result == null || loading) return;
        int page = result.page + by;
        if (page > 0 && page <= result.total) load(page, false, 0);
    }

    private void enterPage() {
        if (result == null) return;
        int requested = RichOffice.number(pageNumber.getText().trim(), -1);
        if (requested <= 0 || requested > result.total) {
            pageNumber.setText(Integer.toString(result.page));
            message("请输入 1 至 " + result.total + " 的页码");
        } else load(requested, false, 0);
    }

    private void showPlaces() {
        if (result == null || !contents.isShowing()) return;
        JPopupMenu menu = new JPopupMenu();
        if (!result.tabs.isEmpty()) {
            addItems(menu, 0, result.tabs.size(), true);
            if (!places.isEmpty()) menu.addSeparator();
        }
        addItems(menu, 0, places.size(), false);
        if (menu.getComponentCount() > 0) menu.show(contents, 0, contents.getHeight());
    }

    private void addItems(JPopupMenu target, int first, int end, boolean sheet) {
        for (int i = first; i < end;) {
            if (end - first > 18) {
                int count = end - first > 324 ? 324 : 18;
                int next = Math.min(end, i + count);
                JMenu group = new JMenu((sheet ? "工作表  " : "命中  ") + (i + 1) + " – " + next);
                target.add(group);
                // Build only the opened branch. Large workbooks can have
                // 1,500 hits, far more than fit into the popup at once.
                final int start = i;
                group.addMenuListener(new javax.swing.event.MenuListener() {
                    public void menuSelected(javax.swing.event.MenuEvent e) {
                        if (group.getItemCount() == 0 && result != null &&
                                next <= (sheet ? result.tabs.size() : places.size()))
                            addItems(group.getPopupMenu(), start, next, sheet);
                    }
                    public void menuDeselected(javax.swing.event.MenuEvent e) {}
                    public void menuCanceled(javax.swing.event.MenuEvent e) {}
                });
                i = next;
            } else {
                final int n = i++;
                String caption = sheet ? result.tabs.get(n).title : places.get(n).label;
                JMenuItem action = new JMenuItem();
                action.putClientProperty("html.disable", true);
                action.setText((sheet ? "工作表  " : (n == index ? "✓ " : "") + (n + 1) + "    ")
                        + VisualPage.clip(caption, 48));
                action.setToolTipText(" " + caption);
                int page = sheet ? result.tabs.get(n).page : places.get(n).page;
                action.addActionListener(e -> { if (sheet) load(page, false, 0); else go(n); });
                target.add(action);
            }
        }
    }

    private double scale() {
        if (result == null) return 1;
        if (zoom > 0) return zoom;
        return Math.min(1.0, Math.max(12, scroll.getViewport().getWidth() - 8) / (double)result.image.getWidth());
    }

    private void resize(int direction) {
        if (result == null) return;
        zoom = direction == 0 ? 0 : Math.max(.10, Math.min(3.0, scale() * (direction > 0 ? 1.33 : 1 / 1.33)));
        fit.setText(zoom == 0 ? "适宽" : Math.round(100 * zoom) + "%");
        refreshPicture(true);
    }

    private void refreshPicture(boolean target) {
        if (closed || result == null) return;
        double factor = scale();
        image.setPreferredSize(new Dimension((int)Math.ceil(result.image.getWidth() * factor) + 8,
                (int)Math.ceil(result.image.getHeight() * factor) + 8));
        image.revalidate();
        image.repaint();
        if (target) SwingUtilities.invokeLater(this::focus);
    }

    private int origin() {
        return result == null ? 0 : Math.max(4, (int)((image.getWidth() - result.image.getWidth() * scale()) / 2));
    }

    private void focus() {
        if (closed || result == null) return;
        image.repaint();
        if (index < 0 || places.get(index).boxes.isEmpty()) return;
        Rectangle r = places.get(index).boxes.get(0);
        double factor = scale();
        Rectangle box = new Rectangle(origin() + (int)(factor * r.x), 4 + (int)(factor * r.y),
                (int)Math.ceil(factor * r.width), (int)Math.ceil(factor * r.height));
        box.grow(20, 32);
        image.scrollRectToVisible(box);
    }

    private static final class PreviewBar extends javax.swing.plaf.basic.BasicScrollBarUI {
        private JButton blank() {
            JButton button = new JButton();
            button.setPreferredSize(new Dimension(0, 0));
            return button;
        }
        @Override protected JButton createIncreaseButton(int direction) { return blank(); }
        @Override protected JButton createDecreaseButton(int direction) { return blank(); }
        @Override protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
            g.setColor(bg);
            g.fillRect(r.x, r.y, r.width, r.height);
        }
        @Override protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
            g.setColor(isThumbRollover() || isDragging ? hint : DeskUI.c(0xb9c6d6, 0x465b73));
            g.fillRoundRect(r.x + 1, r.y + 1, r.width - 2, r.height - 2, 8, 8);
        }
    }

    private final class Picture extends JComponent {
        Picture() {
            setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
            MouseAdapter drag = new MouseAdapter() {
                Point start;
                @Override public void mousePressed(MouseEvent e) { start = e.getPoint(); }
                @Override public void mouseClicked(MouseEvent e) {
                    if (result == null || !SwingUtilities.isLeftMouseButton(e)) return;
                    double factor = scale();
                    double x = (e.getX() - origin()) / factor, y = (e.getY() - 4) / factor;
                    for (int i = 0; i < places.size(); i++) {
                        VisualPage.Spot spot = places.get(i);
                        if (spot.page != result.page) continue;
                        for (Rectangle r : spot.boxes) if (r.contains(x, y)) { go(i); return; }
                    }
                }
                @Override public void mouseDragged(MouseEvent e) {
                    if (start == null) return;
                    Rectangle r = getVisibleRect();
                    r.translate(start.x - e.getX(), start.y - e.getY());
                    scrollRectToVisible(r);
                }
            };
            addMouseListener(drag);
            addMouseMotionListener(drag);
        }

        @Override protected void paintComponent(Graphics graphics) {
            if (closed) return;
            if (result == null) {
                graphics.setFont(font(13, false));
                FontMetrics fm = graphics.getFontMetrics();
                String title = DeskUI.fit(fm, note.getText(), Math.max(12, getWidth() - 24), false);
                graphics.setColor(hint);
                graphics.drawString(title, Math.max(6, (getWidth() - fm.stringWidth(title)) / 2),
                        Math.max(18, getHeight() / 2));
                return;
            }
            Graphics2D g = (Graphics2D)graphics.create();
            try {
                double factor = scale();
                g.translate(origin(), 4);
                g.scale(factor, factor);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.drawImage(result.image, 0, 0, null);
                g.setStroke(new BasicStroke((float)(1.4 / factor)));
                for (int i = 0; i < places.size(); i++) {
                    VisualPage.Spot spot = places.get(i);
                    if (spot.page != result.page) continue;
                    for (Rectangle r : spot.boxes) {
                        g.setColor(i == index ? new Color(255, 168, 0, 112) : new Color(255, 224, 55, 92));
                        g.fill(r);
                        if (i == index) { g.setColor(new Color(203, 117, 0, 205)); g.draw(r); }
                    }
                }
            } finally { g.dispose(); }
        }
    }
}
