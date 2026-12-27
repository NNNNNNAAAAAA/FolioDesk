// SPDX-License-Identifier: EPL-1.0

import java.awt.Window;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import javax.swing.*;

/** Explorer sends a directory, never a command or a new source to index. */
final class FolderRequests extends DeskUI {
    static final String ARG = "--folder=";
    private static final String MAGIC = "FolioDesk directory 1\n";
    private static final java.util.Deque<String> waiting = new java.util.ArrayDeque<>();
    static final Path REQUEST = home.toPath().resolve("folder.request");

    static String decode(String arg) throws IOException {
        if (arg == null || !arg.startsWith(ARG) || arg.length() > 18000) throw new IOException("目录参数无效。");
        try {
            byte[] raw = Base64.getDecoder().decode(arg.substring(ARG.length()));
            String value = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString();
            local(value);
            return value;
        } catch (IllegalArgumentException ex) { throw new IOException("无法读取目录参数。", ex); }
    }

    private static Path local(String value) throws IOException {
        if (value == null || value.length() > 4096 || value.chars().anyMatch(Character::isISOControl)
                || value.startsWith("\\\\") || value.startsWith("//")
                || File.separatorChar == '\\' && !value.matches("[A-Za-z]:\\\\[^:]+"))
            throw new IOException("请选择本机的资料目录。");
        try {
            Path path = Paths.get(value);
            if (path.isAbsolute() && path.getParent() != null && path.equals(path.normalize())) return path;
        } catch (InvalidPathException ignored) {}
        throw new IOException("目录路径无效。");
    }

    // Validate the configured lexical root before any filesystem access.
    static int rootFor(String value) throws IOException {
        Path dir = local(value);
        for (int i = 0; i < cfg.dirs.size(); i++) {
            Path root = cfg.dirs.get(i).toPath();
            if (!dir.startsWith(root) || cfg.blocked(value)) continue;
            try {
                Path p = root;
                for (int j = root.getNameCount(); j <= dir.getNameCount(); j++) {
                    if (j > root.getNameCount()) p = p.resolve(dir.getName(j - 1));
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!a.isDirectory() || a.isOther() || a.isSymbolicLink())
                        throw new IOException();
                }
                if (Files.isReadable(dir) && dir.toRealPath().startsWith(root.toRealPath())) return i + 1;
            } catch (IOException | SecurityException ignored) {}
            throw new IOException("目录已移动、不可读或包含链接，未更改范围。");
        }
        throw new IOException("该目录不在当前索引范围内，未添加目录。");
    }

    static void select(String value) throws IOException {
        int position = rootFor(value);
        File folder = new File(value);
        folderScope = position;
        subfolder = folder.equals(cfg.dirs.get(position - 1)) ? null : folder;
    }

    static void post(String value) throws IOException {
        local(value);
        Path tmp = Files.createTempFile(home.toPath(), "folder-", ".part");
        try {
            Files.write(tmp, (MAGIC + value).getBytes(StandardCharsets.UTF_8));
            // An outstanding request belongs to another launch. Never replace an unrelated file.
            Files.move(tmp, REQUEST);
        } catch (FileAlreadyExistsException ex) {
            throw new IOException("另一个目录请求正在处理中，请稍后重试。", ex);
        } finally { Files.deleteIfExists(tmp); }
    }

    static String take() throws IOException {
        if (!Files.isRegularFile(REQUEST, LinkOption.NOFOLLOW_LINKS)) return null;
        BasicFileAttributes a = Files.readAttributes(REQUEST, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile() || a.isSymbolicLink() || a.isOther() || a.size() <= MAGIC.length() || a.size() > 16384) return null;
        byte[] raw = new byte[(int)a.size()];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(REQUEST, LinkOption.NOFOLLOW_LINKS))) {
            in.readFully(raw);
            if (in.read() != -1) return null;
        }
        String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString();
        if (!text.startsWith(MAGIC)) return null;
        Files.delete(REQUEST);
        if (Math.abs(System.currentTimeMillis() - a.lastModifiedTime().toMillis()) > 120000) return null;
        return text.substring(MAGIC.length());
    }

    static void receive() {
        // Drain the single-instance mailbox even while a long index operation or a dialog is active.
        try {
            if (waiting.size() < DeskTabs.LIMIT) {
                String request = take();
                if (request != null && !waiting.contains(request)) waiting.addLast(request);
            }
        } catch (IOException ignored) { /* Another launch can still be writing. */ }
        if (settings || busy || waiting.isEmpty()) return;
        if (!DeskTabs.blank() && DeskTabs.countTabs() >= DeskTabs.LIMIT) {
            meta.setText("有待打开的目录，请先关闭一个标签");
            return;
        }
        openDirectory(waiting.removeFirst());
    }

    static void openDirectory(String value) {
        WakeSupport.showSearch();
        try {
            int position = rootFor(value);
            if (!DeskTabs.blank() && !DeskTabs.add()) return;
            File folder = new File(value);
            folderScope = position;
            subfolder = folder.equals(cfg.dirs.get(position - 1)) ? null : folder;
            DeskTabs.syncControls();
            showHits();
            meta.setText("搜索范围    " + folder.getPath());
            meta.setToolTipText(" " + folder.getPath());
            input.requestFocusInWindow();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(frame, e.getMessage(), "在目录中搜索", JOptionPane.INFORMATION_MESSAGE);
        }
    }

    static int command(String action) throws Exception {
        if (!PortableUpdates.available() || !action.matches("status|enable|disable|refresh")) return 1;
        File exe = new File(classes().getParentFile(), "FolioDesk.exe");
        Process helper = new ProcessBuilder(exe.getCanonicalPath(), "--menu-" + action)
                .directory(exe.getParentFile()).start();
        if (!helper.waitFor(12, TimeUnit.SECONDS)) return 1;
        return helper.exitValue();
    }

    static void menu(Window owner) {
        runMenu(owner, "status");
    }

    private static void runMenu(Window owner, String action) {
        JDialog d = QueryPanel.dialog(owner, "资源管理器目录菜单", 550, 287);
        d.add(QueryPanel.heading("资源管理器目录菜单", "作用范围为当前 Windows 用户。便携版移动或删除前请先移除菜单。"), "North");
        JLabel message = label("正在核对当前用户的菜单…", 13, false, ink);
        d.add(message);
        JPanel footer = pane(10, 0);
        footer.add(new Btn("关闭", 0, d::dispose), "East");
        d.add(footer, "South");
        worker.execute(() -> {
            int result;
            try { result = command(action); } catch (Exception ex) { result = 1; }
            int code = result;
            SwingUtilities.invokeLater(() -> {
                if (!d.isDisplayable()) return;
                if (code == 4) message.setText("同名菜单来自其他安装或已被改动，已保留原设置。");
                else if (code != 0 && code != 3) message.setText("菜单操作未完成，请检查便携版位置和用户权限。");
                else if (!action.equals("status")) message.setText(action.equals("enable") ?
                        "已启用。在文件夹右键的“显示更多选项”中查看。" : "已移除当前安装注册的目录菜单。");
                else {
                    boolean on = code == 0;
                    message.setText(on ? "已启用「用 FolioDesk 搜索此目录」。" : "未启用。启用后只搜索已配置的目录和子目录。");
                    footer.add(new Btn(on ? "立即移除菜单" : "立即启用菜单", 1, () -> {
                        d.dispose();
                        SwingUtilities.invokeLater(() -> runMenu(owner, on ? "disable" : "enable"));
                    }), "West");
                    footer.revalidate();
                    footer.repaint();
                }
            });
        });
        QueryPanel.present(d);
    }
}
