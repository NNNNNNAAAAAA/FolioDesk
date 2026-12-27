// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Explicit duplicate grouping of visible hits. Never changes the underlying results or files. */
final class SearchGroups {
    private static final long FILE_LIMIT = 64L << 20, TOTAL_LIMIT = 256L << 20;
    private static final long TIME = TimeUnit.SECONDS.toNanos(8);
    private final Map<DeskUI.Hit, List<DeskUI.Hit>> matches = new IdentityHashMap<>();
    private int groups, skipped;
    private boolean limited;

    private SearchGroups() {}

    private static final class Timeout extends RuntimeException {}

    static SearchGroups inspect(List<DeskUI.Hit> display, BooleanSupplier cancel) {
        SearchGroups result = new SearchGroups();
        long started = System.nanoTime();
        BooleanSupplier check = () -> {
            if (Thread.currentThread().isInterrupted() || cancel != null && cancel.getAsBoolean())
                throw new CancellationException();
            if (System.nanoTime() - started > TIME) throw new Timeout();
            return false;
        };
        Map<String, List<DeskUI.Hit>> digests = new LinkedHashMap<>();
        Map<Long, List<DeskUI.Hit>> sizes = new LinkedHashMap<>();
        IndexDuplicates reader = new IndexDuplicates(check);
        long remaining = TOTAL_LIMIT;
        byte[] buffer = new byte[65536];
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (DeskUI.Hit h : display) {
                check.getAsBoolean();
                File file = new File(h.path);
                try {
                    BasicFileAttributes a = IndexDuplicates.attributes(file);
                    if (a == null || a.size() == 0 || a.size() > FILE_LIMIT
                            || h.time > 0 && h.time != a.lastModifiedTime().toMillis()) {
                        result.skipped++;
                        continue;
                    }
                    sizes.computeIfAbsent(a.size(), k -> new ArrayList<>()).add(h);
                } catch (IOException | UnsupportedOperationException | SecurityException ex) { result.skipped++; }
            }
            for (Map.Entry<Long, List<DeskUI.Hit>> entry : sizes.entrySet()) {
                if (entry.getValue().size() < 2) continue;
                for (DeskUI.Hit h : entry.getValue()) {
                    check.getAsBoolean();
                    long length = entry.getKey();
                    if (length > remaining) {
                        result.limited = true;
                        result.skipped++;
                        continue;
                    }
                    remaining -= length;
                    try {
                        String key = reader.contentKey(new File(h.path), length, hash, buffer);
                        if (key == null) { result.skipped++; continue; }
                        digests.computeIfAbsent(key, k -> new ArrayList<>()).add(h);
                    } catch (IOException | UnsupportedOperationException | SecurityException ex) { result.skipped++; }
                }
            }
        } catch (Timeout ex) {
            result.limited = true;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前运行环境不支持文件校验。", ex);
        }
        // Only fold complete digest matches. Untested and unavailable files
        // stay visible. A new search or changed scope creates a new snapshot.
        for (List<DeskUI.Hit> group : digests.values()) {
            if (group.size() < 2) continue;
            List<DeskUI.Hit> frozen = Collections.unmodifiableList(group);
            for (DeskUI.Hit h : group) result.matches.put(h, frozen);
            result.groups++;
        }
        return result;
    }

    int groups() { return groups; }

    List<DeskUI.Hit> members(DeskUI.Hit h) {
        List<DeskUI.Hit> group = matches.get(h);
        return group == null ? Collections.singletonList(h) : group;
    }

    List<DeskUI.Hit> collapse(List<DeskUI.Hit> display) {
        List<DeskUI.Hit> visible = new ArrayList<>(display.size());
        Set<List<DeskUI.Hit>> shown = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DeskUI.Hit hit : display) {
            List<DeskUI.Hit> group = matches.get(hit);
            if (group == null || shown.add(group)) visible.add(hit);
        }
        return visible;
    }

    String note() {
        String summary = groups > 0 ? groups + " 组相同内容，折叠 " + (matches.size() - groups) + " 份副本"
            : limited || skipped != 0 ? "已核对的文件未发现相同内容" : "未发现相同内容";
        if (skipped > 0) summary += "，跳过 " + skipped + " 份";
        return limited ? summary + "。已达检查上限，未核验项保留显示" : summary;
    }
}
