package tvport;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** ZipFile does not expose Unix file types, so validate the central directory first. */
final class ZipMetadata {
    static final int MAX_ENTRIES = 50_000;

    static List<Integer> fileTypes(Path apk) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(apk.toFile(), "r")) {
            long length = file.length();
            int tailSize = (int) Math.min(length, 65_557);
            ByteBuffer tail = read(file, length - tailSize, tailSize);
            for (int i = tailSize - 22; i >= 0; i--) {
                if (tail.getInt(i) != 0x06054b50 || u16(tail, i + 20) != tailSize - i - 22) continue;
                if (u16(tail, i + 4) != 0 || u16(tail, i + 6) != 0) throw invalid();
                long count = u16(tail, i + 10);
                long size = u32(tail, i + 12);
                long offset = u32(tail, i + 16);
                long eocd = length - tailSize + i;
                if (u16(tail, i + 8) != count) throw invalid();
                if (count == 0xffff || size == 0xffffffffL || offset == 0xffffffffL) {
                    ByteBuffer locator = read(file, eocd - 20, 20);
                    if (locator.getInt(0) != 0x07064b50 || locator.getInt(4) != 0 || locator.getInt(16) != 1) throw invalid();
                    long zip64End = locator.getLong(8);
                    ByteBuffer end = read(file, zip64End, 56);
                    if (end.getInt(0) != 0x06064b50 || end.getLong(4) < 44 ||
                            end.getInt(16) != 0 || end.getInt(20) != 0 ||
                            end.getLong(24) != end.getLong(32)) throw invalid();
                    count = end.getLong(32);
                    size = end.getLong(40);
                    offset = end.getLong(48);
                    eocd = zip64End;
                }
                if (count < 0 || count > MAX_ENTRIES) throw new IOException("APK contains too many entries.");
                if (size < 0 || offset < 0 || offset > eocd || size != eocd - offset) throw invalid();
                long centralEnd = offset + size;
                List<Integer> types = new ArrayList<>((int) count);
                for (int entry = 0; entry < count; entry++) {
                    if (centralEnd - offset < 46) throw invalid();
                    ByteBuffer header = read(file, offset, 46);
                    if (header.getInt(0) != 0x02014b50 || u16(header, 34) != 0) throw invalid();
                    // The Unix type is stored in the upper 16 bits of external attributes.
                    types.add(u16(header, 40) & 0xf000);
                    offset += 46L + u16(header, 28) + u16(header, 30) + u16(header, 32);
                    if (offset > centralEnd) throw invalid();
                }
                if (offset != centralEnd) throw invalid();
                return types;
            }
            throw invalid();
        } catch (EOFException e) {
            throw invalid();
        }
    }

    private static ByteBuffer read(RandomAccessFile file, long offset, int length) throws IOException {
        if (offset < 0 || offset > file.length() || length > file.length() - offset) throw invalid();
        byte[] bytes = new byte[length];
        file.seek(offset);
        file.readFully(bytes);
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int u16(ByteBuffer bytes, int offset) {
        return Short.toUnsignedInt(bytes.getShort(offset));
    }

    private static long u32(ByteBuffer bytes, int offset) {
        return Integer.toUnsignedLong(bytes.getInt(offset));
    }

    private static IOException invalid() {
        return new IOException("APK is corrupt or uses an invalid archive format.");
    }
}
