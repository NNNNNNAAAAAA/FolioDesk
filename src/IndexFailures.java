// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Read the active document trees on the index worker. A retry is tied to the
 * selected failed document, never to an arbitrary path passed by the UI.
 */
final class IndexFailures extends DeskLibrary {
    static final int LIMIT = 500;

    static final class Entry {
        final File file;
        final String reason;
        private final File root;
        private final Object owner, document;

        private Entry(File file, String reason, File root, Object owner, Object document) {
            this.file = file;
            this.reason = reason;
            this.root = root;
            this.owner = owner;
            this.document = document;
        }
    }

    private static String explain(Object error) {
        try {
            String type = ((Enum<?>)call(error, "getErrorType")).name();
            switch (type) {
            case "IO_EXCEPTION": return "读取失败，请检查路径、文件占用和访问权限";
            case "ENCODING": return "无法识别文本编码";
            case "OUT_OF_MEMORY": return "解析时可用内存不足";
            case "STACK_OVERFLOW": return "文档结构过深";
            case "ARCHIVE_ENCRYPTED": case "ARCHIVE_ENTRY_ENCRYPTED": return "加密压缩文件";
            case "ARCHIVE_UNPACK_DISKSPACE": return "展开文件时磁盘空间不足";
            case "ARCHIVE": case "ARCHIVE_ENTRY": case "NOT_AN_ARCHIVE": return "压缩内容无法读取";
            case "ATTACHMENT": return "附件内容解析失败";
            case "PARSING":
                Throwable cause = (Throwable)call(error, "getThrowable");
                for (int i = 0; cause != null && i < 8; i++, cause = cause.getCause()) {
                    String name = cause.getClass().getSimpleName().toLowerCase(Locale.ROOT);
                    if (name.contains("password") || name.contains("encrypt")) return "文档受密码保护";
                    if (name.contains("accessdenied")) return "没有权限读取文档";
                }
                return "正文解析失败，请检查格式、文档完整性或密码保护";
            default: break;
            }
        } catch (Exception ignored) { /* Do not show raw exception text or personal metadata. */ }
        return "文件解析异常，可单独重试";
    }

    static List<Entry> read(BooleanSupplier cancel) throws Exception {
        List<Entry> rows = new ArrayList<>();
        java.lang.reflect.Method hasErrors = cls(M + "TreeNode").getMethod("hasErrors");
        java.lang.reflect.Method uid = cls(M + "Document").getMethod("getUniqueId");
        int warnings = 0;
        for (Map.Entry<File, Object> root : active.entrySet()) {
            if (!cfg.dirs.contains(root.getKey())) continue;
            for (Object doc : (List<?>)call(call(root.getValue(), "getRootFolder"), "getDocumentsDeep")) {
                if (Thread.currentThread().isInterrupted() || (cancel != null && cancel.getAsBoolean()))
                    throw new CancellationException();
                if (!(Boolean)hasErrors.invoke(doc)) continue;
                String name = String.valueOf(uid.invoke(doc));
                if (!name.startsWith("file://")) continue;
                File file = new File(name.substring(7).replace('/', File.separatorChar));
                if (!valid(file.getPath()) || !file.toPath().startsWith(root.getKey().toPath())) continue;
                warnings++;
                if (rows.size() >= LIMIT) continue;
                List<?> errors = (List<?>)call(doc, "getErrors");
                if (!errors.isEmpty())
                    rows.add(new Entry(file, explain(errors.get(0)), root.getKey(), root.getValue(), doc));
            }
        }
        indexWarnings = warnings;
        rows.sort(Comparator.comparing(e -> e.file));
        return rows;
    }

    static boolean retry(Entry selected) throws Exception {
        check();
        if (selected == null || active.get(selected.root) != selected.owner ||
                !cfg.dirs.contains(selected.root) || !(Boolean)call(selected.document, "hasErrors"))
            throw new IOException("所选记录已变化，请刷新失败清单。");
        if (!canRead(selected.file) || selected.file.length() > 32L * MB)
            throw new IOException("重试限可直接读取的 32 MiB 以内文件，请检查文件或手动更新索引。");
        IndexDelta one = new IndexDelta(Collections.singleton(selected.file));
        one.requiredFailure = selected.document;
        int previous = indexWarnings;
        try {
            retrySelected(one);
        } finally {
            indexWarnings = appliedDelta == one ? Math.max(0, previous - 1) : previous;
        }
        return appliedDelta == one && one.indexed.contains(selected.file);
    }
}
