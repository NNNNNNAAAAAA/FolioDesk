// SPDX-License-Identifier: EPL-1.0
import java.awt.*;
import java.awt.event.*;
import java.util.Locale;
import javax.swing.*;

/** Windows can substitute a non-CJK font in its native AWT tray menu. Render
 * these three commands with the same Java2D text path as the main window. */
final class TrayMenu extends JDialog {
    private static TrayMenu current;
    final JButton[] rows = new JButton[3];

    static boolean visible() {
        return current != null && current.isShowing();
    }

    static void dismiss() {
        if (current != null) current.dispose();
    }

    @Override public void dispose() {
        if (current == this) current = null;
        super.dispose();
    }

    static void open(Point anchor) {
        dismiss();
        PointerInfo pointer = MouseInfo.getPointerInfo();
        GraphicsConfiguration gc = pointer == null ? DeskUI.frame.getGraphicsConfiguration()
                : pointer.getDevice().getDefaultConfiguration();
        if (pointer != null) anchor = pointer.getLocation();
        int size = 14 + DeskLibrary.cfg.scale;
        Font font = chooseFont(size, DeskLibrary.cfg.family, "Microsoft YaHei UI", "Microsoft YaHei",
                "DengXian", "SimSun", "Noto Sans CJK SC", "Noto Sans SC", "Source Han Sans SC",
                "Microsoft JhengHei UI", "SimHei", Font.DIALOG);
        TrayMenu popup = new TrayMenu(gc, font, size, WakeSupport::showSearch,
                () -> { WakeSupport.showSearch(); DeskUI.options(); }, WakeSupport::exit);
        current = popup;
        popup.present(anchor);
    }

    // Only the explicit logical fallback may use Java's composite font.
    // Unknown face names otherwise map silently to Dialog.
    static Font chooseFont(int size, String... names) {
        for (String name : names) {
            Font f = new Font(name, Font.PLAIN, size);
            if (Font.DIALOG.equalsIgnoreCase(f.getFamily(Locale.ENGLISH)) && !Font.DIALOG.equalsIgnoreCase(name))
                continue;
            if (f.canDisplayUpTo("打开搜索设置中心退出 FolioDesk") == -1) return f;
        }
        return null;
    }

    static Point position(Point anchor, Rectangle bounds, Insets insets, Dimension size) {
        int left = bounds.x + insets.left, top = bounds.y + insets.top;
        int right = bounds.x + bounds.width - insets.right;
        int bottom = bounds.y + bounds.height - insets.bottom;
        int x = anchor.x - size.width / 2;
        int y = anchor.y - size.height - 6;
        if (y < top) y = anchor.y + 6;
        return new Point(Math.max(left, Math.min(x, right - size.width)),
                         Math.max(top, Math.min(y, bottom - size.height)));
    }

    void present(Point anchor) {
        GraphicsConfiguration gc = getGraphicsConfiguration();
        setLocation(position(anchor, gc.getBounds(), getToolkit().getScreenInsets(gc), getSize()));
        setVisible(true);
        WindowsHotkey.foreground(this);
        requestFocus();
        rows[0].requestFocusInWindow();
    }

    TrayMenu(GraphicsConfiguration gc, Font font, int size, Runnable search, Runnable settings, Runnable exit) {
        super((Window)null, "FolioDesk · 托盘菜单", Dialog.ModalityType.MODELESS, gc);
        setType(Window.Type.UTILITY);
        setUndecorated(true);
        setResizable(false);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setModalExclusionType(Dialog.ModalExclusionType.APPLICATION_EXCLUDE);
        setAlwaysOnTop(true);
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBackground(DeskUI.paper);
        panel.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(DeskUI.edge),
                BorderFactory.createEmptyBorder(5, 5, 5, 5)));
        setContentPane(panel);
        String[] names = font == null ? new String[]{"Open search", "Settings", "Exit FolioDesk"}
                                      : new String[]{"打开搜索", "设置中心", "退出 FolioDesk"};
        if (font == null) font = new Font("Segoe UI", Font.PLAIN, size);
        Runnable[] actions = {search, settings, exit};
        FontMetrics fm = panel.getFontMetrics(font);
        int width = 172;
        for (String name : names) width = Math.max(width, fm.stringWidth(name) + 60);
        Dimension rowSize = new Dimension(width, Math.max(34, fm.getHeight() + 14));
        for (int i = 0; i < rows.length; i++) {
            if (i == 2) {
                panel.add(Box.createVerticalStrut(4));
                JPanel line = new JPanel(null);
                line.setBackground(DeskUI.edge);
                line.setAlignmentX(Component.LEFT_ALIGNMENT);
                line.setPreferredSize(new Dimension(width, 1));
                line.setMaximumSize(line.getPreferredSize());
                panel.add(line);
                panel.add(Box.createVerticalStrut(4));
            }
            final int index = i;
            JButton b = rows[i] = new Row(names[i], font, i);
            b.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.setMinimumSize(rowSize);
            b.setPreferredSize(rowSize);
            b.setMaximumSize(rowSize);
            b.addActionListener(e -> { dispose(); actions[index].run(); });
            b.addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { b.requestFocusInWindow(); }
            });
            bindRow(b, "UP", () -> rows[(index+2)%3].requestFocusInWindow());
            bindRow(b, "DOWN", () -> rows[(index+1)%3].requestFocusInWindow());
            bindRow(b, "ENTER", () -> b.doClick(0));
            panel.add(b);
        }
        DeskUI.bind(panel, "ESCAPE", this::dispose);
        addWindowFocusListener(new WindowAdapter() {
            @Override public void windowLostFocus(WindowEvent e) { dispose(); }
        });
        pack();
    }

    private static void bindRow(JButton button, String key, Runnable action) {
        button.getInputMap().put(KeyStroke.getKeyStroke(key), key);
        button.getActionMap().put(key, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { action.run(); }
        });
    }

    private static final class Row extends JButton {
        final int index;
        Row(String name, Font font, int index) {
            super(name);
            this.index = index;
            setFont(font);
            setRolloverEnabled(true);
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D a = (Graphics2D)g.create();
            DeskUI.aa(a);
            Window popup = SwingUtilities.getWindowAncestor(this);
            boolean selected = isFocusOwner() || (getModel().isRollover() && (popup == null || !popup.isFocused()));
            if (selected) {
                a.setColor(DeskUI.tint);
                a.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
            }
            a.setColor(selected ? DeskUI.blue : DeskUI.hint);
            a.translate(11, (getHeight()-18)/2);
            a.setStroke(new BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            if (index == 0) {
                a.drawOval(2, 2, 10, 10);
                a.drawLine(11, 11, 16, 16);
            } else if (index == 1) {
                a.drawLine(2, 5, 5, 5); a.drawOval(5, 3, 4, 4); a.drawLine(9, 5, 16, 5);
                a.drawLine(2, 13, 9, 13); a.drawOval(9, 11, 4, 4); a.drawLine(13, 13, 16, 13);
            } else {
                a.drawArc(2, 2, 14, 14, 123, 294);
                a.drawLine(9, 1, 9, 8);
            }
            a.translate(-11, -(getHeight()-18)/2);
            a.setFont(getFont());
            FontMetrics fm = a.getFontMetrics();
            a.setColor(selected ? DeskUI.blue : DeskUI.ink);
            a.drawString(getText(), 40, (getHeight()-fm.getHeight())/2 + fm.getAscent());
            a.dispose();
        }
    }
}
