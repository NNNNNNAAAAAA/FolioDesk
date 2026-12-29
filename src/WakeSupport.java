// SPDX-License-Identifier: EPL-1.0
import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.swing.*;

/** Called on the Swing event thread. Only the hotkey listener waits for native messages. */
final class WakeSupport {
    static WindowsHotkey hotkey;
    private static TrayIcon tray;
    private static final Path REQUEST = DeskStart.home.toPath().resolve("show-search.request");

    static boolean requestExisting() {
        try {
            if (!Files.exists(REQUEST)) Files.createFile(REQUEST);
            return true;
        } catch (IOException e) { return false; }
    }

    static void receiveRequest() {
        try {
            if (Files.isRegularFile(REQUEST) && Files.size(REQUEST) == 0 && Files.deleteIfExists(REQUEST))
                showSearch();
        } catch (IOException ignored) {}
    }

    static String label() {
        if (hotkey != null && hotkey.active())
            return WindowsHotkey.label(hotkey.modifiers, hotkey.key) + "   唤醒";
        return DeskLibrary.cfg.wakeEnabled ? "全局快捷键不可用" : "Ctrl + K   搜索";
    }

    private static Timer pendingFocus;
    private static void focusSearch(JFrame frame) {
        if (pendingFocus != null) pendingFocus.stop();
        pendingFocus = new Timer(75, new ActionListener() {
            int remaining = 10;
            @Override public void actionPerformed(ActionEvent event) {
                Timer timer = (Timer) event.getSource();
                if (timer != pendingFocus || !frame.isShowing() || DeskUI.settings) {
                    timer.stop();
                    return;
                }
                if (!frame.isFocused() && remaining == 9) WindowsHotkey.foreground(frame);
                if (frame.isFocused() && (frame.getExtendedState() & Frame.ICONIFIED) == 0) {
                    if (DeskUI.input.isFocusOwner()) {
                        DeskUI.input.selectAll();
                        timer.stop();
                        return;
                    }
                    DeskUI.input.requestFocusInWindow();
                }
                if (--remaining == 0) timer.stop();
            }
        });
        pendingFocus.setInitialDelay(0);
        pendingFocus.start();
    }

    static void stopFocus() {
        if (pendingFocus != null) pendingFocus.stop();
        pendingFocus = null;
    }

    private static void wake() {
        TrayMenu.dismiss();
        if (DeskLibrary.cfg.quickWindow && !DeskUI.settings && !DeskUI.busy) QuickSearch.show();
        else showSearch();
    }

    static void showSearch() {
        TrayMenu.dismiss();
        QuickSearch.hide();
        JFrame frame = DeskUI.frame;
        if (!frame.isVisible()) frame.setVisible(true);
        if ((frame.getExtendedState() & Frame.ICONIFIED) != 0)
            frame.setExtendedState(frame.getExtendedState() & ~Frame.ICONIFIED);
        Window target = frame;
        for (Window w : Window.getWindows()) {
            if (w.isShowing() && w instanceof Dialog && ((Dialog) w).isModal()) target = w;
        }
        target.toFront();
        WindowsHotkey.foreground(target);
        target.requestFocus();
        if (target == frame) focusSearch(frame);
    }

    static void exit() {
        if (DeskUI.busy) {
            showSearch();
            JOptionPane.showMessageDialog(DeskUI.frame, "索引或识别正在运行，请等待完成或先停止任务。");
            return;
        }
        if (DeskUI.settings) { showSearch(); return; }
        SharePanel.stopSession();
        if (hotkey != null) hotkey.close();
        removeTray();
        System.exit(0);
    }

    static void closeWindow() {
        if (tray != null && DeskLibrary.cfg.closeToTray) DeskUI.frame.setVisible(false);
        else exit();
    }

    private static void removeTray() {
        TrayMenu.dismiss();
        if (tray != null) SystemTray.getSystemTray().remove(tray);
        tray = null;
    }

    private static void ensureTray() throws IOException {
        if (tray != null) return;
        if (!SystemTray.isSupported()) throw new IOException("当前系统不支持托盘，请关闭收起到托盘选项。");
        TrayIcon icon = new TrayIcon(DeskUI.frame.getIconImage(), "FolioDesk");
        icon.setImageAutoSize(true);
        icon.addMouseListener(new MouseAdapter() {
            @Override public void mouseReleased(MouseEvent e) {
                if (tray == icon && (e.isPopupTrigger() || e.getButton() == MouseEvent.BUTTON3))
                    TrayMenu.open(e.getPoint());
            }
            @Override public void mouseClicked(MouseEvent e) {
                if (tray != icon) return;
                if (e.getButton() == MouseEvent.BUTTON1) showSearch();
                else if (e.getButton() == MouseEvent.BUTTON3 && !TrayMenu.visible()) TrayMenu.open(e.getPoint());
            }
        });
        try {
            SystemTray.getSystemTray().add(icon);
            tray = icon;
        } catch (AWTException e) { throw new IOException("无法创建系统托盘图标。", e); }
    }

    // Register the new binding first. A conflict or failed save must leave the old key working.
    static boolean needsTray(DeskStart.Config config) {
        return config.closeToTray || config.startHidden;
    }

    static void apply(DeskStart.Config next, boolean save) throws Exception {
        apply(next, save, null);
    }

    static void apply(DeskStart.Config next, boolean save, StartupRegistration.Change startup) throws Exception {
        WindowsHotkey old = hotkey;
        WindowsHotkey candidate = null;
        boolean hadTray = tray != null;
        try {
            if (next.wakeEnabled) {
                if (old != null && old.active() && old.modifiers == next.wakeMods && old.key.equals(next.wakeKey))
                    candidate = old;
                else candidate = new WindowsHotkey(next.wakeMods, next.wakeKey, WakeSupport::wake);
            }
            if (needsTray(next)) ensureTray();
            if (save) StartupRegistration.save(next, startup);
        } catch (Exception e) {
            if (candidate != null && candidate != old) candidate.close();
            if (!hadTray) removeTray();
            throw e;
        }
        hotkey = candidate;
        if (old != null && old != hotkey) old.close();
        if (!needsTray(next)) removeTray();
        if (tray != null) tray.setToolTip(hotkey == null ? "FolioDesk" :
                "FolioDesk  ·  " + WindowsHotkey.label(hotkey.modifiers, hotkey.key));
    }

    static void start() {
        try {
            apply(DeskLibrary.cfg, false);
        } catch (Exception e) {
            // Never strand a hidden window if the tray or shortcut could not be registered.
            if (!DeskUI.frame.isVisible()) DeskUI.frame.setVisible(true);
            if (needsTray(DeskLibrary.cfg)) {
                try { ensureTray(); } catch (Exception ignored) {}
            }
            JOptionPane.showMessageDialog(DeskUI.frame, e.getMessage() + "\n请在设置中心的“快捷键与后台”中调整。");
        }
        DeskUI.stats();
    }
}
