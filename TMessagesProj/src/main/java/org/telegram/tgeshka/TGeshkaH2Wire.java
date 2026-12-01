/*
 * This file is part of TGeshka, an unofficial client based on Telegram for Android.
 * It is licensed under GNU GPL v. 2 or later.
 */

package org.telegram.tgeshka;

import java.io.ByteArrayOutputStream;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Wire format of the gateway's HTTP transport (protocol h2.1, docs/tg-protocol-h2.md of the gateway) and the parts of
 * the client state that need no network: frames of the down stream, assembly of the down stream by offset, data
 * in request headers, the queue of up pieces and the rule which down stream may ask for a reopen.
 * Plain Java without Android: Tools/tgeshka/h2 compiles it with javac and tests it on the JVM.
 */
public final class TGeshkaH2Wire {

    public static final String DOWN_PATH = "/v2/h/down";
    public static final String UP_PATH = "/v2/h/up";
    public static final String DATA_HEADER_PREFIX = "X-T-D";
    public static final String ACK_HEADER = "X-T-Ack";
    public static final String DUP_HEADER = "X-T-Dup";
    public static final String CLIENT_HEADER = "X-TGeshka-Client";

    /**
     * Data bytes in one request and characters in one data header, as the reference client sends them: 32 KiB
     * in headers of 16384 characters stay well under the 64 KB request header limit of the CDN.
     */
    public static final int CLIENT_DATA = 32 * 1024;
    public static final int HEADER_CHARS = 16384;
    public static final int MAX_DATA_HEADERS = 16;

    /** The obfuscated2 init that must start the up stream. */
    public static final int INIT_SIZE = 64;

    public static final int FRAME_HEADER_SIZE = 4;

    public static final int TYPE_HELLO = 1;
    public static final int TYPE_DATA = 2;
    public static final int TYPE_PING = 3;
    public static final int TYPE_PAD = 4;
    public static final int TYPE_ROTATE = 5;
    public static final int TYPE_BYE = 6;
    public static final int TYPE_END = 7;

    private static final char[] BASE64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    private TGeshkaH2Wire() {
    }

    /** base64url without padding (RFC 4648 section 5). */
    public static String base64url(byte[] data, int offset, int length) {
        StringBuilder out = new StringBuilder((length + 2) / 3 * 4);
        int end = offset + length;
        int i = offset;
        while (i + 3 <= end) {
            int v = (data[i] & 0xff) << 16 | (data[i + 1] & 0xff) << 8 | (data[i + 2] & 0xff);
            out.append(BASE64URL[v >>> 18]).append(BASE64URL[(v >>> 12) & 63]).append(BASE64URL[(v >>> 6) & 63]).append(BASE64URL[v & 63]);
            i += 3;
        }
        int rest = end - i;
        if (rest == 1) {
            int v = (data[i] & 0xff) << 16;
            out.append(BASE64URL[v >>> 18]).append(BASE64URL[(v >>> 12) & 63]);
        } else if (rest == 2) {
            int v = (data[i] & 0xff) << 16 | (data[i + 1] & 0xff) << 8;
            out.append(BASE64URL[v >>> 18]).append(BASE64URL[(v >>> 12) & 63]).append(BASE64URL[(v >>> 6) & 63]);
        }
        return out.toString();
    }

    /** X-T-D0, X-T-D1, ...: one base64url string cut into pieces of at most {@code chunk} characters. */
    public static List<String[]> dataHeaders(byte[] data, int chunk) {
        String encoded = base64url(data, 0, data.length);
        List<String[]> result = new ArrayList<>();
        int start = 0;
        while (start < encoded.length()) {
            int end = Math.min(start + chunk, encoded.length());
            result.add(new String[]{DATA_HEADER_PREFIX + result.size(), encoded.substring(start, end)});
            start = end;
        }
        return result;
    }

    public static List<String[]> dataHeaders(byte[] data) {
        return dataHeaders(data, HEADER_CHARS);
    }

    /** Next pause of a retry loop: 0.2 s, then doubled up to {@code cap}. */
    public static double nextDelay(double previous, double cap) {
        return Math.min(Math.max(previous * 2.0, 0.2), cap);
    }

    // MARK: HELLO and the JSON of error answers

    public static final class Hello {
        public int version;
        public String sid;
        public long off;
        public int window;
        public int ping;
        public int rotate;
        public int maxAge;
        public int idle;

        public static Hello parse(byte[] payload) {
            Map<String, Object> fields = Json.parseObject(new String(payload, StandardCharsets.UTF_8));
            if (fields == null) {
                return null;
            }
            Object sid = fields.get("sid");
            if (!(sid instanceof String) || ((String) sid).isEmpty()) {
                return null;
            }
            Hello hello = new Hello();
            hello.version = (int) Json.number(fields, "v");
            hello.sid = (String) sid;
            hello.off = Json.number(fields, "off");
            hello.window = (int) Json.number(fields, "win");
            hello.ping = (int) Json.number(fields, "ping");
            hello.rotate = (int) Json.number(fields, "rotate");
            hello.maxAge = (int) Json.number(fields, "max");
            hello.idle = (int) Json.number(fields, "idle");
            return hello;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Hello)) {
                return false;
            }
            Hello h = (Hello) o;
            return version == h.version && sid.equals(h.sid) && off == h.off && window == h.window && ping == h.ping
                    && rotate == h.rotate && maxAge == h.maxAge && idle == h.idle;
        }

        @Override
        public int hashCode() {
            return sid.hashCode() ^ (int) off;
        }

        @Override
        public String toString() {
            return "Hello(sid=" + sid + ", off=" + off + ", win=" + window + ", ping=" + ping + ", rotate=" + rotate + ")";
        }
    }

    /** A flat JSON object (HELLO, error answers): strings, numbers, booleans; nested values are skipped. */
    public static final class Json {

        private final String text;
        private int pos;

        private Json(String text) {
            this.text = text;
        }

        public static long number(Map<String, Object> fields, String name) {
            Object value = fields.get(name);
            return value instanceof Long ? (Long) value : 0;
        }

        /** The fields of a JSON object, null when the text is not one. */
        public static Map<String, Object> parseObject(String text) {
            try {
                Json json = new Json(text);
                json.skipSpace();
                Object value = json.value(true);
                json.skipSpace();
                if (!(value instanceof Map) || json.pos != text.length()) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) value;
                return map;
            } catch (RuntimeException e) {
                return null;
            }
        }

        private void skipSpace() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
                pos++;
            }
        }

        private char peek() {
            if (pos >= text.length()) {
                throw new IllegalArgumentException("end");
            }
            return text.charAt(pos);
        }

        private void expect(char c) {
            if (peek() != c) {
                throw new IllegalArgumentException("expected " + c);
            }
            pos++;
        }

        private Object value(boolean top) {
            skipSpace();
            char c = peek();
            if (c == '{') {
                pos++;
                Map<String, Object> map = top ? new HashMap<>() : null;
                skipSpace();
                if (peek() == '}') {
                    pos++;
                    return map != null ? map : Boolean.TRUE;
                }
                while (true) {
                    skipSpace();
                    String key = string();
                    skipSpace();
                    expect(':');
                    Object item = value(false);
                    if (map != null) {
                        map.put(key, item);
                    }
                    skipSpace();
                    if (peek() == ',') {
                        pos++;
                        continue;
                    }
                    expect('}');
                    return map != null ? map : Boolean.TRUE;
                }
            } else if (c == '[') {
                pos++;
                skipSpace();
                if (peek() == ']') {
                    pos++;
                    return Boolean.TRUE;
                }
                while (true) {
                    value(false);
                    skipSpace();
                    if (peek() == ',') {
                        pos++;
                        continue;
                    }
                    expect(']');
                    return Boolean.TRUE;
                }
            } else if (c == '"') {
                return string();
            } else if (text.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            } else if (text.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            } else if (text.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            int start = pos;
            while (pos < text.length() && "+-0123456789.eE".indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            String number = text.substring(start, pos);
            if (number.isEmpty()) {
                throw new IllegalArgumentException("bad value");
            }
            try {
                return Long.parseLong(number);
            } catch (NumberFormatException e) {
                return (long) Double.parseDouble(number);
            }
        }

        private String string() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = peek();
                pos++;
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char e = peek();
                pos++;
                switch (e) {
                    case 'n':
                        out.append('\n');
                        break;
                    case 't':
                        out.append('\t');
                        break;
                    case 'r':
                        out.append('\r');
                        break;
                    case 'b':
                        out.append('\b');
                        break;
                    case 'f':
                        out.append('\f');
                        break;
                    case 'u':
                        out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        pos += 4;
                        break;
                    default:
                        out.append(e);
                        break;
                }
            }
        }
    }

    // MARK: Frames

    public static final class Frame {
        public final int type;
        public Hello hello;
        public long offset;
        public byte[] bytes;
        public long serverMs;
        public String reason;
        public int code;

        Frame(int type) {
            this.type = type;
        }

        @Override
        public String toString() {
            switch (type) {
                case TYPE_HELLO:
                    return String.valueOf(hello);
                case TYPE_DATA:
                    return "DATA(" + offset + ", " + bytes.length + ")";
                case TYPE_PING:
                    return "PING(" + serverMs + ")";
                case TYPE_PAD:
                    return "PAD";
                case TYPE_ROTATE:
                    return "ROTATE";
                case TYPE_BYE:
                    return "BYE(" + reason + ")";
                case TYPE_END:
                    return "END(" + code + ", " + reason + ")";
                default:
                    return "UNKNOWN(" + type + ")";
            }
        }
    }

    /**
     * Cuts the body of a down stream into frames: type (1 byte), payload length (3 bytes, big endian), payload.
     * A frame that is not complete yet stays in the buffer.
     */
    public static final class FrameParser {
        private byte[] buffer = new byte[16 * 1024];
        private int start;
        private int end;

        public int bufferedBytes() {
            return end - start;
        }

        public void append(byte[] data, int offset, int length) {
            if (length <= 0) {
                return;
            }
            if (start == end) {
                start = 0;
                end = 0;
            }
            if (end + length > buffer.length) {
                int used = end - start;
                if (used + length <= buffer.length && start > 0) {
                    System.arraycopy(buffer, start, buffer, 0, used);
                } else {
                    byte[] grown = new byte[Math.max(buffer.length * 2, used + length)];
                    System.arraycopy(buffer, start, grown, 0, used);
                    buffer = grown;
                }
                start = 0;
                end = used;
            }
            System.arraycopy(data, offset, buffer, end, length);
            end += length;
        }

        /** The next complete frame, null when more bytes are needed. */
        public Frame next() throws ProtocolException {
            int available = end - start;
            if (available < FRAME_HEADER_SIZE) {
                return null;
            }
            int type = buffer[start] & 0xff;
            int length = (buffer[start + 1] & 0xff) << 16 | (buffer[start + 2] & 0xff) << 8 | (buffer[start + 3] & 0xff);
            if (available - FRAME_HEADER_SIZE < length) {
                return null;
            }
            byte[] payload = new byte[length];
            System.arraycopy(buffer, start + FRAME_HEADER_SIZE, payload, 0, length);
            start += FRAME_HEADER_SIZE + length;
            return decode(type, payload);
        }

        public static Frame decode(int type, byte[] payload) throws ProtocolException {
            Frame frame = new Frame(type);
            switch (type) {
                case TYPE_HELLO:
                    frame.hello = Hello.parse(payload);
                    if (frame.hello == null) {
                        throw new ProtocolException("bad HELLO");
                    }
                    break;
                case TYPE_DATA:
                    if (payload.length < 8) {
                        throw new ProtocolException("short DATA");
                    }
                    frame.offset = bigEndian(payload, 8);
                    frame.bytes = new byte[payload.length - 8];
                    System.arraycopy(payload, 8, frame.bytes, 0, frame.bytes.length);
                    break;
                case TYPE_PING:
                    frame.serverMs = payload.length >= 8 ? bigEndian(payload, 8) : 0;
                    break;
                case TYPE_BYE:
                    frame.reason = new String(payload, StandardCharsets.UTF_8);
                    break;
                case TYPE_END:
                    if (payload.length >= 2) {
                        frame.code = (int) bigEndian(payload, 2);
                        frame.reason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                    } else {
                        frame.reason = "";
                    }
                    break;
                default:
                    break;
            }
            return frame;
        }

        private static long bigEndian(byte[] bytes, int count) {
            long value = 0;
            for (int i = 0; i < count; i++) {
                value = value << 8 | (bytes[i] & 0xff);
            }
            return value;
        }
    }

    // MARK: Client state

    /**
     * The down stream as MTProto sees it: bytes in order from offset 0. Two streams of a session may overlap
     * during a rotation, so repeated bytes are dropped by offset.
     */
    public static final class Receiver {
        public static final byte[] DUPLICATE = new byte[0];
        public static final byte[] GAP = new byte[0];

        /** Down bytes already handed to MTProto: the {@code off} of a resume and the value of X-T-Ack. */
        private long received;

        public long received() {
            return received;
        }

        /** The new bytes of a DATA frame, {@link #DUPLICATE} or {@link #GAP}. */
        public byte[] accept(long offset, byte[] bytes) {
            if (offset > received) {
                return GAP;
            }
            long end = offset + bytes.length;
            if (end <= received) {
                return DUPLICATE;
            }
            int skip = (int) (received - offset);
            byte[] fresh = new byte[bytes.length - skip];
            System.arraycopy(bytes, skip, fresh, 0, fresh.length);
            received = end;
            return fresh;
        }
    }

    /**
     * Acknowledgements of the down stream: X-T-Ack in every up, and an ack without data when win/4 bytes are not
     * acknowledged or every 5 seconds while something is.
     */
    public static final class Acks {
        private long acked;
        public boolean inFlight;

        public long acked() {
            return acked;
        }

        public void confirmed(long value) {
            acked = Math.max(acked, value);
        }

        public boolean isDue(long received, int window) {
            return !inFlight && received - acked >= Math.max(window / 4, 1);
        }

        public boolean isIdleDue(long received) {
            return !inFlight && received > acked;
        }
    }

    /**
     * Bytes waiting to go up and the pieces in flight. A piece gets the next number {@code n} when it is sent and
     * keeps it (and its bytes) for every repeat; writes that come while the window is full are joined into one
     * piece.
     */
    public static final class UpQueue {
        public static final class Piece {
            public final long seq;
            public final byte[] data;

            Piece(long seq, byte[] data) {
                this.seq = seq;
                this.data = data;
            }
        }

        public final int maxInFlight;
        public final int pieceSize;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private byte[] pendingBytes = new byte[0];
        private int pendingStart;
        private long nextSeq;
        private final Map<Long, byte[]> inFlight = new HashMap<>();

        public UpQueue(int maxInFlight, int pieceSize) {
            this.maxInFlight = Math.max(1, maxInFlight);
            this.pieceSize = Math.max(1, pieceSize);
        }

        public UpQueue(int maxInFlight) {
            this(maxInFlight, CLIENT_DATA);
        }

        public int pendingCount() {
            return pendingBytes.length - pendingStart + pending.size();
        }

        public int inFlightCount() {
            return inFlight.size();
        }

        public boolean isEmpty() {
            return pendingCount() == 0 && inFlight.isEmpty();
        }

        public void enqueue(byte[] data) {
            if (data == null || data.length == 0) {
                return;
            }
            pending.write(data, 0, data.length);
        }

        /** The next piece to send, if the window has room. */
        public Piece take() {
            if (inFlight.size() >= maxInFlight || pendingCount() == 0) {
                return null;
            }
            if (pendingStart == pendingBytes.length) {
                pendingBytes = pending.toByteArray();
                pendingStart = 0;
                pending.reset();
            } else if (pending.size() > 0 && pendingBytes.length - pendingStart < pieceSize) {
                byte[] joined = new byte[pendingBytes.length - pendingStart + pending.size()];
                System.arraycopy(pendingBytes, pendingStart, joined, 0, pendingBytes.length - pendingStart);
                byte[] tail = pending.toByteArray();
                System.arraycopy(tail, 0, joined, pendingBytes.length - pendingStart, tail.length);
                pendingBytes = joined;
                pendingStart = 0;
                pending.reset();
            }
            int count = Math.min(pieceSize, pendingBytes.length - pendingStart);
            byte[] piece = new byte[count];
            System.arraycopy(pendingBytes, pendingStart, piece, 0, count);
            pendingStart += count;
            long seq = nextSeq++;
            inFlight.put(seq, piece);
            return new Piece(seq, piece);
        }

        public void accepted(long seq) {
            inFlight.remove(seq);
        }
    }

    /**
     * Which down stream is current and whether a new one is being opened. While a new stream is being opened (the
     * request is in flight or waits for a retry), BYE, a break and ROTATE of the old stream start nothing: through
     * the CDN {@code BYE replaced} of the old stream comes before HELLO of the new one, and a reopen on it would
     * replace the stream that has just been opened, and so on in a circle. After HELLO the new stream is current
     * and requests of older streams are ignored.
     */
    public static final class DownState {
        public static final int NONE = 0;

        private int current = NONE;
        private int attempt = NONE;
        private boolean reopening;
        private int lastId;

        public int current() {
            return current;
        }

        public boolean reopening() {
            return reopening;
        }

        /** Starts an open request; {@link #NONE} when one is already in flight. */
        public int beginAttempt() {
            if (attempt != NONE) {
                return NONE;
            }
            lastId++;
            attempt = lastId;
            reopening = true;
            return lastId;
        }

        /** HELLO of a stream: it becomes current if it is the one being opened. */
        public boolean helloReceived(int id) {
            if (attempt != id) {
                return false;
            }
            attempt = NONE;
            reopening = false;
            current = id;
            return true;
        }

        /** The open request failed: the reopen goes on with a retry, older streams still may not start another. */
        public void attemptFailed(int id) {
            if (attempt == id) {
                attempt = NONE;
            }
        }

        /** Whether a stream may ask for a new down stream (ROTATE, BYE, a break, the rotation timer). */
        public boolean mayReopen(int id) {
            return !reopening && current == id;
        }
    }
}
