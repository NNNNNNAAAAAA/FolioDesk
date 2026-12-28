// SPDX-License-Identifier: EPL-1.0
import java.io.File;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import javax.swing.JOptionPane;
import javax.swing.Timer;

// Only the Windows portable package contains the native update client.
final class PortableUpdates {
    private static File bundle() throws Exception {
        return DeskStart.classes().getParentFile();
    }

    static boolean available() {
        try {
            return new File(bundle(), "FolioDesk.exe").isFile() &&
                   new File(bundle(), "VERSION").isFile();
        } catch (Exception ex) { return false; }
    }

    static String version() {
        try {
            byte[] data = Files.readAllBytes(new File(bundle(), "VERSION").toPath());
            return new String(data, StandardCharsets.UTF_8).trim();
        } catch (Exception ex) { return ""; }
    }

    static void check(boolean silent) {
        try {
            if (!available()) return;
            File exe = new File(bundle(), "FolioDesk.exe");
            new ProcessBuilder(exe.getCanonicalPath(), silent ? "--silent" : "--check")
                    .directory(bundle()).start();
        } catch (Exception e) {
            if (!silent) JOptionPane.showMessageDialog(DeskUI.frame, "无法启动更新程序。");
        }
    }

    static void schedule() {
        if (!available()) return;
        // Let startup settle first. Only the active installed bundle can maintain old packages.
        Timer maintenance = new Timer(120000, e -> {
            if (DeskUI.busy || DeskUI.settings || DeskTabs.anyQuery() || QuickSearch.visible()) return;
            ((Timer)e.getSource()).stop();
            boolean prune = DeskLibrary.cfg.pruneVersions;
            DeskUI.worker.execute(() -> {
                try {
                    File exe = new File(bundle(), "FolioDesk.exe");
                    new ProcessBuilder(exe.getCanonicalPath(), prune ? "--maintain" : "--maintain-no-prune")
                            .directory(bundle()).start();
                } catch (Exception ignored) { /* A later launch can try again. */ }
            });
        });
        maintenance.start();
        Timer timer = new Timer(3600000, e -> {
            if (DeskLibrary.cfg.programUpdates && !DeskUI.busy && !DeskUI.settings) check(true);
        });
        timer.setInitialDelay(30000);
        timer.start();
    }
}
