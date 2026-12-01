/*
 * This file is part of TGeshka, an unofficial client based on Telegram for Android.
 * It is licensed under GNU GPL v. 2 or later.
 *
 * Unit test of the HTTP transport (TGeshkaH2Wire.java, TGeshkaH2Session.java): frames, assembly by offset, data
 * in headers, the up queue, and whole sessions against a simulated gateway in virtual time - rotations with BYE
 * before HELLO (the CDN ordering), a down request that reaches the gateway after later ups (ack overtakes the
 * reopen), broken and silent down streams, lost and refused ups, END, refusals. Plain JVM, no Android:
 *   W=TMessagesProj/src/main/java/org/telegram/tgeshka
 *   javac -encoding UTF-8 -d out $W/TGeshkaH2Wire.java $W/TGeshkaH2Session.java Tools/tgeshka/h2/TGeshkaH2Test.java
 *   java -cp out TGeshkaH2Test
 */

import org.telegram.tgeshka.TGeshkaH2Session;
import org.telegram.tgeshka.TGeshkaH2Wire;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class TGeshkaH2Test {

    // MARK: Helpers

    static int passed;
    static int failed;
    static String section = "";

    static void check(boolean condition, String message) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL [" + section + "]: " + message);
        }
    }

    static final class SplitMix64 {
        private long state;

        SplitMix64(long seed) {
            state = seed;
        }

        long next() {
            state += 0x9E3779B97F4A7C15L;
            long z = state;
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }

        int nextInt(int bound) {
            return (int) Long.remainderUnsigned(next(), bound);
        }
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    static byte[] frameBytes(int type, byte[] payload) {
        int n = payload.length;
        return concat(new byte[]{(byte) type, (byte) (n >> 16), (byte) (n >> 8), (byte) n}, payload);
    }

    static byte[] bigEndian64(long value) {
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) (value >>> (56 - 8 * i));
        }
        return out;
    }

    static byte[] dataFrame(long offset, byte[] bytes) {
        return frameBytes(2, concat(bigEndian64(offset), bytes));
    }

    static byte[] helloFrame(String sid, long off, int window, int ping, int rotate, int maxAge, int idle) {
        String json = "{\"v\":1,\"sid\":\"" + sid + "\",\"off\":" + off + ",\"win\":" + window + ",\"ping\":" + ping
                + ",\"rotate\":" + rotate + ",\"max\":" + maxAge + ",\"idle\":" + idle + "}";
        return frameBytes(1, json.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] endFrame(int code, String reason) {
        return frameBytes(7, concat(new byte[]{(byte) (code >> 8), (byte) code}, reason.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] dataFromHeaders(List<String[]> headers) {
        StringBuilder joined = new StringBuilder();
        int index = 0;
        String value;
        while ((value = header(headers, "X-T-D" + index)) != null) {
            joined.append(value);
            index++;
        }
        if (index == 0) {
            return new byte[0];
        }
        try {
            return Base64.getUrlDecoder().decode(joined.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String header(List<String[]> headers, String name) {
        for (String[] item : headers) {
            if (item[0].equalsIgnoreCase(name)) {
                return item[1];
            }
        }
        return null;
    }

    static String query(TGeshkaH2Session.Request request, String name) {
        return request.queryValue(name);
    }

    // MARK: Virtual clock

    static final class VirtualClock implements TGeshkaH2Session.Scheduler {
        static final class Item implements TGeshkaH2Session.Cancellable {
            final double time;
            final long order;
            Runnable block;

            Item(double time, long order, Runnable block) {
                this.time = time;
                this.order = order;
                this.block = block;
            }

            @Override
            public void cancel() {
                block = null;
            }
        }

        double now = 1000.0;
        private final List<Item> items = new ArrayList<>();
        private long order;

        @Override
        public double now() {
            return now;
        }

        @Override
        public TGeshkaH2Session.Cancellable schedule(double delay, Runnable block) {
            order++;
            Item item = new Item(now + Math.max(0.0, delay), order, block);
            items.add(item);
            return item;
        }

        void runUntil(double end) {
            while (true) {
                items.removeIf(item -> item.block == null);
                Item best = null;
                for (Item item : items) {
                    if (best == null || item.time < best.time || (item.time == best.time && item.order < best.order)) {
                        best = item;
                    }
                }
                if (best == null || best.time > end) {
                    break;
                }
                items.remove(best);
                now = Math.max(now, best.time);
                Runnable block = best.block;
                best.block = null;
                if (block != null) {
                    block.run();
                }
            }
            now = Math.max(now, end);
        }

        void advance(double seconds) {
            runUntil(now + seconds);
        }
    }

    // MARK: Simulated gateway

    static final class Options {
        double latency = 0.05;
        /** Through the CDN the BYE of the replaced stream comes before HELLO of the new one. */
        boolean byeBeforeHello = true;
        double helloDelay = 0.4;
        double upFailRate = 0.0;
        double upLostRate = 0.0;
        List<Integer> openRefusals = new ArrayList<>();
        int resumeStatus = 0;
        boolean silentOpen = false;
        /** A down request reaches the gateway this much later than it was made; ups made after it can come first. */
        double downDelay = 0.0;
        int rotate = 210;
        int maxAge = 285;
        int ping = 20;
        int window = 1 << 20;
        int idle = 45;
    }

    static final class ServerStream {
        final int id;
        final TGeshkaH2Session.DownSink sink;
        boolean cancelled;
        boolean serverDone;
        boolean silent;
        boolean helloSent;
        long pos;
        double lastDelivery;

        ServerStream(int id, TGeshkaH2Session.DownSink sink, double started) {
            this.id = id;
            this.sink = sink;
            this.lastDelivery = started;
        }
    }

    static final class FakeGateway implements TGeshkaH2Session.Http {
        final VirtualClock clock;
        Options options;
        final SplitMix64 rng;

        String sid;
        boolean sessionClosed;
        final ByteArrayOutputStream sentStream = new ByteArrayOutputStream();
        byte[] sentCache = new byte[0];
        long expected;
        final Map<Long, byte[]> held = new HashMap<>();
        long acked;
        ServerStream current;

        int downRequests;
        int resumeRequests;
        int upRequests;
        int ackOnly;
        int duplicates;
        int fins;
        int upsInFlight;
        int maxUpsInFlight;
        int resets;
        boolean invalidated;
        int maxPiece;
        int maxHeaderChars;
        int maxDataHeaders;
        int openDataBytes;
        final Set<String> rSeen = new HashSet<>();
        final List<String> problems = new ArrayList<>();

        FakeGateway(VirtualClock clock, Options options, long seed) {
            this.clock = clock;
            this.options = options;
            this.rng = new SplitMix64(seed);
        }

        int sentCount() {
            return sentStream.size();
        }

        byte[] sent() {
            if (sentCache.length != sentStream.size()) {
                sentCache = sentStream.toByteArray();
            }
            return sentCache;
        }

        private double random() {
            return rng.nextInt(1_000_000) / 1_000_000.0;
        }

        private void checkCommon(TGeshkaH2Session.Request request) {
            String r = request.queryValue("r");
            if (r == null) {
                problems.add("request without r");
                return;
            }
            if (!rSeen.add(r)) {
                problems.add("r=" + r + " repeated");
            }
            if (!"Bearer tc_test_token_0123456789".equals(header(request.headers, "Authorization"))) {
                problems.add("no Authorization");
            }
            if (!"android/0.1.7".equals(header(request.headers, "X-TGeshka-Client"))) {
                problems.add("no X-TGeshka-Client");
            }
            if (header(request.headers, "Range") != null) {
                problems.add("Range sent");
            }
            int count = 0;
            for (String[] item : request.headers) {
                if (item[0].startsWith("X-T-D")) {
                    count++;
                    maxHeaderChars = Math.max(maxHeaderChars, item[1].length());
                    if (item[1].isEmpty() || item[1].contains("=") || item[1].contains("+") || item[1].contains("/")) {
                        problems.add("bad data header");
                    }
                }
            }
            maxDataHeaders = Math.max(maxDataHeaders, count);
        }

        /** Delivery to a stream keeps the order of its events. */
        private void deliver(ServerStream stream, byte[] bytes, double delay) {
            int offset = 0;
            while (offset < bytes.length) {
                int size = Math.min(bytes.length - offset, 1 + rng.nextInt(3000));
                byte[] chunk = Arrays.copyOfRange(bytes, offset, offset + size);
                offset += size;
                double time = Math.max(clock.now + delay, stream.lastDelivery);
                stream.lastDelivery = time;
                clock.schedule(time - clock.now, () -> {
                    if (!stream.cancelled) {
                        stream.sink.downData(stream.id, 200, chunk);
                    }
                });
            }
        }

        private void deliver(ServerStream stream, byte[] bytes) {
            deliver(stream, bytes, options.latency);
        }

        private void endStream(ServerStream stream, String error, double delay) {
            stream.serverDone = true;
            if (current == stream) {
                current = null;
            }
            double time = Math.max(clock.now + delay, stream.lastDelivery);
            stream.lastDelivery = time;
            clock.schedule(time - clock.now, () -> {
                if (!stream.cancelled) {
                    stream.sink.downEnded(stream.id, 200, error);
                }
            });
        }

        private void refuse(ServerStream stream, int status, String error, int code) {
            stream.serverDone = true;
            String body = code != 0 ? "{\"error\":\"" + error + "\",\"code\":" + code + "}" : "{\"error\":\"" + error + "\"}";
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            stream.lastDelivery = clock.now + options.latency;
            clock.schedule(options.latency, () -> {
                if (stream.cancelled) {
                    return;
                }
                stream.sink.downData(stream.id, status, data);
                if (!stream.cancelled) {
                    stream.sink.downEnded(stream.id, status, null);
                }
            });
        }

        private void pump(ServerStream stream) {
            if (stream == null || stream != current || !stream.helloSent || stream.serverDone || stream.cancelled || stream.silent) {
                return;
            }
            boolean wrote = false;
            byte[] all = sent();
            while (stream.pos < all.length) {
                int start = (int) stream.pos;
                int end = Math.min(all.length, start + 16384);
                deliver(stream, dataFrame(stream.pos, Arrays.copyOfRange(all, start, end)));
                stream.pos = end;
                wrote = true;
            }
            if (wrote) {
                deliver(stream, frameBytes(4, new byte[44]));
            }
        }

        private void schedulePing(ServerStream stream) {
            clock.schedule(options.ping, () -> {
                if (stream.cancelled || stream.serverDone) {
                    return;
                }
                if (!stream.silent) {
                    deliver(stream, frameBytes(3, bigEndian64((long) (clock.now * 1000.0))));
                }
                schedulePing(stream);
            });
        }

        private void startTimers(ServerStream stream) {
            schedulePing(stream);
            clock.schedule(options.rotate, () -> {
                if (stream.cancelled || stream.serverDone || stream.silent) {
                    return;
                }
                deliver(stream, frameBytes(5, new byte[0]));
            });
            clock.schedule(options.maxAge, () -> {
                if (stream.cancelled || stream.serverDone) {
                    return;
                }
                deliver(stream, frameBytes(6, "max age".getBytes(StandardCharsets.UTF_8)));
                endStream(stream, null, options.latency);
            });
        }

        private void appendUpstream(byte[] bytes, boolean skippingInit) {
            byte[] echo = skippingInit ? Arrays.copyOfRange(bytes, 64, bytes.length) : bytes;
            if (echo.length > 0) {
                sentStream.write(echo, 0, echo.length);
                pump(current);
            }
        }

        @Override
        public TGeshkaH2Session.Cancellable openDown(TGeshkaH2Session.Request request, int id, TGeshkaH2Session.DownSink sink) {
            downRequests++;
            checkCommon(request);
            ServerStream stream = new ServerStream(id, sink, clock.now);
            if (options.downDelay > 0.0) {
                clock.schedule(options.downDelay, () -> serveDown(request, stream));
            } else {
                serveDown(request, stream);
            }
            return () -> stream.cancelled = true;
        }

        private void serveDown(TGeshkaH2Session.Request request, ServerStream stream) {
            String s = request.queryValue("s");
            if (s != null) {
                resumeRequests++;
                if (options.resumeStatus != 0) {
                    refuse(stream, options.resumeStatus, "no session", 0);
                    return;
                }
                String offText = request.queryValue("off");
                if (!s.equals(sid) || sessionClosed || offText == null) {
                    refuse(stream, 410, "no session", 0);
                    return;
                }
                long off = Long.parseLong(offText);
                if (off > sentCount() || off < acked) {
                    problems.add("bad offset " + off + " (sent " + sentCount() + ", acked " + acked + ")");
                    refuse(stream, 409, "bad offset", 0);
                    return;
                }
                acked = Math.max(acked, off);
                ServerStream old = current;
                current = stream;
                stream.pos = off;
                byte[] hello = helloFrame(s, off, options.window, options.ping, options.rotate, options.maxAge, options.idle);
                if (old != null && !old.serverDone) {
                    if (options.byeBeforeHello) {
                        deliver(old, frameBytes(6, "replaced".getBytes(StandardCharsets.UTF_8)), options.latency);
                        endStream(old, null, options.latency);
                        deliver(stream, hello, options.helloDelay);
                    } else {
                        deliver(stream, hello, options.latency);
                        deliver(old, frameBytes(6, "replaced".getBytes(StandardCharsets.UTF_8)), options.helloDelay);
                        endStream(old, null, options.helloDelay);
                    }
                } else {
                    deliver(stream, hello, options.latency);
                }
                stream.helloSent = true;
                pump(stream);
                startTimers(stream);
                return;
            }
            if (!options.openRefusals.isEmpty()) {
                int status = options.openRefusals.remove(0);
                refuse(stream, status, status == 503 ? "busy" : "not found", status == 503 ? 1013 : 0);
                return;
            }
            if (options.silentOpen) {
                return;
            }
            byte[] data = dataFromHeaders(request.headers);
            if (data == null || data.length < 64) {
                problems.add("open without 64 bytes");
                refuse(stream, 400, "bad request", 0);
                return;
            }
            if (sid != null) {
                problems.add("second session opened");
            }
            openDataBytes = data.length;
            sid = "sid" + rng.nextInt(1_000_000);
            current = stream;
            deliver(stream, helloFrame(sid, 0, options.window, options.ping, options.rotate, options.maxAge, options.idle));
            stream.helloSent = true;
            appendUpstream(data, true);
            startTimers(stream);
        }

        @Override
        public void sendUp(TGeshkaH2Session.Request request, TGeshkaH2Session.UpCallback callback) {
            upRequests++;
            checkCommon(request);
            upsInFlight++;
            maxUpsInFlight = Math.max(maxUpsInFlight, upsInFlight);
            double roll = random();
            clock.schedule(options.latency, () -> {
                upsInFlight--;
                if ("1".equals(request.queryValue("fin"))) {
                    fins++;
                    sessionClosed = true;
                    callback.done(new TGeshkaH2Session.Response(204, false, null), null);
                    return;
                }
                if (roll < options.upFailRate) {
                    callback.done(new TGeshkaH2Session.Response(503, false, "{\"error\":\"busy\"}".getBytes(StandardCharsets.UTF_8)), null);
                    return;
                }
                if (!request.queryValue("s").equals(sid) || sessionClosed) {
                    callback.done(new TGeshkaH2Session.Response(410, false, "{\"error\":\"no session\"}".getBytes(StandardCharsets.UTF_8)), null);
                    return;
                }
                String ackText = header(request.headers, "X-T-Ack");
                if (ackText != null) {
                    long ack = Long.parseLong(ackText);
                    if (ack > sentCount()) {
                        problems.add("ack beyond sent");
                    }
                    acked = Math.max(acked, ack);
                }
                boolean duplicate = false;
                String nText = request.queryValue("n");
                if (nText != null) {
                    long n = Long.parseLong(nText);
                    byte[] data = dataFromHeaders(request.headers);
                    if (data == null || data.length == 0) {
                        problems.add("up without data");
                        callback.done(new TGeshkaH2Session.Response(400, false, null), null);
                        return;
                    }
                    maxPiece = Math.max(maxPiece, data.length);
                    if (n < expected || held.containsKey(n)) {
                        duplicate = true;
                        duplicates++;
                    } else if (n == expected) {
                        appendUpstream(data, false);
                        expected++;
                        byte[] next;
                        while ((next = held.remove(expected)) != null) {
                            appendUpstream(next, false);
                            expected++;
                        }
                    } else {
                        held.put(n, data);
                    }
                } else {
                    ackOnly++;
                }
                if (roll < options.upFailRate + options.upLostRate) {
                    // Taken, but the answer is lost on the way: the client sees a timeout.
                    clock.schedule(1.0, () -> callback.done(null, "timed out"));
                    return;
                }
                callback.done(new TGeshkaH2Session.Response(204, duplicate, null), null);
            });
        }

        @Override
        public void resetUp() {
            resets++;
        }

        @Override
        public void invalidate() {
            invalidated = true;
        }

        /** Breaks the current stream in the middle of a frame. */
        void breakCurrent() {
            ServerStream stream = current;
            if (stream == null) {
                return;
            }
            byte[] partial = frameBytes(3, bigEndian64(1));
            deliver(stream, Arrays.copyOf(partial, 5));
            endStream(stream, "connection lost", options.latency);
        }

        /** The current stream stops sending anything but stays open. */
        void silenceCurrent() {
            if (current != null) {
                current.silent = true;
            }
        }

        void endSession(int code, String reason) {
            ServerStream stream = current;
            if (stream == null) {
                return;
            }
            deliver(stream, endFrame(code, reason));
            endStream(stream, null, options.latency);
            sessionClosed = true;
        }
    }

    // MARK: Client harness

    interface Configure {
        void apply(TGeshkaH2Session.Config config);
    }

    static final class Harness {
        final VirtualClock clock = new VirtualClock();
        final FakeGateway server;
        final TGeshkaH2Session session;
        final SplitMix64 rng;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        TGeshkaH2Session.Failure failure;
        Double openSeconds;

        Harness(Options options, long seed, Configure configure) {
            server = new FakeGateway(clock, options, seed);
            rng = new SplitMix64(seed + 77);
            TGeshkaH2Session.Config config = new TGeshkaH2Session.Config("tc_test_token_0123456789", "android/0.1.7", "149.154.167.51:443");
            if (configure != null) {
                configure.apply(config);
            }
            session = new TGeshkaH2Session(config, server, clock);
            session.listener = new TGeshkaH2Session.Listener() {
                @Override
                public void onOpen(double seconds) {
                    openSeconds = seconds;
                }

                @Override
                public void onData(byte[] data) {
                    received.write(data, 0, data.length);
                }

                @Override
                public void onFailure(TGeshkaH2Session.Failure value) {
                    failure = value;
                }

                @Override
                public void onLog(String text) {
                }
            };
        }

        Harness(long seed) {
            this(new Options(), seed, null);
        }

        Harness(Options options, long seed) {
            this(options, seed, null);
        }

        byte[] randomBytes(int count) {
            byte[] out = new byte[count];
            for (int i = 0; i < count; i++) {
                out[i] = (byte) rng.next();
            }
            return out;
        }

        /** The 64-byte init and a first packet, as tgnet writes them. */
        void start(int firstPacket) {
            byte[] init = randomBytes(64);
            byte[] packet = randomBytes(firstPacket);
            written.write(packet, 0, packet.length);
            session.write(concat(init, packet));
        }

        void start() {
            start(40);
        }

        void write(int count) {
            byte[] bytes = randomBytes(count);
            written.write(bytes, 0, bytes.length);
            session.write(bytes);
        }

        /** Writes a random piece every {@code every} seconds for {@code duration} seconds. */
        void traffic(double duration, double every, int maxSize) {
            double end = clock.now + duration;
            while (clock.now < end && failure == null) {
                write(1 + rng.nextInt(maxSize));
                clock.advance(every);
            }
        }

        boolean echoMatches() {
            return Arrays.equals(received.toByteArray(), written.toByteArray());
        }

        String echo() {
            return "wrote " + written.size() + ", got " + received.size();
        }
    }

    // MARK: Tests

    static void testParser() throws Exception {
        section = "parser";
        byte[] stream = concat(
                helloFrame("abc", 5, 1024, 20, 210, 285, 45),
                dataFrame(5, new byte[]{1, 2, 3}),
                frameBytes(3, bigEndian64(123456)),
                frameBytes(4, new byte[44]),
                frameBytes(9, new byte[]{7, 7}),
                frameBytes(5, new byte[0]),
                frameBytes(6, "replaced".getBytes(StandardCharsets.UTF_8)),
                endFrame(4401, "revoked"));
        String expected = "[Hello(sid=abc, off=5, win=1024, ping=20, rotate=210), DATA(5, 3), PING(123456), PAD, UNKNOWN(9), ROTATE, BYE(replaced), END(4401, revoked)]";
        for (int split : new int[]{1, 2, 3, 7, 1000}) {
            TGeshkaH2Wire.FrameParser parser = new TGeshkaH2Wire.FrameParser();
            List<TGeshkaH2Wire.Frame> frames = new ArrayList<>();
            int offset = 0;
            boolean threw = false;
            while (offset < stream.length) {
                int end = Math.min(stream.length, offset + split);
                parser.append(stream, offset, end - offset);
                offset = end;
                try {
                    TGeshkaH2Wire.Frame frame;
                    while ((frame = parser.next()) != null) {
                        frames.add(frame);
                    }
                } catch (Exception e) {
                    threw = true;
                }
            }
            check(!threw && frames.toString().equals(expected), "split " + split + ": " + frames);
            check(parser.bufferedBytes() == 0, "split " + split + ": " + parser.bufferedBytes() + " bytes left");
            check(frames.size() > 1 && Arrays.equals(frames.get(1).bytes, new byte[]{1, 2, 3}), "DATA bytes");
        }
        check(threws(frameBytes(2, new byte[]{0, 0, 0})), "short DATA must throw");
        check(threws(frameBytes(1, "{\"v\":1}".getBytes(StandardCharsets.UTF_8))), "HELLO without sid must throw");
        TGeshkaH2Wire.FrameParser partial = new TGeshkaH2Wire.FrameParser();
        byte[] frame = dataFrame(0, new byte[]{1, 2, 3, 4});
        partial.append(frame, 0, 10);
        check(partial.next() == null, "a partial frame waits for more bytes");
        TGeshkaH2Wire.Hello hello = TGeshkaH2Wire.Hello.parse("{\"v\":1,\"sid\":\"q8\",\"off\":7,\"x\":[1,{\"a\":\"}\"}],\"win\":64,\"ping\":20,\"rotate\":210,\"max\":285,\"idle\":45}".getBytes(StandardCharsets.UTF_8));
        check(hello != null && hello.off == 7 && hello.window == 64 && "q8".equals(hello.sid), "HELLO with unknown nested fields: " + hello);
    }

    static boolean threws(byte[] bytes) {
        TGeshkaH2Wire.FrameParser parser = new TGeshkaH2Wire.FrameParser();
        parser.append(bytes, 0, bytes.length);
        try {
            parser.next();
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    static void testReceiver() {
        section = "receiver";
        TGeshkaH2Wire.Receiver receiver = new TGeshkaH2Wire.Receiver();
        check(Arrays.equals(receiver.accept(0, new byte[]{1, 2, 3, 4}), new byte[]{1, 2, 3, 4}), "first bytes");
        check(Arrays.equals(receiver.accept(2, new byte[]{3, 4, 5, 6}), new byte[]{5, 6}), "overlap gives the new tail");
        check(receiver.accept(0, new byte[]{1, 2, 3}) == TGeshkaH2Wire.Receiver.DUPLICATE, "repeat is dropped");
        check(receiver.accept(6, new byte[0]) == TGeshkaH2Wire.Receiver.DUPLICATE, "empty DATA at the end");
        check(receiver.accept(9, new byte[]{9}) == TGeshkaH2Wire.Receiver.GAP, "gap");
        check(receiver.received() == 6, "received " + receiver.received());
    }

    static void testDataHeaders() {
        section = "data headers";
        byte[] small = new byte[70];
        for (int i = 0; i < small.length; i++) {
            small[i] = (byte) i;
        }
        List<String[]> headers = TGeshkaH2Wire.dataHeaders(small);
        check(headers.size() == 1 && headers.get(0)[0].equals("X-T-D0") && headers.get(0)[1].length() == 94, "70 bytes -> one header of 94 characters");
        SplitMix64 rng = new SplitMix64(5);
        byte[] big = new byte[32768];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) rng.next();
        }
        List<String[]> pieces = TGeshkaH2Wire.dataHeaders(big);
        List<Integer> sizes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        boolean alphabet = true;
        for (String[] piece : pieces) {
            sizes.add(piece[1].length());
            names.add(piece[0]);
            alphabet &= !piece[1].contains("=") && !piece[1].contains("+") && !piece[1].contains("/");
        }
        check(sizes.equals(Arrays.asList(16384, 16384, 10923)), "32 KiB -> " + sizes);
        check(names.equals(Arrays.asList("X-T-D0", "X-T-D1", "X-T-D2")), "names " + names);
        check(alphabet, "base64url alphabet without padding");
        check(Arrays.equals(dataFromHeaders(pieces), big), "round trip");
        for (int n : new int[]{1, 2, 3, 64, 65, 100}) {
            byte[] data = new byte[n];
            for (int i = 0; i < n; i++) {
                data[i] = (byte) (i * 37);
            }
            check(Arrays.equals(dataFromHeaders(TGeshkaH2Wire.dataHeaders(data)), data), "round trip " + n);
            check(TGeshkaH2Wire.base64url(data, 0, n).equals(Base64.getUrlEncoder().withoutPadding().encodeToString(data)), "same as java.util.Base64, " + n);
        }
        check(TGeshkaH2Wire.dataHeaders(new byte[0]).isEmpty(), "no data, no headers");
        check(TGeshkaH2Wire.nextDelay(0.0, 5.0) == 0.2 && TGeshkaH2Wire.nextDelay(3.2, 5.0) == 5.0, "backoff");
    }

    static void testUpQueue() {
        section = "up queue";
        TGeshkaH2Wire.UpQueue queue = new TGeshkaH2Wire.UpQueue(4);
        queue.enqueue(new byte[100_000]);
        List<Integer> sizes = new ArrayList<>();
        TGeshkaH2Wire.UpQueue.Piece piece;
        while ((piece = queue.take()) != null) {
            sizes.add(piece.data.length);
            check(piece.seq == sizes.size() - 1, "seq " + piece.seq);
        }
        check(sizes.equals(Arrays.asList(32768, 32768, 32768, 1696)), "pieces " + sizes);
        check(queue.take() == null, "nothing more");
        for (int i = 0; i < 10; i++) {
            queue.enqueue(new byte[10]);
        }
        check(queue.take() == null, "window of 4 is full");
        queue.accepted(1);
        TGeshkaH2Wire.UpQueue.Piece joined = queue.take();
        check(joined != null && joined.data.length == 100 && joined.seq == 4, "small writes join into one piece");
        check(queue.inFlightCount() == 4, "in flight " + queue.inFlightCount());
        queue.accepted(0);
        queue.accepted(2);
        queue.accepted(3);
        queue.accepted(4);
        check(queue.isEmpty(), "empty after all accepted");
        // A remainder of an earlier write is joined with the writes that came later.
        queue.enqueue(new byte[40000]);
        TGeshkaH2Wire.UpQueue.Piece a = queue.take();
        queue.enqueue(new byte[30000]);
        TGeshkaH2Wire.UpQueue.Piece b = queue.take();
        TGeshkaH2Wire.UpQueue.Piece c = queue.take();
        check(a.data.length == 32768 && b.data.length == 32768 && c.data.length == 70000 - 65536 && queue.take() == null, "remainder joined: " + b.data.length + ", " + c.data.length);
    }

    static void testDownState() {
        section = "down state";
        TGeshkaH2Wire.DownState state = new TGeshkaH2Wire.DownState();
        int first = state.beginAttempt();
        check(first != TGeshkaH2Wire.DownState.NONE, "first attempt");
        check(state.beginAttempt() == TGeshkaH2Wire.DownState.NONE, "one attempt at a time");
        check(state.helloReceived(first), "first HELLO");
        check(state.mayReopen(first), "current may reopen");
        // Rotation: the new stream is being opened, BYE "replaced" of the old one comes first (CDN).
        int second = state.beginAttempt();
        check(!state.mayReopen(first), "BYE of the old stream while the new one opens is ignored");
        check(state.helloReceived(second), "HELLO of the new stream");
        check(!state.mayReopen(first), "the old stream may not reopen after HELLO of the new one");
        check(state.mayReopen(second), "the new stream is current");
        // A failed attempt keeps the reopen going: the old stream still may not start another.
        int third = state.beginAttempt();
        state.attemptFailed(third);
        check(!state.mayReopen(second), "retry pending: no reopen from the old stream");
        check(state.beginAttempt() != TGeshkaH2Wire.DownState.NONE, "retry may start");
    }

    static String counters(TGeshkaH2Session.Counters c) {
        return "rotations " + c.rotations + ", resumes " + c.resumes + ", opens " + c.opens + ", ups " + c.ups + ", acks " + c.acks
                + ", ignored reopens " + c.ignoredReopens + ", bytes up " + c.bytesUp + ", down " + c.bytesDown;
    }

    static void testRotationsThroughCdn() {
        section = "rotations, BYE before HELLO";
        Harness h = new Harness(11);
        h.start();
        h.clock.advance(1.0);
        check(h.openSeconds != null, "opened");
        h.traffic(30.0 * 60.0, 0.7, 3000);
        h.clock.advance(5.0);
        TGeshkaH2Session.Counters c = h.session.counters;
        check(h.failure == null, "failure " + h.failure);
        check(h.echoMatches(), "echo: " + h.echo());
        check(c.rotations >= 8 && c.rotations <= 9, "rotations " + c.rotations);
        check(c.resumes == 0, "resumes " + c.resumes);
        check(h.server.downRequests == c.opens, "down requests " + h.server.downRequests + ", opens " + c.opens);
        check(c.ignoredReopens >= c.rotations, "ignored BYE/ROTATE " + c.ignoredReopens);
        check(c.gaps == 0, "gaps " + c.gaps);
        check(h.server.problems.isEmpty(), "server: " + h.server.problems);
        check(h.server.openDataBytes == 104, "open carried init and first packet: " + h.server.openDataBytes);
        System.out.println("  " + counters(c));
    }

    static void testAckOvertakesReopen() {
        section = "ack overtakes the reopen";
        // Through the CDN a down request can reach the gateway after ups made later. Their X-T-Ack must not pass
        // the `off` of that request: the gateway has dropped acknowledged bytes and ends the session (bad offset).
        Options options = new Options();
        options.downDelay = 0.6;
        Harness h = new Harness(options, 17);
        h.start();
        h.clock.advance(1.0);
        h.traffic(12.0 * 60.0, 0.2, 800);
        h.clock.advance(5.0);
        TGeshkaH2Session.Counters c = h.session.counters;
        check(h.failure == null, "failure " + h.failure);
        check(h.echoMatches(), "echo: " + h.echo());
        check(c.rotations >= 3 && c.resumes == 0, "rotations " + c.rotations + ", resumes " + c.resumes);
        check(h.server.problems.isEmpty(), "server: " + h.server.problems);
        check(h.server.acked == h.received.size(), "everything acknowledged in the end: " + h.server.acked + " of " + h.received.size());
        System.out.println("  " + counters(c));
    }

    static void testRotationsDirectOrder() {
        section = "rotations, HELLO before BYE";
        Options options = new Options();
        options.byeBeforeHello = false;
        Harness h = new Harness(options, 12);
        h.start();
        h.traffic(15.0 * 60.0, 1.0, 500);
        h.clock.advance(5.0);
        TGeshkaH2Session.Counters c = h.session.counters;
        check(h.failure == null && h.echoMatches(), "echo intact");
        check(c.rotations >= 4 && c.resumes == 0, "rotations " + c.rotations + ", resumes " + c.resumes);
        check(h.server.downRequests == c.opens, "no extra reopens");
    }

    static void testServerRotateFrameOnly() {
        section = "ROTATE frame before the timer";
        Options options = new Options();
        options.rotate = 60;
        Harness h = new Harness(options, 13, config -> config.rotateOverride = 1000.0);
        h.start();
        h.traffic(5.0 * 60.0, 1.0, 500);
        h.clock.advance(2.0);
        check(h.failure == null && h.echoMatches(), "echo intact");
        check(h.session.counters.rotations >= 4, "rotations by ROTATE " + h.session.counters.rotations);
    }

    static void testBrokenStreams() {
        section = "broken down streams";
        Harness h = new Harness(21);
        h.start();
        h.clock.advance(1.0);
        for (int round = 0; round < 12; round++) {
            h.traffic(40.0, 0.5, 4000);
            if (round % 2 == 0) {
                h.server.breakCurrent();
            } else {
                // Break while data is in flight.
                h.write(20000);
                h.clock.advance(0.01);
                h.server.breakCurrent();
            }
        }
        h.traffic(10.0, 0.5, 100);
        h.clock.advance(5.0);
        TGeshkaH2Session.Counters c = h.session.counters;
        check(h.failure == null, "failure " + h.failure);
        check(h.echoMatches(), "echo: " + h.echo());
        check(c.resumes >= 10, "resumes " + c.resumes);
        check(c.gaps == 0, "gaps " + c.gaps);
        check(h.server.problems.isEmpty(), "server: " + h.server.problems);
        System.out.println("  resumes " + c.resumes + ", rotations " + c.rotations + ", overlap " + c.overlapBytes + " bytes");
    }

    static void testSilentStream() {
        section = "silent down stream";
        Harness h = new Harness(31);
        h.start();
        h.clock.advance(1.0);
        h.server.silenceCurrent();
        h.write(100);
        h.clock.advance(60.0);
        check(h.session.counters.resumes == 0, "no reopen before 3 x ping + 5 s");
        h.clock.advance(10.0);
        check(h.session.counters.resumes == 1, "reopened after the watchdog: " + h.session.counters.resumes);
        h.traffic(20.0, 1.0, 100);
        h.clock.advance(2.0);
        check(h.failure == null && h.echoMatches(), "echo intact after the silent stream");
    }

    static void testLostUps() {
        section = "refused and lost ups";
        Options options = new Options();
        options.upFailRate = 0.2;
        options.upLostRate = 0.1;
        Harness h = new Harness(options, 41);
        h.start();
        h.clock.advance(1.0);
        h.traffic(10.0 * 60.0, 0.3, 6000);
        for (int i = 0; i < 5; i++) {
            h.write(150_000);
            h.clock.advance(0.5);
        }
        h.clock.advance(60.0);
        TGeshkaH2Session.Counters c = h.session.counters;
        check(h.failure == null, "failure " + h.failure);
        check(h.echoMatches(), "echo: " + h.echo());
        check(c.upRetries > 100, "retries " + c.upRetries);
        check(c.upDuplicates > 0 && c.upDuplicates <= h.server.duplicates, "duplicates (an answer may be lost) " + h.server.duplicates + "/" + c.upDuplicates);
        check(h.server.maxUpsInFlight <= 4 + 1, "ups in flight " + h.server.maxUpsInFlight);
        check(h.server.maxPiece == 32768, "largest piece " + h.server.maxPiece);
        check(h.server.maxDataHeaders <= 3 && h.server.maxHeaderChars <= 16384, "headers " + h.server.maxDataHeaders + " x " + h.server.maxHeaderChars);
        check(h.server.resets > 0, "up connection reset after network errors");
        check(h.server.problems.isEmpty(), "server: " + h.server.problems);
        System.out.println("  ups " + c.ups + ", retries " + c.upRetries + ", duplicates " + c.upDuplicates + ", resets " + h.server.resets);
    }

    static void testAcks() {
        section = "acknowledgements";
        Options options = new Options();
        options.window = 64 * 1024;
        Harness h = new Harness(options, 51);
        h.start();
        h.clock.advance(1.0);
        h.write(1000);
        h.clock.advance(6.0);
        check(h.server.acked == h.received.size(), "idle ack within 5 s: acked " + h.server.acked + " of " + h.received.size());
        int before = h.server.ackOnly;
        // The client only receives: the server answers big ups with big downs, acks go by win/4.
        for (int i = 0; i < 8; i++) {
            h.write(20000);
            h.clock.advance(0.2);
        }
        h.clock.advance(1.0);
        check(h.server.ackOnly > before, "acks without data");
        check(h.received.size() - h.server.acked < options.window, "unacknowledged stays under the window");
        h.clock.advance(6.0);
        check(h.server.acked == h.received.size(), "everything acknowledged");
    }

    static void testEnd() {
        section = "END";
        Harness h = new Harness(61);
        h.start();
        h.clock.advance(1.0);
        h.server.endSession(4401, "revoked");
        h.clock.advance(1.0);
        check(TGeshkaH2Session.Failure.end(4401, "revoked").equals(h.failure), "failure " + h.failure);
        check(h.server.invalidated, "HTTP layer dropped");
        int requests = h.server.downRequests;
        h.clock.advance(120.0);
        check(h.server.downRequests == requests, "no reopen after END");
    }

    static void testOpenRefusals() {
        section = "open refusals";
        Options options = new Options();
        options.openRefusals.add(404);
        Harness refused = new Harness(options, 71);
        refused.start();
        refused.clock.advance(2.0);
        check(TGeshkaH2Session.Failure.refused(404, "not found", 0).equals(refused.failure), "404: " + refused.failure);

        options = new Options();
        options.openRefusals.add(503);
        options.openRefusals.add(503);
        Harness busy = new Harness(options, 72);
        busy.start();
        busy.clock.advance(5.0);
        check(busy.failure == null && busy.openSeconds != null, "503 twice, then open: " + busy.failure);
        busy.traffic(10.0, 1.0, 100);
        busy.clock.advance(1.0);
        check(busy.echoMatches(), "echo after 503");

        options = new Options();
        options.silentOpen = true;
        Harness silent = new Harness(options, 73);
        silent.start();
        silent.clock.advance(14.0);
        check(silent.failure == null, "still waiting for HELLO");
        silent.clock.advance(2.0);
        check(TGeshkaH2Session.Failure.network("no HELLO").equals(silent.failure), "no HELLO in 15 s: " + silent.failure);
    }

    static void testResumeGone() {
        section = "resume refused";
        Harness h = new Harness(81);
        h.start();
        h.clock.advance(1.0);
        h.server.options.resumeStatus = 410;
        h.server.breakCurrent();
        h.clock.advance(2.0);
        check(TGeshkaH2Session.Failure.refused(410, "no session", 0).equals(h.failure), "410: " + h.failure);
    }

    static void testResumeRetries() {
        section = "resume retries";
        Harness h = new Harness(82);
        h.start();
        h.clock.advance(1.0);
        h.server.options.resumeStatus = 503;
        h.server.breakCurrent();
        h.clock.advance(10.0);
        check(h.failure == null && h.session.counters.downRetries >= 3, "retrying: " + h.session.counters.downRetries);
        h.server.options.resumeStatus = 0;
        h.clock.advance(6.0);
        check(h.failure == null && h.session.counters.resumes == 1, "resumed after 503s");
        h.server.options.resumeStatus = 503;
        h.server.breakCurrent();
        h.clock.advance(70.0);
        check(TGeshkaH2Session.Failure.network("resume: status 503").equals(h.failure), "gives up after a minute: " + h.failure);
    }

    static void testClose() {
        section = "close";
        Harness h = new Harness(91);
        h.start();
        h.clock.advance(1.0);
        h.session.close(true);
        h.clock.advance(1.0);
        check(h.server.fins == 1, "fin=1 sent");
        check(h.failure == null, "close is not a failure");
        int requests = h.server.downRequests + h.server.upRequests;
        h.session.write(new byte[]{1, 2, 3});
        h.clock.advance(30.0);
        check(h.server.downRequests + h.server.upRequests == requests, "nothing after close");
    }

    static void testWritesBeforeHello() {
        section = "writes before HELLO";
        Options options = new Options();
        options.latency = 0.5;
        Harness h = new Harness(options, 101);
        h.start(40000);
        h.write(500);
        h.write(70000);
        h.clock.advance(0.1);
        check(h.server.upRequests == 0, "ups wait for the session id");
        h.clock.advance(10.0);
        check(h.failure == null && h.echoMatches(), "echo: " + h.echo());
        check(h.server.openDataBytes == 32768, "open carried 32 KiB: " + h.server.openDataBytes);
    }

    static void testShortInit() {
        section = "init in pieces";
        Harness h = new Harness(111);
        // The 64-byte init comes in two writes that are not joined by the scheduler: the open waits for all 64.
        byte[] init = h.randomBytes(64);
        h.session.write(Arrays.copyOf(init, 30));
        h.clock.advance(0.5);
        check(h.server.downRequests == 0, "no open with 30 bytes");
        byte[] packet = h.randomBytes(40);
        h.written.write(packet, 0, packet.length);
        h.session.write(concat(Arrays.copyOfRange(init, 30, 64), packet));
        h.clock.advance(2.0);
        check(h.server.downRequests == 1 && h.server.openDataBytes == 104, "opened with init and packet: " + h.server.openDataBytes);
        h.traffic(5.0, 0.5, 100);
        h.clock.advance(1.0);
        check(h.failure == null && h.echoMatches(), "echo: " + h.echo());
    }

    public static void main(String[] args) throws Exception {
        testParser();
        testReceiver();
        testDataHeaders();
        testUpQueue();
        testDownState();
        testRotationsThroughCdn();
        testAckOvertakesReopen();
        testRotationsDirectOrder();
        testServerRotateFrameOnly();
        testBrokenStreams();
        testSilentStream();
        testLostUps();
        testAcks();
        testEnd();
        testOpenRefusals();
        testResumeGone();
        testResumeRetries();
        testClose();
        testWritesBeforeHello();
        testShortInit();
        System.out.println(passed + " of " + (passed + failed) + " checks passed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
