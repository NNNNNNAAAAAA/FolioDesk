// SPDX-License-Identifier: EPL-1.0
import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import java.awt.Window;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;

/** A single Windows registration. No keyboard hooks, raw input, or polling. */
final class WindowsHotkey implements AutoCloseable {
    private static final int ID = 0x4644, WM_HOTKEY = 0x312, WM_QUIT = 0x12, MOD_NOREPEAT = 0x4000;
    final int modifiers;
    final String key;
    final Thread thread;
    final CountDownLatch ready = new CountDownLatch(1);
    private final Runnable wake;
    private volatile String problem;
    private volatile int threadId;
    private volatile boolean closed;

    static int code(String value) {
        if (value.matches("[A-Z0-9]")) return value.charAt(0);
        if (value.equals("Space")) return 0x20;
        if (value.matches("F([1-9]|10|11)")) return 0x6f + Integer.parseInt(value.substring(1));
        return 0;
    }

    static String label(int mods, String key) {
        return ((mods & 8) != 0 ? "Win + " : "") + ((mods & 2) != 0 ? "Ctrl + " : "")
            + ((mods & 1) != 0 ? "Alt + " : "") + ((mods & 4) != 0 ? "Shift + " : "")
            + (key.equals("Space") ? "空格" : key);
    }

    private static int user(String name, Object... args) {
        return Function.getFunction("user32", name, Function.ALT_CONVENTION).invokeInt(args);
    }

    static void foreground(Window window) {
        try {
            if (!window.isShowing()) return;
            com.sun.jna.Pointer handle = Native.getWindowPointer(window);
            if (user("IsIconic", handle) != 0) user("ShowWindow", handle, 9); // SW_RESTORE
            user("SetForegroundWindow", handle);
        } catch (LinkageError | RuntimeException unsupported) {
            // The Swing focus request still works on the active desktop.
        }
    }

    WindowsHotkey(int modifiers, String key, Runnable wake) throws IOException {
        if (modifiers < 1 || modifiers > 15 || (modifiers & 11) == 0 || code(key) == 0)
            throw new IOException("请至少选择 Win、Ctrl、Alt 中的一项，再选择一个主键。");
        this.modifiers = modifiers;
        this.key = key;
        this.wake = wake;
        thread = new Thread(this::listen, "FolioDesk global hotkey");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!ready.await(5, TimeUnit.SECONDS)) {
                close();
                throw new IOException("Windows 未及时响应快捷键注册请求。");
            }
        } catch (InterruptedException e) {
            close();
            Thread.currentThread().interrupt();
            throw new IOException("已中断快捷键注册。", e);
        }
        if (problem != null) throw new IOException(problem);
    }

    private void listen() {
        boolean registered = false;
        try {
            Memory msg = new Memory(64);
            // Create the thread message queue before publishing its identifier.
            user("PeekMessageW", msg, null, 0, 0, 0);
            threadId = Function.getFunction("kernel32", "GetCurrentThreadId", Function.ALT_CONVENTION)
                .invokeInt(new Object[0]);
            if (closed) return;
            registered = user("RegisterHotKey", null, ID, modifiers | MOD_NOREPEAT, code(key)) != 0;
            if (!registered) {
                problem = label(modifiers, key) + " 已被占用或由系统保留，请换一组快捷键。";
                return;
            }
            ready.countDown();
            while (!closed && user("GetMessageW", msg, null, 0, 0) > 0) {
                if (msg.getInt(Native.POINTER_SIZE) == WM_HOTKEY && msg.getInt(Native.POINTER_SIZE * 2) == ID)
                    SwingUtilities.invokeLater(() -> { if (!closed) wake.run(); });
            }
        } catch (LinkageError | RuntimeException e) {
            problem = "Windows 全局快捷键组件不可用。";
        } finally {
            ready.countDown();
            if (registered) user("UnregisterHotKey", null, ID);
            threadId = 0;
        }
    }

    boolean active() { return !closed && threadId != 0 && thread.isAlive(); }

    @Override public void close() {
        closed = true;
        int target = threadId;
        if (target != 0) user("PostThreadMessageW", target, WM_QUIT, 0, 0);
        try { thread.join(800); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
