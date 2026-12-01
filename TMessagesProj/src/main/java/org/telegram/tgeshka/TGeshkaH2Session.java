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
import java.util.Random;

/**
 * One session of the gateway's HTTP transport (protocol h2.1, docs/tg-protocol-h2.md of the gateway): the byte stream
 * of one MTProto connection over a long GET down and short GETs up, through a CDN that has neither WebSocket nor
 * request bodies. The same logic as TGeshkaH2Session.swift of the iOS client and the Go client
 * internal/tgclient/h2.go of the gateway.
 *
 * The session knows nothing of OkHttp or timers: the HTTP layer and the clock come from outside
 * (TGeshkaH2OkHttp in the app, a simulated gateway in Tools/tgeshka/h2). Every method and every callback runs on
 * one thread, the one the HTTP layer and the scheduler deliver on. Plain Java without Android.
 */
public final class TGeshkaH2Session {

    public interface Cancellable {
        void cancel();
    }

    public interface Scheduler {
        /** Monotonic time in seconds. */
        double now();

        Cancellable schedule(double delay, Runnable block);
    }

    public static final class Request {
        public final String path;
        public final List<String[]> query;
        public final List<String[]> headers;
        public final double timeout;

        Request(String path, List<String[]> query, List<String[]> headers, double timeout) {
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.timeout = timeout;
        }

        public String queryValue(String name) {
            for (String[] item : query) {
                if (item[0].equals(name)) {
                    return item[1];
                }
            }
            return null;
        }

        public String header(String name) {
            for (String[] item : headers) {
                if (item[0].equalsIgnoreCase(name)) {
                    return item[1];
                }
            }
            return null;
        }
    }

    public static final class Response {
        public final int status;
        public final boolean duplicate;
        public final byte[] body;

        public Response(int status, boolean duplicate, byte[] body) {
            this.status = status;
            this.duplicate = duplicate;
            this.body = body == null ? new byte[0] : body;
        }
    }

    /** Events of one down stream. */
    public interface DownSink {
        void downData(int stream, int status, byte[] data);

        void downEnded(int stream, int status, String error);
    }

    public interface UpCallback {
        /** The answer, or the text of a network error. */
        void done(Response response, String error);
    }

    public interface Http {
        /** Starts a down stream; its events go to the sink under the given stream id. */
        Cancellable openDown(Request request, int stream, DownSink sink);

        /** Sends an up request: the callback gets the answer or the text of a network error. */
        void sendUp(Request request, UpCallback callback);

        /** The connection of the up requests looks dead: the next requests go on a new one. */
        void resetUp();

        /** Drops everything; requests already sent may still finish (the fin=1 of close). */
        void invalidate();
    }

    public interface Listener {
        void onOpen(double seconds);

        void onData(byte[] data);

        void onFailure(Failure failure);

        void onLog(String text);
    }

    public static final class Config {
        public final String token;
        public final String client;
        /** DC address hint {@code a} of the open request. */
        public final String hint;
        /** Open request to HELLO, the 503 retries included. */
        public double openTimeout = 15.0;
        /** Resume or rotation request to HELLO. */
        public double resumeHelloTimeout = 20.0;
        /** Reopen attempts of a broken stream go on this long. */
        public double resumeWindow = 60.0;
        public double upTimeout = 30.0;
        /** Repeats of one up piece go on this long. */
        public double upRetryWindow = 45.0;
        public int maxUpsInFlight = 4;
        public double ackInterval = 5.0;
        /** Tests: open a new down stream after this long instead of {@code rotate} of HELLO (0 = off). */
        public double rotateOverride;
        /** Tests: ask the server for PING frames this often, ms (0 = off). */
        public int pingMs;

        public Config(String token, String client, String hint) {
            this.token = token;
            this.client = client;
            this.hint = hint;
        }
    }

    public static final class Failure {
        public static final int END = 1;
        public static final int REFUSED = 2;
        public static final int NETWORK = 3;
        public static final int PROTOCOL = 4;

        public final int kind;
        /** END: the close code. REFUSED: the {@code code} of the JSON answer, 0 when there is none. */
        public final int code;
        /** REFUSED: the HTTP status. */
        public final int status;
        /** END: the reason. REFUSED: {@code error} of the JSON answer. NETWORK, PROTOCOL: the description. */
        public final String text;

        private Failure(int kind, int code, int status, String text) {
            this.kind = kind;
            this.code = code;
            this.status = status;
            this.text = text == null ? "" : text;
        }

        public static Failure end(int code, String reason) {
            return new Failure(END, code, 0, reason);
        }

        public static Failure refused(int status, String error, int code) {
            return new Failure(REFUSED, code, status, error);
        }

        public static Failure network(String description) {
            return new Failure(NETWORK, 0, 0, description);
        }

        public static Failure protocol(String description) {
            return new Failure(PROTOCOL, 0, 0, description);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Failure)) {
                return false;
            }
            Failure f = (Failure) o;
            return kind == f.kind && code == f.code && status == f.status && text.equals(f.text);
        }

        @Override
        public int hashCode() {
            return kind * 31 + code;
        }

        @Override
        public String toString() {
            switch (kind) {
                case END:
                    return "end(" + code + ", " + text + ")";
                case REFUSED:
                    return "refused(" + status + ", " + text + (code != 0 ? ", " + code : "") + ")";
                case NETWORK:
                    return "network(" + text + ")";
                default:
                    return "protocol(" + text + ")";
            }
        }
    }

    public static final class Counters {
        public int opens;
        public int rotations;
        public int resumes;
        public int byes;
        public int ignoredReopens;
        public int downRetries;
        public int upRetries;
        public int upDuplicates;
        public int acks;
        public int gaps;
        public long overlapBytes;
        public long bytesUp;
        public long bytesDown;
        public int ups;
    }

    private static final class Stream {
        final int id;
        final boolean resume;
        final long off;
        final double started;
        Cancellable handle;
        final TGeshkaH2Wire.FrameParser parser = new TGeshkaH2Wire.FrameParser();
        final ByteArrayOutputStream errorBody = new ByteArrayOutputStream();
        boolean gotHello;
        boolean finished;
        Cancellable watchdog;
        Cancellable helloTimer;

        Stream(int id, boolean resume, long off, double started) {
            this.id = id;
            this.resume = resume;
            this.off = off;
            this.started = started;
        }
    }

    private static final Random RANDOM = new Random();

    public Listener listener;

    /** Events of the down streams of this session. */
    private final DownSink sink = new DownSink() {
        @Override
        public void downData(int stream, int status, byte[] data) {
            onDownData(stream, status, data);
        }

        @Override
        public void downEnded(int stream, int status, String error) {
            onDownEnded(stream, status, error);
        }
    };

    private final Config config;
    private final Http http;
    private final Scheduler scheduler;

    public final Counters counters = new Counters();
    private String sid;
    private TGeshkaH2Wire.Hello hello;
    private boolean closed;

    private final ByteArrayOutputStream initial = new ByteArrayOutputStream();
    private boolean openScheduled;
    private boolean openStarted;
    private byte[] openFirst = new byte[0];
    private double openStart;

    private final TGeshkaH2Wire.Receiver receiver = new TGeshkaH2Wire.Receiver();
    private final TGeshkaH2Wire.Acks acks = new TGeshkaH2Wire.Acks();
    private final TGeshkaH2Wire.UpQueue up;
    private final TGeshkaH2Wire.DownState down = new TGeshkaH2Wire.DownState();
    private final Map<Integer, Stream> streams = new HashMap<>();
    private boolean reopenIsRotation;
    private double resumeDeadline = -1;
    private double resumeDelay;
    private Cancellable retryTimer;
    private Cancellable rotateTimer;
    private Cancellable ackTimer;
    private int upEpoch;
    private long requestCounter;

    public TGeshkaH2Session(Config config, Http http, Scheduler scheduler) {
        this.config = config;
        this.http = http;
        this.scheduler = scheduler;
        this.up = new TGeshkaH2Wire.UpQueue(config.maxUpsInFlight);
        // `r` only has to differ between requests: a random start keeps the addresses of different sessions and
        // launches apart too, so no cache on the way can join two requests.
        this.requestCounter = 1 + (RANDOM.nextLong() >>> 14);
    }

    public long received() {
        return receiver.received();
    }

    public String sid() {
        return sid;
    }

    public TGeshkaH2Wire.Hello hello() {
        return hello;
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * The value of X-T-Ack. While a stream from {@code off} is opening, acks stay at {@code off}: the gateway drops
     * the bytes it has acknowledged and ends the session on a stream from below them (409 bad offset), and through
     * the CDN an ack sent after the open request can reach it first.
     */
    private long ackValue() {
        long value = receiver.received();
        for (Stream stream : streams.values()) {
            if (stream.resume && !stream.gotHello) {
                value = Math.min(value, stream.off);
            }
        }
        return value;
    }

    // MARK: Writes

    /** Bytes of the up stream in order. The first bytes (the 64-byte init and the first packet) open the session. */
    public void write(byte[] data) {
        if (closed || data == null || data.length == 0) {
            return;
        }
        if (!openStarted) {
            initial.write(data, 0, data.length);
            if (!openScheduled) {
                // tgnet writes the init and the first packet together; whatever else it writes right away goes
                // into the same open request.
                openScheduled = true;
                scheduler.schedule(0.0, this::openIfReady);
            }
            return;
        }
        up.enqueue(data);
        pumpUps();
    }

    private void openIfReady() {
        openScheduled = false;
        if (closed || openStarted || initial.size() < TGeshkaH2Wire.INIT_SIZE) {
            return;
        }
        openStarted = true;
        byte[] all = initial.toByteArray();
        initial.reset();
        int count = Math.min(all.length, TGeshkaH2Wire.CLIENT_DATA);
        openFirst = new byte[count];
        System.arraycopy(all, 0, openFirst, 0, count);
        if (all.length > count) {
            byte[] rest = new byte[all.length - count];
            System.arraycopy(all, count, rest, 0, rest.length);
            up.enqueue(rest);
        }
        openStart = scheduler.now();
        counters.bytesUp += count;
        startStream(false);
    }

    /** Ends the session; {@code fin} tells the gateway at once (otherwise it closes the session after {@code idle}). */
    public void close(boolean fin) {
        if (closed) {
            return;
        }
        if (fin && sid != null) {
            List<String[]> query = new ArrayList<>();
            query.add(new String[]{"s", sid});
            query.add(new String[]{"fin", "1"});
            http.sendUp(request(TGeshkaH2Wire.UP_PATH, query, new ArrayList<String[]>(), 3.0), (response, error) -> {
            });
        }
        closed = true;
        teardown();
    }

    private void fail(Failure failure) {
        if (closed) {
            return;
        }
        log("failed: " + failure);
        closed = true;
        teardown();
        if (listener != null) {
            listener.onFailure(failure);
        }
    }

    private void teardown() {
        for (Stream stream : new ArrayList<>(streams.values())) {
            finish(stream);
        }
        streams.clear();
        if (retryTimer != null) {
            retryTimer.cancel();
            retryTimer = null;
        }
        if (rotateTimer != null) {
            rotateTimer.cancel();
            rotateTimer = null;
        }
        if (ackTimer != null) {
            ackTimer.cancel();
            ackTimer = null;
        }
        http.invalidate();
    }

    // MARK: Requests

    private String nextR() {
        requestCounter++;
        return Long.toString(requestCounter);
    }

    private Request request(String path, List<String[]> query, List<String[]> extraHeaders, double timeout) {
        query.add(new String[]{"r", nextR()});
        List<String[]> headers = new ArrayList<>();
        headers.add(new String[]{"Authorization", "Bearer " + config.token});
        if (config.client != null && !config.client.isEmpty()) {
            headers.add(new String[]{TGeshkaH2Wire.CLIENT_HEADER, config.client});
        }
        headers.addAll(extraHeaders);
        return new Request(path, query, headers, timeout);
    }

    private static Failure describe(int status, byte[] body) {
        Map<String, Object> fields = TGeshkaH2Wire.Json.parseObject(new String(body, StandardCharsets.UTF_8));
        String error = "";
        int code = 0;
        if (fields != null) {
            Object value = fields.get("error");
            if (value instanceof String) {
                error = (String) value;
            }
            code = (int) TGeshkaH2Wire.Json.number(fields, "code");
        }
        return Failure.refused(status, error, code);
    }

    private void log(String text) {
        if (listener != null) {
            listener.onLog(text);
        }
    }

    // MARK: Down streams

    private void startStream(boolean resume) {
        if (closed) {
            return;
        }
        int id = down.beginAttempt();
        if (id == TGeshkaH2Wire.DownState.NONE) {
            return;
        }
        List<String[]> query = new ArrayList<>();
        List<String[]> extra = new ArrayList<>();
        long off = receiver.received();
        if (resume) {
            if (sid == null) {
                down.attemptFailed(id);
                return;
            }
            query.add(new String[]{"s", sid});
            query.add(new String[]{"off", Long.toString(off)});
        } else {
            if (config.hint != null && !config.hint.isEmpty()) {
                query.add(new String[]{"a", config.hint});
            }
            extra = TGeshkaH2Wire.dataHeaders(openFirst);
        }
        if (config.pingMs > 0) {
            query.add(new String[]{"ping", Integer.toString(config.pingMs)});
        }
        double now = scheduler.now();
        Stream stream = new Stream(id, resume, resume ? off : 0, now);
        streams.put(id, stream);
        double helloTimeout = resume ? config.resumeHelloTimeout : Math.max(1.0, openStart + config.openTimeout - now);
        stream.helloTimer = scheduler.schedule(helloTimeout, () -> {
            if (stream.finished) {
                return;
            }
            log("stream " + stream.id + ": no HELLO in " + (int) helloTimeout + " s");
            finish(stream);
            attemptFailed(stream, 0, new byte[0], "no HELLO");
        });
        log(resume ? "stream " + id + ": resume from " + off : "stream " + id + ": open");
        Request request = request(TGeshkaH2Wire.DOWN_PATH, query, extra, 120.0);
        stream.handle = http.openDown(request, id, sink);
    }

    /** Stops a stream: no more events of it are processed. */
    private void finish(Stream stream) {
        stream.finished = true;
        if (stream.watchdog != null) {
            stream.watchdog.cancel();
            stream.watchdog = null;
        }
        if (stream.helloTimer != null) {
            stream.helloTimer.cancel();
            stream.helloTimer = null;
        }
        if (stream.handle != null) {
            stream.handle.cancel();
            stream.handle = null;
        }
        streams.remove(stream.id);
    }

    private void onDownData(int id, int status, byte[] data) {
        Stream stream = streams.get(id);
        if (closed || stream == null || stream.finished) {
            return;
        }
        if (status != 200) {
            if (stream.errorBody.size() < 4096) {
                stream.errorBody.write(data, 0, Math.min(data.length, 4096 - stream.errorBody.size()));
            }
            return;
        }
        stream.parser.append(data, 0, data.length);
        while (!closed && !stream.finished) {
            TGeshkaH2Wire.Frame frame;
            try {
                frame = stream.parser.next();
            } catch (ProtocolException e) {
                log("stream " + id + ": bad frame " + e.getMessage());
                finish(stream);
                if (stream.gotHello) {
                    requestReopen(id, false);
                } else {
                    attemptFailed(stream, 0, new byte[0], "bad frame");
                }
                return;
            }
            if (frame == null) {
                return;
            }
            handle(frame, stream);
        }
    }

    private void onDownEnded(int id, int status, String error) {
        Stream stream = streams.get(id);
        if (closed || stream == null || stream.finished) {
            return;
        }
        finish(stream);
        if (stream.gotHello) {
            log("stream " + id + ": ended (" + (error != null ? error : "no error") + ")");
            requestReopen(id, false);
        } else {
            attemptFailed(stream, status, stream.errorBody.toByteArray(), error);
        }
    }

    private void armWatchdog(Stream stream) {
        if (stream.watchdog != null) {
            stream.watchdog.cancel();
        }
        double ping = Math.max(hello != null ? hello.ping : 20, 1);
        double limit = 3.0 * ping + 5.0;
        // Nothing for three PING intervals: the stream is dead even if TCP is not.
        stream.watchdog = scheduler.schedule(limit, () -> {
            if (stream.finished) {
                return;
            }
            log("stream " + stream.id + ": silent for " + (int) limit + " s");
            finish(stream);
            requestReopen(stream.id, false);
        });
    }

    private void handle(TGeshkaH2Wire.Frame frame, Stream stream) {
        if (frame.type == TGeshkaH2Wire.TYPE_HELLO) {
            handleHello(frame.hello, stream);
            return;
        }
        if (!stream.gotHello) {
            log("stream " + stream.id + ": first frame is not HELLO");
            finish(stream);
            attemptFailed(stream, 0, new byte[0], "first frame is not HELLO");
            return;
        }
        armWatchdog(stream);
        switch (frame.type) {
            case TGeshkaH2Wire.TYPE_DATA: {
                byte[] fresh = receiver.accept(frame.offset, frame.bytes);
                if (fresh == TGeshkaH2Wire.Receiver.GAP) {
                    counters.gaps++;
                    log("stream " + stream.id + ": gap at " + frame.offset + ", have " + receiver.received());
                    finish(stream);
                    requestReopen(stream.id, false);
                } else if (fresh == TGeshkaH2Wire.Receiver.DUPLICATE) {
                    counters.overlapBytes += frame.bytes.length;
                } else {
                    counters.bytesDown += fresh.length;
                    counters.overlapBytes += frame.bytes.length - fresh.length;
                    if (listener != null) {
                        listener.onData(fresh);
                    }
                    if (closed) {
                        return;
                    }
                    if (acks.isDue(ackValue(), hello != null ? hello.window : 0)) {
                        sendAck();
                    }
                }
                break;
            }
            case TGeshkaH2Wire.TYPE_ROTATE:
                requestReopen(stream.id, true);
                break;
            case TGeshkaH2Wire.TYPE_BYE:
                counters.byes++;
                log("stream " + stream.id + ": BYE " + frame.reason);
                finish(stream);
                requestReopen(stream.id, false);
                break;
            case TGeshkaH2Wire.TYPE_END:
                fail(Failure.end(frame.code, frame.reason));
                break;
            default:
                break;
        }
    }

    private void handleHello(TGeshkaH2Wire.Hello value, Stream stream) {
        if (stream.gotHello) {
            log("stream " + stream.id + ": second HELLO");
            finish(stream);
            requestReopen(stream.id, false);
            return;
        }
        boolean valid;
        if (stream.resume) {
            valid = value.sid.equals(sid) && value.off == stream.off;
        } else {
            valid = value.off == 0;
        }
        if (!valid || !down.helloReceived(stream.id)) {
            log("stream " + stream.id + ": HELLO does not match the request");
            finish(stream);
            attemptFailed(stream, 0, new byte[0], "HELLO does not match the request");
            return;
        }
        stream.gotHello = true;
        if (stream.helloTimer != null) {
            stream.helloTimer.cancel();
            stream.helloTimer = null;
        }
        boolean first = sid == null;
        sid = value.sid;
        hello = value;
        counters.opens++;
        if (!first) {
            if (reopenIsRotation) {
                counters.rotations++;
            } else {
                counters.resumes++;
            }
        }
        reopenIsRotation = false;
        resumeDeadline = -1;
        resumeDelay = 0.0;
        if (retryTimer != null) {
            retryTimer.cancel();
            retryTimer = null;
        }

        double rotate = config.rotateOverride > 0 ? config.rotateOverride : Math.max(value.rotate, 10);
        if (rotateTimer != null) {
            rotateTimer.cancel();
        }
        int id = stream.id;
        rotateTimer = scheduler.schedule(rotate, () -> requestReopen(id, true));
        armWatchdog(stream);
        log("stream " + id + ": HELLO off=" + value.off + " in " + (int) ((scheduler.now() - stream.started) * 1000.0) + " ms");

        if (first) {
            scheduleAckTimer();
            if (listener != null) {
                listener.onOpen(scheduler.now() - openStart);
            }
            if (closed) {
                return;
            }
            pumpUps();
        }
    }

    /** Tests: breaks the current down stream as a lost connection would; the session resumes it from {@code received}. */
    public void dropCurrentStream() {
        Stream stream = streams.get(down.current());
        if (stream == null || stream.finished) {
            return;
        }
        log("stream " + stream.id + ": dropped");
        finish(stream);
        requestReopen(stream.id, false);
    }

    /** A stream asks for a new down stream: only the current one, and only when no new stream is being opened. */
    private void requestReopen(int id, boolean rotation) {
        if (closed || sid == null) {
            return;
        }
        if (!down.mayReopen(id)) {
            counters.ignoredReopens++;
            return;
        }
        reopenIsRotation = rotation;
        if (rotateTimer != null) {
            rotateTimer.cancel();
            rotateTimer = null;
        }
        startStream(true);
    }

    private void attemptFailed(Stream stream, int status, byte[] body, String error) {
        down.attemptFailed(stream.id);
        if (closed) {
            return;
        }
        double now = scheduler.now();
        if (!stream.resume) {
            // The open request carries the first bytes: it is repeated only when the gateway refused it before
            // making a session (503 going away or busy).
            if (status == 503 && now + 1.0 < openStart + config.openTimeout) {
                log("open refused with 503, again in 1 s");
                retryTimer = scheduler.schedule(1.0, () -> {
                    retryTimer = null;
                    startStream(false);
                });
                return;
            }
            if (status != 0 && status != 200) {
                fail(describe(status, body));
            } else {
                fail(Failure.network(error != null ? error : "open failed"));
            }
            return;
        }
        if (status >= 400 && status < 500) {
            fail(describe(status, body));
            return;
        }
        if (resumeDeadline < 0) {
            resumeDeadline = now + config.resumeWindow;
        }
        if (now >= resumeDeadline) {
            fail(Failure.network("resume: " + (status != 0 ? "status " + status : (error != null ? error : "failed"))));
            return;
        }
        reopenIsRotation = false;
        counters.downRetries++;
        resumeDelay = TGeshkaH2Wire.nextDelay(resumeDelay, 5.0);
        retryTimer = scheduler.schedule(resumeDelay, () -> {
            retryTimer = null;
            startStream(true);
        });
    }

    // MARK: Acknowledgements

    private void scheduleAckTimer() {
        ackTimer = scheduler.schedule(config.ackInterval, () -> {
            if (closed) {
                return;
            }
            if (acks.isIdleDue(ackValue())) {
                sendAck();
            }
            scheduleAckTimer();
        });
    }

    private void sendAck() {
        if (sid == null || acks.inFlight) {
            return;
        }
        acks.inFlight = true;
        long value = ackValue();
        List<String[]> query = new ArrayList<>();
        query.add(new String[]{"s", sid});
        List<String[]> extra = new ArrayList<>();
        extra.add(new String[]{TGeshkaH2Wire.ACK_HEADER, Long.toString(value)});
        http.sendUp(request(TGeshkaH2Wire.UP_PATH, query, extra, config.upTimeout), (response, error) -> {
            if (closed) {
                return;
            }
            acks.inFlight = false;
            if (response != null && response.status / 100 == 2) {
                acks.confirmed(value);
                counters.acks++;
            }
            if (acks.isDue(ackValue(), hello != null ? hello.window : 0)) {
                sendAck();
            }
        });
    }

    // MARK: Up

    private void pumpUps() {
        if (closed || sid == null) {
            return;
        }
        TGeshkaH2Wire.UpQueue.Piece piece;
        while ((piece = up.take()) != null) {
            sendUp(piece.seq, piece.data, scheduler.now() + config.upRetryWindow, 0.0, true);
        }
    }

    /**
     * Sends one piece; after a network error or a 5xx the same {@code n} with the same bytes goes again (the
     * gateway drops repeats it has already taken).
     */
    private void sendUp(long seq, byte[] data, double deadline, double delay, boolean first) {
        if (sid == null || closed) {
            return;
        }
        long ack = ackValue();
        List<String[]> extra = new ArrayList<>();
        extra.add(new String[]{TGeshkaH2Wire.ACK_HEADER, Long.toString(ack)});
        extra.addAll(TGeshkaH2Wire.dataHeaders(data));
        List<String[]> query = new ArrayList<>();
        query.add(new String[]{"s", sid});
        query.add(new String[]{"n", Long.toString(seq)});
        Request request = request(TGeshkaH2Wire.UP_PATH, query, extra, config.upTimeout);
        int epoch = upEpoch;
        counters.ups++;
        http.sendUp(request, (response, error) -> {
            if (closed) {
                return;
            }
            String problem = error != null ? error : "no answer";
            if (response != null) {
                if (response.status / 100 == 2) {
                    up.accepted(seq);
                    acks.confirmed(ack);
                    if (response.duplicate) {
                        counters.upDuplicates++;
                    }
                    if (first) {
                        counters.bytesUp += data.length;
                    }
                    pumpUps();
                    return;
                }
                if (response.status < 500) {
                    fail(describe(response.status, response.body));
                    return;
                }
                problem = "status " + response.status;
            } else if (epoch == upEpoch) {
                // A network error: the connection of the ups may be dead, the next requests go on a new one.
                upEpoch++;
                http.resetUp();
            }
            double now = scheduler.now();
            if (now >= deadline) {
                fail(Failure.network("up " + seq + ": " + problem));
                return;
            }
            counters.upRetries++;
            double next = TGeshkaH2Wire.nextDelay(delay, 3.0);
            scheduler.schedule(next, () -> sendUp(seq, data, deadline, next, false));
        });
    }
}
