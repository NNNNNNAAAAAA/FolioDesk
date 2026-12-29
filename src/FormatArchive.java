// SPDX-License-Identifier: EPL-1.0
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/**
 * RAR4, RAR5 and 7z use only the Windows system libarchive, in FormatBinary's
 * disposable worker. No archive or member path is ever passed to native code.
 * The only input API we bind opens memory. No filters, passphrases, external
 * commands, filesystem extraction, archive recursion or volume callbacks.
 */
final class FormatArchive {
    private static final int RAR4 = 4, RAR5 = 5, SEVEN = 7;

    private static int format(String type, byte[] input) throws IOException {
        if (input.length < 16 || input.length > FormatDocuments.MAX_SOURCE) throw FormatDocuments.bad();
        ByteBuffer b = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN);
        if ("7z".equals(type) && input.length >= 32 && b.getInt(0) == 0xafbc7a37 && b.getShort(4) == 0x1c27) {
            long offset = b.getLong(12), size = b.getLong(20);
            if (offset >= 0 && offset <= input.length - 32 && size > 0 && input.length - 32 - offset == size)
                return SEVEN;
        }
        if ("rar".equals(type) && b.getInt(0) == 0x21726152 && b.getShort(4) == 0x071a) {
            // Reject split volumes and encrypted headers before a decoder runs.
            if (input[6] == 0 && input[9] == 0x73 && (b.getShort(10) & 0x0181) == 0) return RAR4;
            if (input[6] == 1 && input[7] == 0) {
                b.position(12);
                variable(b); // first block header length
                if (variable(b) != 1) throw FormatDocuments.bad();
                int flags = variable(b);
                if ((flags & 1) != 0) variable(b);
                if ((flags & ~1) == 0 && (variable(b) & 3) == 0) return RAR5;
            }
        }
        throw FormatDocuments.bad();
    }

    private static int variable(ByteBuffer input) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 28 && input.hasRemaining(); shift += 7) {
            int b = input.get() & 255;
            value |= (b & 127) << shift;
            if (b < 128) return value;
        }
        throw FormatDocuments.bad();
    }

    static void read(String type, byte[] input, FormatBinary worker, FormatDocuments budget,
                     FormatDocuments.Entry consumer) throws IOException {
        format(type, input);
        Map<String, byte[]> files = worker.request(type, input, budget::check, in -> receive(in, input.length));
        if (files == null) throw FormatDocuments.bad();
        // Drain and validate the entire response first. A document such as a
        // PDF may then safely use the same worker for its own text extraction.
        for (byte[] bytes : files.values()) budget.reserveMember(bytes.length);
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            budget.check();
            if (file.getValue().length != 0) consumer.read(file.getKey(), file.getValue());
        }
    }

    private static int expansionLimit(int sourceLength) {
        return (int)Math.min(FormatDocuments.MAX_EXPANDED, 65536L + sourceLength * 200L);
    }

    private static String unique(String raw, Set<String> seen) throws IOException {
        String path = FormatDocuments.safePath(raw);
        String key = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        if (!seen.add(key.toLowerCase(Locale.ROOT))) throw FormatDocuments.bad();
        return path;
    }

    // Positive record lengths are biased by one so empty files and directories
    // count against both budgets. Zero commits the reply, -1 rejects it all.
    private static Map<String, byte[]> receive(DataInputStream in, int sourceLength) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        int left = expansionLimit(sourceLength);
        for (;;) {
            int status = in.readInt();
            if (status == -1) return null;
            if (status == 0) return files;
            if (status < 1 || status > FormatDocuments.MAX_MEMBER + 1 || status - 1 > left
                    || files.size() >= FormatDocuments.MAX_ENTRIES) throw new FormatDocuments.Limit();
            String path = unique(in.readUTF(), seen);
            byte[] data = new byte[status - 1];
            in.readFully(data);
            left -= data.length;
            files.put(path, data);
        }
    }

    // All JNA initialization stays below this boundary, in the child JVM.
    public interface Kernel extends StdCallLibrary {
        int GetSystemDirectoryW(char[] name, int length);
        Pointer CreateJobObjectW(Pointer attributes, Pointer name);
        int SetInformationJobObject(Pointer job, int infoClass, Pointer info, int bytes);
        Pointer GetCurrentProcess();
        int AssignProcessToJobObject(Pointer job, Pointer process);
        int CloseHandle(Pointer handle);
    }

    public interface Archive extends Library {
        Pointer archive_read_new();
        int archive_read_support_format_7zip(Pointer archive);
        int archive_read_support_format_rar(Pointer archive);
        int archive_read_support_format_rar5(Pointer archive);
        int archive_read_open_memory(Pointer archive, Pointer data, long size);
        int archive_read_next_header(Pointer archive, PointerByReference entry);
        int archive_entry_is_encrypted(Pointer entry);
        int archive_entry_filetype(Pointer entry);
        Pointer archive_entry_hardlink_w(Pointer entry);
        Pointer archive_entry_symlink_w(Pointer entry);
        Pointer archive_entry_pathname_w(Pointer entry);
        int archive_entry_size_is_set(Pointer entry);
        long archive_entry_size(Pointer entry);
        long archive_read_data(Pointer archive, byte[] data, long size);
        int archive_read_has_encrypted_entries(Pointer archive);
        int archive_read_free(Pointer archive);
    }

    private static final class SystemReader {
        static final Archive API = open();
        static final Memory SOURCE = new Memory(FormatDocuments.MAX_SOURCE);

        private static Archive open() {
            if (File.separatorChar != '\\' || Native.POINTER_SIZE != 8) throw new IllegalStateException();
            Kernel kernel = (Kernel)Native.loadLibrary("kernel32", Kernel.class);
            char[] name = new char[32768];
            int length = kernel.GetSystemDirectoryW(name, name.length);
            if (length <= 0 || length >= name.length) throw new IllegalStateException();
            Path dll = Paths.get(new String(name, 0, length), "archiveint.dll");
            if (!dll.isAbsolute() || !Files.isRegularFile(dll, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalStateException();

            // Xmx alone cannot limit native dictionaries. Use the x64 layout
            // of JOBOBJECT_EXTENDED_LIMIT_INFORMATION. Only the child joins.
            Pointer job = kernel.CreateJobObjectW(null, null);
            if (job == null) throw new IllegalStateException();
            try {
                Memory limits = new Memory(144);
                limits.clear();
                limits.setInt(16, 0x108); // process memory and active process count
                limits.setInt(40, 1);     // no helper processes inside this job
                limits.setLong(112, 256L << 20);
                if (kernel.SetInformationJobObject(job, 9, limits, 144) == 0 ||
                        kernel.AssignProcessToJobObject(job, kernel.GetCurrentProcess()) == 0)
                    throw new IllegalStateException();
            } finally {
                kernel.CloseHandle(job); // The child remains assigned until it exits.
            }
            return (Archive)Native.loadLibrary(dll.toString(), Archive.class);
        }
    }

    private static void require(int status) throws IOException {
        if (status != 0) throw FormatDocuments.bad();
    }

    /** Called only by FormatBinary.main. The caller sends -1 on any failure. */
    static void send(String type, byte[] input, DataOutputStream out) throws IOException {
        int kind = format(type, input);
        Archive api = SystemReader.API;
        Pointer reader = api.archive_read_new();
        if (reader == null) throw FormatDocuments.bad();
        try {
            if (kind == SEVEN) require(api.archive_read_support_format_7zip(reader));
            else if (kind == RAR5) require(api.archive_read_support_format_rar5(reader));
            else require(api.archive_read_support_format_rar(reader));
            SystemReader.SOURCE.write(0, input, 0, input.length);
            require(api.archive_read_open_memory(reader, SystemReader.SOURCE, input.length));
            Set<String> seen = new HashSet<>();
            int left = expansionLimit(input.length);
            PointerByReference next = new PointerByReference();
            byte[] block = new byte[32768];
            for (;;) {
                int status = api.archive_read_next_header(reader, next);
                if (status == 1) break; // ARCHIVE_EOF
                require(status);
                Pointer entry = next.getValue();
                if (entry == null || seen.size() >= FormatDocuments.MAX_ENTRIES
                        || api.archive_entry_is_encrypted(entry) != 0
                        || api.archive_entry_hardlink_w(entry) != null || api.archive_entry_symlink_w(entry) != null
                        || api.archive_entry_size_is_set(entry) == 0) throw FormatDocuments.bad();
                int mode = api.archive_entry_filetype(entry);
                long size = api.archive_entry_size(entry);
                if (size < 0 || size > FormatDocuments.MAX_MEMBER || size > left) throw new FormatDocuments.Limit();
                if (mode != 0100000 && !(mode == 0040000 && size == 0)) throw FormatDocuments.bad();
                Pointer path = api.archive_entry_pathname_w(entry);
                if (path == null) throw FormatDocuments.bad();
                String name = unique(path.getString(0, true), seen);
                if (mode == 0100000 && name.endsWith("/")) throw FormatDocuments.bad();
                left -= (int)size;
                byte[] bytes = new byte[(int)size];
                int offset = 0;
                for (;;) {
                    long count = api.archive_read_data(reader, block, block.length);
                    if (count == 0) break;
                    if (count < 0 || count > block.length || count > size - offset) throw FormatDocuments.bad();
                    System.arraycopy(block, 0, bytes, offset, (int)count);
                    offset += (int)count;
                }
                if (offset != size) throw FormatDocuments.bad();
                out.writeInt(bytes.length + 1);
                out.writeUTF(name);
                out.write(bytes);
            }
            require(api.archive_read_has_encrypted_entries(reader));
        } finally {
            try { require(api.archive_read_free(reader)); }
            finally { SystemReader.SOURCE.setMemory(0, input.length, (byte)0); }
        }
        out.writeInt(0);
    }
}
