// SPDX-License-Identifier: EPL-1.0

import java.awt.Frame;
import java.awt.event.*;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import javax.swing.Timer;

/** Release a heavy result window once per idle period. Never unload a live index. */
final class IdleMemory extends DeskUI {
    private static long since;
    private static boolean trimmed;
    private static String resume;
    private static int mode;

    static void start() {
        frame.addComponentListener(new ComponentAdapter() {
            @Override public void componentShown(ComponentEvent e) { restore(); }
            @Override public void componentHidden(ComponentEvent e) { checkIdle(System.nanoTime()); }
        });
        frame.addWindowStateListener(e -> {
            if ((e.getNewState() & Frame.ICONIFIED) == 0) restore();
            else checkIdle(System.nanoTime());
        });
        // A window created in the tray never receives componentHidden on its first start.
        checkIdle(System.nanoTime());
        new Timer(30000, e -> checkIdle(System.nanoTime())).start();
    }

    private static boolean hidden() {
        return !frame.isVisible() || (frame.getExtendedState() & Frame.ICONIFIED) != 0;
    }

    static void checkIdle(long now) {
        if (!cfg.trimIdle || !hidden() || busy || querying || DeskTabs.anyQuery() || settings || PreviewCenter.detached() || QuickSearch.visible()) {
            since = 0;
            return;
        }
        if (since == 0) since = now;
        if (trimmed || now - since < TimeUnit.MINUTES.toNanos(5)) return;
        trimmed = true;
        DeskTabs.trim();
        PreviewCenter.release();
        // A continuation holds the user's place. Don't drop it while they are away.
        long characters = 0;
        for (Hit hit : hits) if (hit.preview != null) characters += hit.preview.length();
        if (continuation == null && !last.isEmpty() && last.equals(input.getText().trim())
                && (hits.size() >= 250 || characters >= 250000)) {
            resume = last;
            mode = searchMode;
            ++view;
            ++request;
            DeskActions.reset();
            hits = new ArrayList<>();
            last = notice = "";
            showHits();
        }
        worker.execute(() -> {
            SearchCandidates.clear();
            Runtime rt = Runtime.getRuntime();
            if (rt.totalMemory() - rt.freeMemory() > 96 * MB) rt.gc();
        });
    }

    static void restore() {
        if (hidden()) return;
        since = 0;
        trimmed = false;
        String old = resume;
        resume = null;
        if (old == null && !busy && !settings && selected != null && !previewHidden)
            PreviewCenter.select(selected, keyword, displayedMode);
        if (old == null || busy || querying || settings || searchMode != mode || !last.isEmpty()
                || !old.equals(input.getText().trim())) return;
        restoring = true;
        try { submit(); } finally { restoring = false; }
    }
}
