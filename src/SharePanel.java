// SPDX-License-Identifier: EPL-1.0
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.io.*;
import java.net.*;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Session controls are immediate, and deliberately never written to desk.properties. */
final class SharePanel extends DeskUI {
    private static volatile ShareServer session;
    private static boolean starting;
    private final JDialog dialog;
    private final List<Inet4Address> addresses = new ArrayList<>();
    private final JComboBox<String> host = DeskSettings.pick(-1);
    private final JComboBox<String> scope = DeskSettings.pick(-1);
    private final JTextField port = DeskSettings.field("0");
    private final JTextField link = DeskSettings.field("");
    private final JTextField fingerprint = DeskSettings.field("");
    private final JLabel state = label("", 16, true, blue);
    private final JLabel note = label("", 13, false, hint);
    private final Btn start = new Btn("开启共享", 2, this::toggle);
    private final Btn copyUrl = new Btn("复制地址", 1, () -> copy(false));
    private final Btn copyToken = new Btn("复制访问码", 1, () -> copy(true));

    static boolean activeSession() { ShareServer s = session; return s != null && s.live(); }

    static void stopSession() {
        ShareServer s = session;
        session = null;
        if (s != null) s.close();
    }

    private void copy(boolean key) {
        ShareServer s = session;
        if (s == null || !s.live()) { refreshState(); return; }
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                    new StringSelection(key ? s.token : s.origin + "/"), null);
            note.setText(key ? "已复制访问码。请仅与可信设备分享，使用后清除剪贴板。" : "已复制地址。访问码需另行复制。");
        } catch (IllegalStateException unavailable) { note.setText("剪贴板忙，请稍后重试。"); }
    }

    private void refreshState() {
        boolean on = activeSession();
        if (!on && session != null) stopSession();
        ShareServer s = session;
        state.setText(on ? "共享中   ·   已查询 " + s.count() + " 次   ·   剩余约 " + s.minutesLeft() + " 分钟"
                : starting ? "正在准备临时共享…" : "共享已关闭");
        if (on) {
            scope.setSelectedIndex(cfg.dirs.indexOf(s.scope()));
            String actualPort = s.authority.substring(s.authority.lastIndexOf(':') + 1);
            if (!port.getText().equals(actualPort)) port.setText(actualPort);
            if (!link.getText().equals(s.origin + "/")) link.setText(s.origin + "/");
            if (fingerprint.getText().isEmpty()) {
                fingerprint.setText(s.fingerprint.isEmpty() ? "回环地址 · 仅限当前电脑" : s.fingerprint);
                fingerprint.setCaretPosition(0);
            }
        } else {
            link.setText("");
            fingerprint.setText("");
        }
        start.setText(on ? "停止共享" : "开启共享");
        start.setEnabled(!starting && (on || !addresses.isEmpty() && scope.getSelectedIndex() >= 0));
        scope.setEnabled(!on && !starting);
        host.setEnabled(!on && !starting);
        port.setEnabled(!on && !starting);
        copyUrl.setEnabled(on);
        copyToken.setEnabled(on);
        if (info != null && syncLabel != null) stats();
    }

    private void toggle() {
        if (starting) return;
        if (activeSession()) {
            stopSession();
            note.setText("连接已关闭，原访问码已失效。");
            refreshState();
            return;
        }
        if (scope.getSelectedIndex() < 0 || host.getSelectedIndex() < 0) return;
        File root = cfg.dirs.get(scope.getSelectedIndex());
        Inet4Address bind = addresses.get(host.getSelectedIndex());
        int requested;
        try {
            requested = Integer.parseInt(port.getText().trim());
            if (requested != 0 && (requested < 1024 || requested > 65535)) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            note.setText("请输入 0 自动选择端口，或输入 1024 到 65535。"); return;
        }
        if (!bind.isLoopbackAddress() && JOptionPane.showConfirmDialog(dialog,
                "允许同一子网持有访问码的设备检索此目录？\n" + root + "\n\n"
                + "搜索会显示相对路径、文件大小和日期，可能透露敏感信息。\n"
                + "请在可信专用网络使用。核对浏览器证书 SHA-256 指纹后再输入访问码。\n"
                + "程序不会更改防火墙设置。", "局域网只读共享", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        starting = true;
        note.setText("请保持窗口开启，关闭将取消本次启动。");
        refreshState();
        new SwingWorker<ShareServer,Void>() {
            protected ShareServer doInBackground() throws Exception { return ShareServer.start(root, bind, requested); }
            protected void done() {
                starting = false;
                try {
                    ShareServer result = get();
                    if (!dialog.isDisplayable() || !result.live()) { result.close(); return; }
                    session = result;
                    note.setText(bind.isLoopbackAddress() ? "仅本机可用。复制地址到浏览器，再粘贴访问码。"
                            : "请先核对下方 SHA-256 指纹，再向可信设备提供访问码。");
                } catch (Exception failed) {
                    note.setText("启动失败，请确认目录可用、端口空闲且运行环境完整。");
                }
                refreshState();
            }
        }.execute();
    }

    private JPanel line(String title, JComponent control) {
        JPanel p = pane(10, 0);
        JLabel text = label(title, 14, true, ink);
        text.setPreferredSize(new Dimension(115, 34));
        p.add(text, "West");
        p.add(control);
        control.getAccessibleContext().setAccessibleName(title);
        return p;
    }

    SharePanel(Window owner) {
        dialog = new JDialog(owner, "网页与局域网搜索  ·  FolioDesk", Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel all = pane(0, 14);
        all.setOpaque(true);
        all.setBackground(bg);
        all.setBorder(new EmptyBorder(20, 22, 18, 22));
        JPanel header = pane(0, 4);
        header.add(state, "North");
        header.add(label("只读搜索 · 仅展示相对路径、大小和日期。不会提供正文或文件下载。", 13, false, hint));
        all.add(header, "North");
        Card card = new Card(14, paper, edge, 16);
        JPanel fields = new JPanel(new GridLayout(5, 1, 0, 10));
        fields.setOpaque(false);
        for (File root : cfg.dirs) scope.addItem(root.getPath());
        if (scope.getSelectedIndex() >= 0) scope.setToolTipText(" " + scope.getSelectedItem());
        scope.addActionListener(e -> scope.setToolTipText(" " + scope.getSelectedItem()));
        fields.add(line("已保存的目录", scope));
        fields.add(line("访问范围", host));
        fields.add(line("端口 · 0 自动", port));
        link.setEditable(false);
        fingerprint.setEditable(false);
        fingerprint.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        fields.add(line("浏览器地址", link));
        fields.add(line("证书 SHA-256", fingerprint));
        card.add(fields);
        all.add(card);
        JPanel foot = pane(0, 10);
        JPanel words = pane(0, 4);
        words.add(note, "North");
        words.add(label("关闭此窗口后共享继续。两小时后、保存设置或退出软件时自动停止。", 12, false, hint));
        words.add(label("API    POST /api/v1/search     ·     Bearer 访问码     ·     text/plain 关键词", 12, false, hint), "South");
        foot.add(words, "North");
        JPanel buttons = row(8);
        buttons.add(start);
        buttons.add(copyUrl);
        buttons.add(copyToken);
        buttons.add(new Btn("完成", 0, dialog::dispose));
        foot.add(buttons);
        all.add(foot, "South");
        note.setText(activeSession() ? "原共享仍在运行，可复制地址和访问码或随时停止。"
                : cfg.dirs.isEmpty() ? "请先添加并更新索引目录。" : "默认仅本机访问，局域网需手动选择专用网络地址。");
        dialog.setContentPane(all);
        dialog.setSize(716, 505);
        dialog.setMinimumSize(new Dimension(625, 462));
        dialog.setLocationRelativeTo(owner);
        dialog.getRootPane().registerKeyboardAction(e -> dialog.dispose(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        Timer timer = new Timer(3000, e -> refreshState());
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) { timer.stop(); }
            @Override public void windowOpened(WindowEvent e) {
                timer.start();
                new SwingWorker<List<Inet4Address>,Void>() {
                    protected List<Inet4Address> doInBackground() throws Exception { return ShareServer.addresses(); }
                    protected void done() {
                        if (!dialog.isDisplayable()) return;
                        try {
                            addresses.addAll(get());
                            int selectedHost = activeSession() ? -1 : 0;
                            for (Inet4Address a : addresses) {
                                host.addItem((a.isLoopbackAddress() ? "仅本机   ·   " : "局域网 HTTPS   ·   ") + a.getHostAddress());
                                if (activeSession() && session.authority.startsWith(a.getHostAddress() + ":"))
                                    selectedHost = host.getItemCount() - 1;
                            }
                            if (selectedHost < 0 && activeSession()) {
                                stopSession();
                                note.setText("共享地址已不可用，服务已停止。请重新选择地址。");
                                selectedHost = 0;
                            }
                            if (!addresses.isEmpty()) host.setSelectedIndex(Math.max(0, selectedHost));
                        } catch (Exception unavailable) { note.setText("无法获取本机地址。"); }
                        refreshState();
                    }
                }.execute();
            }
        });
        refreshState();
    }

    static void show(Window owner) { new SharePanel(owner).dialog.setVisible(true); }
}
