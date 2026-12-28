// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import javax.swing.*;

/** Uses a private profile and a simulated registration writer. No Windows startup changes. */
public final class StartupSmoke18 {
    static Path folder;
    static DeskStart.Config conf;

    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static void begin() throws Exception {
        Path root = Files.createTempDirectory("FolioDesk-18-").toRealPath();
        Path profile = Files.createDirectory(root.resolve("profile"));
        folder = Files.createDirectory(root.resolve("资料 + test"));
        System.setProperty("desk.home", profile.toString());
        Files.write(profile.resolve("desk.properties"), Arrays.asList("programUpdates=false",
                "watch=false", "language=zh-Hans-CN", "reserve=2", "retained=true"), StandardCharsets.US_ASCII);
        conf = DeskStart.Config.load();
        require(!conf.startHidden && !conf.closeToTray && conf.trimIdle && !conf.wakeEnabled, "legacy defaults");
        require(!DeskUI.startInTray(conf,false,null,false), "implicit tray start");
        conf.dirs.add(folder.toFile());
        conf.startHidden = true;
        conf.validate();
        conf.save();
        conf = DeskStart.Config.load();
        require(conf.startHidden && !conf.closeToTray && WakeSupport.needsTray(conf), "independent tray startup");
        require(DeskUI.startInTray(conf,false,null,false), "normal hidden start");
        require(!DeskUI.startInTray(conf,true,null,false) && !DeskUI.startInTray(conf,false,"directory",false)
                && !DeskUI.startInTray(conf,false,null,true), "forced foreground");
        require("true".equals(conf.p.getProperty("retained")) && OcrLanguages.ZH.equals(conf.language),
                "legacy OCR or configuration lost");
        require(!conf.p.containsKey("runAtLogin"), "portable copy should not opt in to startup");
        DeskLibrary.init();
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        DeskUI.readNames();
    }

    private static void transactions() throws Exception {
        require(StartupRegistration.change(0,false,true)==null &&
                StartupRegistration.change(4,true,true)==null &&
                StartupRegistration.change(1,false,false)==null, "unexpected profile side effect");
        ArrayList<String> actions = new ArrayList<>();
        StartupRegistration.Change update = new StartupRegistration.Change(0,11,
                (a,b) -> actions.add(a + "->" + b));
        DeskStart.Config bad = new DeskStart.Config() {
            @Override void save() throws IOException { throw new IOException("fixture"); }
        };
        try {
            StartupRegistration.save(bad,update);
            throw new AssertionError("profile failure ignored");
        } catch (IOException expected) {
            require("fixture".equals(expected.getMessage()) &&
                actions.equals(Arrays.asList("0->11","11->0")), "missing compensation");
        }
        byte[] before = Files.readAllBytes(DeskStart.conf.toPath());
        try {
            StartupRegistration.save(new DeskStart.Config(),new StartupRegistration.Change(0,10,
                    (a,b) -> { throw new IOException("blocked"); }));
            throw new AssertionError("registration failure ignored");
        } catch (IOException expected) {
            require("blocked".equals(expected.getMessage()) && Arrays.equals(before,Files.readAllBytes(DeskStart.conf.toPath())),
                    "profile changed after registration failure");
        }
        actions.clear();
        StartupRegistration.save(conf, update);
        require(actions.equals(Collections.singletonList("0->11")), "duplicate registration");
    }

    private static void settings() throws Exception {
        DeskUI.window(false);
        require(!DeskUI.frame.isVisible(), "flashed at startup");
        DeskSettings page = new DeskSettings();
        try {
            page.loginRead = true; // use deterministic mock states, never access native startup
            page.box.addNotify();
            page.tab(6);
            page.showLoginState(0);
            require(page.runAtLogin.isEnabled() && !page.runAtLogin.isSelected() &&
                    !page.loginDelay.isEnabled() && page.loginChange()==null,"defaults");
            page.runAtLogin.doClick(0);
            require(page.loginDelay.isEnabled() && page.loginChange().after==10,"enable");
            page.loginDelay.doClick(0);
            require(page.loginChange().after==11,"delay");
            page.showLoginState(11);
            require(page.loginChange()==null && page.loginDelay.isSelected(),"loaded delay");
            page.runAtLogin.doClick(0);
            require(page.loginChange().after==0 && !page.loginDelay.isEnabled(),"disable");
            page.showLoginState(4);
            require(!page.runAtLogin.isEnabled() && !page.loginDelay.isEnabled() && page.loginChange()==null,
                    "protect foreign entry");
            page.showLoginState(10);
            require(page.loginChange()==null && !page.loginDelay.isSelected(), "immediate");
            page.backgroundTrim.doClick(0);
            require(!page.trimIdle.isSelected(), "background to storage sync");
            page.trimIdle.doClick(0);
            require(page.backgroundTrim.isSelected(), "storage to background sync");
            page.collect();
            require(page.draft.trimIdle && page.draft.startHidden && !page.draft.closeToTray, "independent options");
            page.box.setSize(808,515);
            page.box.validate();
            for (JToggleButton control : Arrays.asList(page.loginDelay, page.runAtLogin,
                    page.closeToTray, page.backgroundTrim, page.startHidden)) {
                require(control.getWidth()>=control.getPreferredSize().width &&
                        control.getAccessibleContext().getAccessibleName()!=null,"small layout");
            }
            String images = System.getProperty("desk.testImages");
            if (images != null) {
                WorkflowSmoke.images = Files.createDirectories(Paths.get(images));
                page.box.setSize(955,690);
                page.box.validate();
                WorkflowSmoke.render(page.box.getContentPane(),"startup18");
            }
        } finally { page.box.dispose(); }
    }

    private static void idle() {
        DeskUI.hits = new ArrayList<>();
        for (int i=0;i<320;i++) DeskUI.hits.add(new DeskUI.Hit("sample"+i+".txt",0,1));
        DeskUI.input.setText("示例订单");
        DeskUI.last = DeskUI.input.getText().trim();
        long t = TimeUnit.SECONDS.toNanos(1), five = TimeUnit.MINUTES.toNanos(5);
        DeskLibrary.cfg.trimIdle=false;
        IdleMemory.checkIdle(t);
        IdleMemory.checkIdle(t+=five);
        require(DeskUI.hits.size()==320,"trim while disabled");
        DeskLibrary.cfg.trimIdle=true;
        DeskUI.busy=true;
        IdleMemory.checkIdle(t+=five);
        DeskUI.busy=false;
        DeskUI.querying=true;
        IdleMemory.checkIdle(t+=five);
        DeskUI.querying=false;
        DeskUI.settings=true;
        IdleMemory.checkIdle(t+=five);
        DeskUI.settings=false;
        IdleMemory.checkIdle(t);
        IdleMemory.checkIdle(t+five-1);
        require(DeskUI.hits.size()==320,"released before five idle minutes");
        IdleMemory.checkIdle(t+five);
        require(DeskUI.hits.isEmpty() && DeskUI.last.isEmpty() && "示例订单".equals(DeskUI.input.getText()),
                "large results retained or input lost");
        require(Files.isDirectory(DeskLibrary.dir.toPath()), "index removed");
    }

    private static void tray() throws Exception {
        if (!java.awt.SystemTray.isSupported()) throw new AssertionError("Windows tray unavailable");
        java.awt.SystemTray tray = java.awt.SystemTray.getSystemTray();
        int old = tray.getTrayIcons().length;
        WakeSupport.apply(conf,false);
        require(!DeskUI.frame.isVisible() && tray.getTrayIcons().length==old+1,"tray without window");
        conf.closeToTray=true;
        WakeSupport.apply(conf,false);
        require(tray.getTrayIcons().length==old+1,"duplicate tray icon");
        conf.startHidden=conf.closeToTray=false;
        WakeSupport.apply(conf,false);
        require(tray.getTrayIcons().length==old,"tray cleanup");
    }

    public static void main(String[] args) {
        try {
            begin();
            transactions();
            boolean checkTray = Arrays.asList(args).contains("tray");
            SwingUtilities.invokeAndWait(() -> {
                try {
                    settings();
                    if (checkTray) tray();
                    idle();
                } catch (Exception ex) { throw new RuntimeException(ex); }
                finally { DeskUI.frame.dispose(); }
            });
            System.out.println("PASS: login controls, layout, rollback, hidden start, foreground exceptions, idle memory, tray=" + checkTray);
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
