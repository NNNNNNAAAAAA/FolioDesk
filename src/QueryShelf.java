// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Per-profile query lists. No paths, results or document text. Only the worker accesses files. */
final class QueryShelf {
    static final int RECENT = 30, SAVED = 50;
    private static final int FORMAT = 0x46445131;

    static final class Entry {
        final String text;
        final int mode;

        Entry(String text, int mode) {
            if (mode < 0 || mode >= DeskUI.MODES.length || text.trim().isEmpty() || text.length() > 1024
                    || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0 || text.indexOf('\0') >= 0)
                throw new IllegalArgumentException("请输入有效的单行搜索词。");
            this.text = text;
            this.mode = mode;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Entry)) return false;
            Entry e = (Entry)other;
            return text.equals(e.text) && mode == e.mode;
        }
        @Override public int hashCode() { return Objects.hash(text, mode); }
        @Override public String toString() { return DeskUI.MODES[mode] + "    " + text; }
    }

    private final Path file;
    private final boolean pinned;

    QueryShelf(boolean saved) {
        this.pinned = saved;
        this.file = DeskStart.home.toPath().resolve(saved ? "saved-queries.dat" : "recent-queries.dat");
    }

    private boolean exists() throws IOException {
        try {
            BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink())
                throw new IOException("查询列表路径异常，未改动文件。");
            return true;
        } catch (NoSuchFileException e) { return false; }
    }

    List<Entry> read() throws IOException {
        List<Entry> entries = new ArrayList<>();
        if (!exists()) return entries;
        if (Files.size(file) > 196608) throw new IOException("查询列表过大，已停止加载。");
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
            if (in.readInt() != FORMAT) throw new IOException("查询列表版本不匹配。");
            int count = in.readUnsignedByte();
            if (count > (pinned ? SAVED : RECENT)) throw new IOException("查询列表条数异常。");
            for (int i = 0; i < count; i++) entries.add(new Entry(in.readUTF(), in.readUnsignedByte()));
            if (in.read() != -1) throw new IOException("查询列表内容异常。");
        } catch (IllegalArgumentException | EOFException e) {
            throw new IOException("查询列表不完整，已保留原文件。", e);
        }
        return entries;
    }

    void put(Entry entry) throws IOException {
        List<Entry> entries = read();
        if (!entries.isEmpty() && entries.get(0).equals(entry)) return;
        entries.remove(entry);
        if (pinned && entries.size() >= SAVED)
            throw new IOException("最多收藏 " + SAVED + " 项，请先移除一项。");
        entries.add(0, entry);
        if (!pinned && entries.size() > RECENT) entries.remove(RECENT);
        write(entries);
    }

    void remove(Entry entry) throws IOException {
        List<Entry> entries = read();
        if (entries.remove(entry)) write(entries);
    }

    void clear() throws IOException {
        if (exists()) Files.deleteIfExists(file);
    }

    private void write(List<Entry> entries) throws IOException {
        if (entries.isEmpty()) { clear(); return; }
        Path tmp = Files.createTempFile(file.getParent(), "query-", ".part");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(FORMAT);
                out.writeByte(entries.size());
                for (Entry entry : entries) {
                    out.writeUTF(entry.text);
                    out.writeByte(entry.mode);
                }
            }
            exists();
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
