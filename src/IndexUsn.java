// SPDX-License-Identifier: EPL-1.0

import com.sun.jna.*;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.nio.*;
import java.nio.file.*;

/**
 * Windows 10+ fixed NTFS drives. Only directory/file handles, never a raw
 * volume, elevation, creation or modification of a journal. Only the two
 * read-only FSCTLs below are used. No journal filename is ever decoded.
 */
final class IndexUsn implements IndexJournal.Reader {
    private static final int QUERY = 0x900f4, READ_UNPRIVILEGED = 0x903ab;
    private static final int DIRECTORY = 0x10, REPARSE = 0x400, OFFLINE = 0x1000;
    private static final int PAGE = 65536, MAX_PAGES = 128;

    interface Kernel extends StdCallLibrary {
        int GetDriveTypeW(WString root);
        Pointer CreateFileW(WString name, int access, int share, Pointer security,
                            int creation, int flags, Pointer template);
        boolean CloseHandle(Pointer handle);
        boolean GetFileInformationByHandle(Pointer handle, Pointer info);
        boolean DeviceIoControl(Pointer handle, int code, Pointer in, int bytesIn, Pointer out,
                                int bytesOut, IntByReference returned, Pointer overlapped);
    }

    private final Kernel api = (Kernel)Native.loadLibrary("kernel32", Kernel.class);
    private final Memory info = new Memory(52); // BY_HANDLE_FILE_INFORMATION
    private final IntByReference length = new IntByReference();

    private Pointer open(Path path, int access) throws IOException {
        // FILE_SHARE_READ|WRITE|DELETE, OPEN_EXISTING, OPEN_REPARSE_POINT|BACKUP_SEMANTICS
        Pointer handle = api.CreateFileW(new WString(path.toString()), access, 7, null, 3, 0x02200000, null);
        if (handle == null || Pointer.nativeValue(handle) == -1L ||
                (Native.POINTER_SIZE == 4 && Pointer.nativeValue(handle) == 0xffffffffL))
            throw new IOException("目录句柄不可用");
        return handle;
    }

    private int serial(Pointer handle, boolean directory) throws IOException {
        if (!api.GetFileInformationByHandle(handle, info)) throw new IOException("无法核对 NTFS 标识");
        int attr = info.getInt(0);
        if ((attr & (REPARSE | OFFLINE)) != 0 || ((attr & DIRECTORY) != 0) != directory ||
                (!directory && info.getInt(40) != 1))
            throw new IOException("链接或离线文件需核对目录");
        return info.getInt(28);
    }

    @Override public long identity(Path path, int volume, boolean directory) throws IOException {
        Pointer handle = open(path, 0x80); // FILE_READ_ATTRIBUTES
        try {
            if (serial(handle, directory) != volume) throw new IOException("卷序列号已变化");
            long id = ((long)info.getInt(44) << 32) | (info.getInt(48) & 0xffffffffL);
            if (id == 0) throw new IOException("文件标识不可用");
            return id;
        } finally { api.CloseHandle(handle); }
    }

    @Override public IndexJournal.Window query(Path drive) throws IOException {
        if (!drive.equals(drive.getRoot()) || api.GetDriveTypeW(new WString(drive.toString())) != 3 ||
                !"NTFS".equalsIgnoreCase(Files.getFileStore(drive).type()))
            throw new IOException("需要本机 NTFS 卷");
        Pointer handle = open(drive, 0x20); // FILE_TRAVERSE on the root directory
        try {
            Memory out = new Memory(80);
            if (!api.DeviceIoControl(handle, QUERY, null, 0, out, 80, length, null) || length.getValue() < 56)
                throw new IOException("无法读取 USN 日志");
            return new IndexJournal.Window(serial(handle, true), out.getLong(0),
                Math.max(out.getLong(8), out.getLong(24)), out.getLong(16));
        } finally { api.CloseHandle(handle); }
    }

    @Override public void read(Path drive, long start, IndexJournal.Window window,
                               IndexJournal.Changes changes) throws IOException {
        if (start == window.until) return;
        Memory in = new Memory(48), out = new Memory(PAGE);
        in.clear();
        in.setInt(8, -1); // All reasons. No blocking or wait-for-close.
        in.setLong(32, window.journal);
        in.setShort(40, (short)2);
        in.setShort(42, (short)2);
        Pointer handle = open(drive, 0x20);
        try {
            if (serial(handle, true) != window.volume) throw new IOException("卷已变更");
            for (int i = 0; start < window.until; i++) {
                DeskLibrary.check();
                if (i >= MAX_PAGES) throw new IOException("变更日志过长");
                in.setLong(0, start);
                if (!api.DeviceIoControl(handle, READ_UNPRIVILEGED, in, 48, out, PAGE, length, null))
                    throw new IOException("无法以普通用户身份读取 USN");
                int n = length.getValue();
                if (n < 8 || n > PAGE) throw malformed();
                IndexThrottle.read(n);
                start = page(out.getByteBuffer(0, n), start, window.until, changes);
            }
        } finally {
            out.clear();
            api.CloseHandle(handle);
        }
    }

    private static IOException malformed() { return new IOException("USN 记录不完整或版本不受支持"); }

    /** Parse only V2 fixed fields. In particular do not resolve unknown file IDs to paths. */
    static long page(ByteBuffer data, long from, long until, IndexJournal.Changes changes) throws IOException {
        data.order(ByteOrder.LITTLE_ENDIAN);
        int size = data.limit();
        if (size < 8 || size > PAGE || from < 0 || from >= until) throw malformed();
        long next = data.getLong(0), last = from - 1;
        if (next <= from) throw malformed();
        for (int at = 8; at < size;) {
            if (size - at < 60) throw malformed();
            int len = data.getInt(at);
            if (len < 60 || len > size - at || (len & 7) != 0 || data.getShort(at + 4) != 2)
                throw malformed();
            long usn = data.getLong(at + 24);
            if (usn <= last || usn >= next) throw malformed();
            if (usn < until)
                changes.accept(data.getLong(at + 8), data.getLong(at + 16), data.getInt(at + 40), data.getInt(at + 52));
            last = usn;
            at += len;
        }
        return next;
    }
}
