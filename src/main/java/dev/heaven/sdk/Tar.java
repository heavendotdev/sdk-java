package dev.heaven.sdk;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * The tar stream of a folder copy, in the form of the hvn CLI and the
 * sandbox: a PAX header with the exact name, time and size before each
 * USTAR header. Only files, folders and links are read. Whoever made a
 * stream, a header that no copy has is refused before it is acted on.
 */
final class Tar {
    static final int BLOCK = 512;
    /** The largest PAX header that a copy reads. */
    private static final int MAX_PAX = 1024 * 1024;

    private Tar() {}

    enum Kind { FILE, FOLDER, LINK }

    /**
     * One entry. {@code name} is relative to the copied folder, with slashes,
     * and the folder or file itself is {@code .}.
     */
    record Entry(String name, Kind kind, int mode, Instant mtime, long size, String target, boolean sparse) {
        Entry(String name, Kind kind, int mode, Instant mtime, long size, String target) {
            this(name, kind, mode, mtime, size, target, false);
        }
    }

    static long padded(long size) {
        return (size + BLOCK - 1) / BLOCK * BLOCK;
    }

    // ---- Writing

    /** The header of one entry. Its exact name, time and size go into a PAX record before it. */
    static byte[] header(Entry e) {
        char type = switch (e.kind()) {
            case FILE -> '0';
            case FOLDER -> '5';
            case LINK -> '2';
        };
        return header(e.name(), type, e.mode(), e.mtime(), e.size(), e.target());
    }

    /** A header of any type, as an honest or a hostile stream can have it. */
    static byte[] header(String name, char type, int mode, Instant mtime, long size, String target) {
        var records = new StringBuilder();
        record(records, "mtime", seconds(mtime));
        if (!plain(name)) record(records, "path", name);
        if (!plain(target)) record(records, "linkpath", target);
        if (size >= 1L << 33) record(records, "size", Long.toString(size));
        byte[] pax = records.toString().getBytes(StandardCharsets.UTF_8);
        long floor = Math.max(0, mtime.getEpochSecond());
        var out = new byte[(int) (2 * BLOCK + padded(pax.length))];
        System.arraycopy(block("PaxHeaders", 'x', mode, floor, pax.length, ""), 0, out, 0, BLOCK);
        System.arraycopy(pax, 0, out, BLOCK, pax.length);
        System.arraycopy(block(name, type, mode, floor, size, target), 0, out, (int) (BLOCK + padded(pax.length)), BLOCK);
        return out;
    }

    /** Seconds with six decimals, as the CLI and the sandbox keep them. */
    static String seconds(Instant t) {
        return BigDecimal.valueOf(t.getEpochSecond()).add(BigDecimal.valueOf(t.getNano() / 1000, 6)).toPlainString();
    }

    private static void record(StringBuilder records, String key, String value) {
        String rest = " " + key + "=" + value + "\n";
        int size = rest.getBytes(StandardCharsets.UTF_8).length;
        int total = size + Integer.toString(size).length();
        if (size + Integer.toString(total).length() != total) total = size + Integer.toString(total).length();
        records.append(total).append(rest);
    }

    private static boolean plain(String value) {
        return value.length() <= 100 && value.chars().allMatch(c -> c >= 0x20 && c <= 0x7e);
    }

    private static byte[] block(String name, char type, int mode, long mtime, long size, String target) {
        var b = new byte[BLOCK];
        if (plain(name)) put(b, 0, name);
        octal(b, 100, 8, mode);
        octal(b, 108, 8, 0);
        octal(b, 116, 8, 0);
        octal(b, 124, 12, size);
        octal(b, 136, 12, mtime);
        put(b, 148, "        ");
        b[156] = (byte) type;
        if (plain(target)) put(b, 157, target);
        put(b, 257, "ustar\u000000");
        long sum = 0;
        for (byte x : b) sum += x & 0xff;
        octal(b, 148, 7, sum);
        b[154] = 0;
        return b;
    }

    private static void put(byte[] b, int at, String value) {
        byte[] raw = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, b, at, raw.length);
    }

    /** The last {@code width - 1} octal digits of a number of at least 0, ending with NUL. */
    private static void octal(byte[] b, int at, int width, long value) {
        String digits = Long.toOctalString(Math.max(0, value));
        if (digits.length() < width - 1) digits = "0".repeat(width - 1 - digits.length()) + digits;
        put(b, at, digits.substring(digits.length() - (width - 1)));
    }

    /** Two blocks of zeros end a stream. */
    static void end(OutputStream out) throws IOException {
        out.write(new byte[2 * BLOCK]);
    }

    static void pad(OutputStream out, long size) throws IOException {
        out.write(new byte[(int) (padded(size) - size)]);
    }

    // ---- Reading

    /** The entries of a stream. Read the content of a file before the next entry, or it is skipped. */
    static final class Reader implements AutoCloseable {
        private final InputStream in;
        private long left;
        private long padding;
        private boolean ended;

        Reader(InputStream in) {
            this.in = in;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }

        /** The next entry, or null at the end of the stream. */
        Entry next() throws IOException {
            if (ended) return null;
            skip(left + padding);
            left = 0;
            padding = 0;
            Map<String, String> pax = Map.of();
            while (true) {
                byte[] b = exactly(BLOCK);
                if (allZero(b)) {
                    ended = true;
                    return null;
                }
                long sum = 0;
                for (int i = 0; i < BLOCK; i++) sum += i >= 148 && i < 156 ? 32 : b[i] & 0xff;
                if (sum != octal(b, 148, 8)) throw FolderCopy.refuse("The copy", "is damaged");
                char type = (char) (b[156] & 0xff);
                if (type == 'x') {
                    long size = octal(b, 124, 12);
                    if (size > MAX_PAX) throw FolderCopy.refuse("The copy", "is damaged");
                    byte[] raw = exactly((int) padded(size));
                    pax = records(raw, (int) size);
                    continue;
                }
                return entry(b, type, pax);
            }
        }

        private Entry entry(byte[] b, char type, Map<String, String> pax) throws IOException {
            String name = pax.get("path");
            if (name == null) {
                name = text(field(b, 0, 100));
                // A long name without a PAX record has its start in the USTAR prefix.
                byte[] prefix = field(b, 345, 155);
                if (prefix.length > 0 && "ustar".equals(new String(field(b, 257, 6), StandardCharsets.US_ASCII))) {
                    name = text(prefix) + "/" + name;
                }
            }
            boolean slash = name.length() > 1 && name.endsWith("/");
            if (slash) name = name.substring(0, name.length() - 1);
            Kind kind = switch (type) {
                case '0', '\0' -> Kind.FILE;
                case '5' -> Kind.FOLDER;
                case '2' -> Kind.LINK;
                default -> null;
            };
            if (kind == null || slash && kind != Kind.FOLDER) throw FolderCopy.refuse(name, FolderCopy.INVALID);
            long size = octal(b, 124, 12);
            if (pax.containsKey("size")) {
                try {
                    size = Long.parseLong(pax.get("size"));
                } catch (NumberFormatException e) {
                    throw FolderCopy.refuse(name, FolderCopy.INVALID);
                }
            }
            if (size < 0 || kind != Kind.FILE && size != 0) throw FolderCopy.refuse(name, FolderCopy.INVALID);
            Instant mtime;
            try {
                mtime = pax.containsKey("mtime") ? instant(pax.get("mtime")) : Instant.ofEpochSecond(octal(b, 136, 12));
            } catch (NumberFormatException | ArithmeticException | java.time.DateTimeException e) {
                throw FolderCopy.refuse(name, FolderCopy.INVALID);
            }
            String target = kind != Kind.LINK ? "" : pax.containsKey("linkpath") ? pax.get("linkpath") : text(field(b, 157, 100));
            boolean sparse = pax.keySet().stream().anyMatch(k -> k.startsWith("GNU.sparse."));
            left = size;
            padding = padded(size) - size;
            return new Entry(name, kind, (int) (octal(b, 100, 8) & 0777), mtime, size, target, sparse);
        }

        /** The content of the entry that {@link #next()} returned. */
        InputStream content() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] buf, int off, int len) throws IOException {
                    if (left == 0) return -1;
                    int n = in.read(buf, off, (int) Math.min(len, left));
                    if (n < 0) throw new EOFException("The stream ended in a file.");
                    left -= n;
                    return n;
                }
            };
        }

        private byte[] exactly(int size) throws IOException {
            byte[] b = in.readNBytes(size);
            if (b.length != size) throw new EOFException("The stream ended early.");
            return b;
        }

        private void skip(long size) throws IOException {
            while (size > 0) {
                long n = in.skip(size);
                if (n <= 0) {
                    if (in.read() < 0) throw new EOFException("The stream ended early.");
                    n = 1;
                }
                size -= n;
            }
        }
    }

    private static boolean allZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    /** The bytes of a field up to its first NUL. */
    private static byte[] field(byte[] b, int at, int size) {
        int end = at;
        while (end < at + size && b[end] != 0) end++;
        byte[] out = new byte[end - at];
        System.arraycopy(b, at, out, 0, out.length);
        return out;
    }

    private static long octal(byte[] b, int at, int size) {
        String digits = new String(field(b, at, size), StandardCharsets.US_ASCII).trim();
        if (digits.isEmpty()) return 0;
        if (!digits.matches("[0-7]{1,12}")) throw FolderCopy.refuse("The copy", "is damaged");
        return Long.parseLong(digits, 8);
    }

    /** UTF-8 text. A name in any other encoding leads nowhere. */
    private static String text(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw FolderCopy.refuse(new String(raw, StandardCharsets.UTF_8), FolderCopy.BAD_NAME);
        }
    }

    /** PAX records, each {@code LENGTH KEY=VALUE\n}. */
    private static Map<String, String> records(byte[] raw, int size) {
        Map<String, String> out = new HashMap<>();
        for (int at = 0; at < size; ) {
            int space = indexOf(raw, (byte) ' ', at, size);
            int length;
            try {
                length = space < 0 ? -1 : Integer.parseInt(new String(raw, at, space - at, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                length = -1;
            }
            int equals = space < 0 ? -1 : indexOf(raw, (byte) '=', space, size);
            if (equals < 0 || length <= equals - at || at + length > size || raw[at + length - 1] != '\n') {
                throw FolderCopy.refuse("The copy", "is damaged");
            }
            String key = new String(raw, space + 1, equals - space - 1, StandardCharsets.UTF_8);
            byte[] value = new byte[at + length - 1 - (equals + 1)];
            System.arraycopy(raw, equals + 1, value, 0, value.length);
            if (key.equals("path") || key.equals("linkpath")) out.put(key, text(value));
            else out.put(key, new String(value, StandardCharsets.UTF_8));
            at += length;
        }
        return out;
    }

    private static int indexOf(byte[] raw, byte b, int from, int to) {
        for (int i = from; i < to; i++) if (raw[i] == b) return i;
        return -1;
    }

    /** A time in seconds, to the nanosecond. */
    private static Instant instant(String text) {
        // A number such as 1e999999999 would take all the memory to round.
        if (!text.matches("-?[0-9]{1,19}(\\.[0-9]{1,30})?")) throw new NumberFormatException(text);
        BigDecimal seconds = new BigDecimal(text);
        BigDecimal floor = seconds.setScale(0, RoundingMode.FLOOR);
        long nanos = seconds.subtract(floor).movePointRight(9).setScale(0, RoundingMode.DOWN).longValueExact();
        return Instant.ofEpochSecond(floor.longValueExact(), nanos);
    }
}
