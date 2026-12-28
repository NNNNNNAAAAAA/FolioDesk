// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** The native per-user registration is authoritative. Never copy opt-in between installations. */
final class StartupRegistration {
    static final int OFF = 0, ERROR = 1, FOREIGN = 4, STALE = 5, LONG_PATH = 6, ON = 10, DELAYED = 11;

    private StartupRegistration() {}

    static boolean known(int value) {
        return value == OFF || value == ON || value == DELAYED;
    }

    private static int command(String... args) throws IOException {
        if (!PortableUpdates.available()) throw new IOException("请使用 Windows 便携版设置开机自启。");
        ProcessBuilder pb = new ProcessBuilder();
        try {
            File exe = new File(DeskStart.classes().getParentFile(), "FolioDesk.exe");
            pb.command().add(exe.getCanonicalPath());
            pb.directory(exe.getParentFile());
        } catch (Exception ex) { throw new IOException("找不到 FolioDesk 启动器。", ex); }
        for (String arg : args) pb.command().add(arg);
        Process p = pb.start();
        try {
            if (!p.waitFor(6, TimeUnit.SECONDS)) throw new IOException("启动项响应超时，请重新打开设置核对状态。");
            return p.exitValue();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("已停止检查启动项。", stopped);
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    static int read() {
        try { return command("--startup-status"); }
        catch (IOException | SecurityException ex) { return ERROR; }
    }

    interface Writer {
        void replace(int expected, int next) throws IOException;
    }

    static void replace(int expected, int next) throws IOException {
        if (!known(expected) || !known(next)) throw new IOException("启动项状态无效。");
        int status = command("--startup-set", Integer.toString(expected), Integer.toString(next));
        if (status == FOREIGN) throw new IOException("同名启动项属于其他安装或已被改动，已保留。");
        if (status == STALE) throw new IOException("启动项已变化，请重新打开设置核对。");
        if (status == LONG_PATH) throw new IOException("启动命令太长，请将便携版放到较短的本地路径。");
        if (status != 0) throw new IOException("无法更改当前用户的启动项，请检查权限。");
    }

    static final class Change {
        final int before, after;
        final Writer writer;
        Change(int before, int after, Writer writer) {
            if (!known(before) || !known(after)) throw new IllegalArgumentException("Invalid startup state");
            this.before = before;
            this.after = after;
            this.writer = writer;
        }
    }

    static Change change(int current, boolean enable, boolean delay) {
        if (!known(current)) return null;
        int target = !enable ? OFF : delay ? DELAYED : ON;
        return target == current ? null : new Change(current, target, StartupRegistration::replace);
    }

    // Only after hotkey and tray validation. A failed atomic profile write rolls the
    // startup registration back, but never overrides a concurrent external change.
    static void save(DeskStart.Config next, Change change) throws Exception {
        if (change == null) { next.save(); return; }
        change.writer.replace(change.before, change.after);
        try {
            next.save();
        } catch (Exception failure) {
            try { change.writer.replace(change.after, change.before); }
            catch (Exception undo) {
                failure.addSuppressed(undo);
                throw new IOException("设置未保存，启动项还原失败，请重新打开设置核对。", failure);
            }
            throw failure;
        }
    }
}
