/*
 * This file is part of TGeshka, an unofficial client based on Telegram for Android.
 * It is licensed under GNU GPL v. 2 or later.
 *
 * e2e of the HTTP transport against the real gateway (through the CDN or directly), with the app's own
 * TGeshkaH2Session and OkHttp layer: one session holds for a while, sends req_pq_multi to a DC every few seconds
 * and checks that every resPQ comes back with its nonce, through rotations (and dropped streams with -drop, and
 * writes of more than 32 KiB with -burst). The Java counterpart of the gateway's own h2 check and
 * of Tests/TGeshkaH2/e2e of the iOS client. A burst (-burst, -burst2) is one write of many req_pq: the DC answers only
 * a few of them, so they are not waited for; that every byte of the burst went up exactly once shows in the
 * answers to the regular req_pq after it (a lost or doubled byte breaks AES-CTR of the stream and the DC goes
 * silent). JVM 11+ with okhttp 4.12, okio-jvm 3.6, kotlin-stdlib:
 *   W=TMessagesProj/src/main/java/org/telegram/tgeshka
 *   javac -encoding UTF-8 -cp "jars/*" -d out $W/TGeshkaH2Wire.java $W/TGeshkaH2Session.java $W/TGeshkaH2OkHttp.java \
 *     Tools/tgeshka/h2/TGeshkaH2E2e.java
 *   java -cp "out:jars/*" TGeshkaH2E2e -url https://<cdn> -token-file <file> -dc 2 -hold 600 -every 2 [-drop 60] [-burst 900]
 * The token is read from the file and never printed.
 */

import org.telegram.tgeshka.TGeshkaH2OkHttp;
import org.telegram.tgeshka.TGeshkaH2Session;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class TGeshkaH2E2e {

    static final SecureRandom RANDOM = new SecureRandom();

    /** The bytes tgnet would write for req_pq_multi: obfuscated2 init, abridged, AES-256-CTR. */
    static final class MTProtoStream {
        private final Cipher enc;
        private final Cipher dec;
        private byte[] initBytes;
        private final ByteArrayOutputStream plain = new ByteArrayOutputStream();

        MTProtoStream(int dc) throws Exception {
            byte[] nonce = new byte[64];
            while (true) {
                RANDOM.nextBytes(nonce);
                long first = le32(nonce, 0);
                long second = le32(nonce, 4);
                if ((nonce[0] & 0xff) != 0xef && first != 0x44414548L && first != 0x54534f50L && first != 0x20544547L
                        && first != 0xeeeeeeeeL && first != 0xddddddddL && first != 0x02010316L && second != 0) {
                    break;
                }
            }
            nonce[56] = (byte) 0xef;
            nonce[57] = (byte) 0xef;
            nonce[58] = (byte) 0xef;
            nonce[59] = (byte) 0xef;
            nonce[60] = (byte) (dc & 0xff);
            nonce[61] = (byte) ((dc >> 8) & 0xff);
            enc = Cipher.getInstance("AES/CTR/NoPadding");
            enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Arrays.copyOfRange(nonce, 8, 40), "AES"), new IvParameterSpec(Arrays.copyOfRange(nonce, 40, 56)));
            byte[] reversed = new byte[48];
            for (int i = 0; i < 48; i++) {
                reversed[i] = nonce[55 - i];
            }
            dec = Cipher.getInstance("AES/CTR/NoPadding");
            dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(Arrays.copyOfRange(reversed, 0, 32), "AES"), new IvParameterSpec(Arrays.copyOfRange(reversed, 32, 48)));
            byte[] encrypted = enc.update(nonce);
            initBytes = new byte[64];
            System.arraycopy(nonce, 0, initBytes, 0, 56);
            System.arraycopy(encrypted, 56, initBytes, 56, 8);
        }

        static long le32(byte[] b, int o) {
            return (b[o] & 0xffL) | (b[o + 1] & 0xffL) << 8 | (b[o + 2] & 0xffL) << 16 | (b[o + 3] & 0xffL) << 24;
        }

        /** An abridged packet, encrypted; the first one carries the init. */
        byte[] packet(byte[] payload) {
            int n = payload.length / 4;
            byte[] header = n < 0x7f ? new byte[]{(byte) n} : new byte[]{0x7f, (byte) n, (byte) (n >> 8), (byte) (n >> 16)};
            byte[] plainPacket = new byte[header.length + payload.length];
            System.arraycopy(header, 0, plainPacket, 0, header.length);
            System.arraycopy(payload, 0, plainPacket, header.length, payload.length);
            byte[] out = enc.update(plainPacket);
            if (initBytes != null) {
                byte[] joined = new byte[64 + out.length];
                System.arraycopy(initBytes, 0, joined, 0, 64);
                System.arraycopy(out, 0, joined, 64, out.length);
                initBytes = null;
                out = joined;
            }
            return out;
        }

        /** req_pq_multi with a fresh nonce: {bytes, nonce}. */
        byte[][] reqPQ() {
            byte[] nonce = new byte[16];
            RANDOM.nextBytes(nonce);
            byte[] msg = new byte[40];
            long now = System.currentTimeMillis();
            long seconds = now / 1000;
            long fraction = ((now % 1000) * 1_000_000L) & ~3L;
            long msgId = seconds << 32 | fraction;
            for (int i = 0; i < 8; i++) {
                msg[8 + i] = (byte) (msgId >>> (8 * i));
            }
            msg[16] = 20;
            long constructor = 0xbe7e8ef1L;
            for (int i = 0; i < 4; i++) {
                msg[20 + i] = (byte) (constructor >>> (8 * i));
            }
            System.arraycopy(nonce, 0, msg, 24, 16);
            return new byte[][]{packet(msg), nonce};
        }

        /** Decrypts incoming bytes and returns the complete packets. */
        List<byte[]> receive(byte[] data) {
            byte[] decrypted = dec.update(data);
            plain.write(decrypted, 0, decrypted.length);
            byte[] buffer = plain.toByteArray();
            int pos = 0;
            List<byte[]> packets = new ArrayList<>();
            while (pos < buffer.length) {
                int n = buffer[pos] & 0xff;
                int headerSize = 1;
                if (n == 0x7f) {
                    if (buffer.length - pos < 4) {
                        break;
                    }
                    n = (buffer[pos + 1] & 0xff) | (buffer[pos + 2] & 0xff) << 8 | (buffer[pos + 3] & 0xff) << 16;
                    headerSize = 4;
                }
                if (buffer.length - pos < headerSize + n * 4) {
                    break;
                }
                packets.add(Arrays.copyOfRange(buffer, pos + headerSize, pos + headerSize + n * 4));
                pos += headerSize + n * 4;
            }
            plain.reset();
            plain.write(buffer, pos, buffer.length - pos);
            return packets;
        }

        /** The nonce of a resPQ, null for anything else. */
        static byte[] resPQNonce(byte[] packet) {
            if (packet.length < 40) {
                return null;
            }
            for (int i = 0; i < 8; i++) {
                if (packet[i] != 0) {
                    return null;
                }
            }
            if (le32(packet, 20) != 0x05162463L) {
                return null;
            }
            return Arrays.copyOfRange(packet, 24, 40);
        }
    }

    static final class Outstanding {
        final byte[] nonce;
        final long sent;

        Outstanding(byte[] nonce, long sent) {
            this.nonce = nonce;
            this.sent = sent;
        }
    }

    final Map<String, String> options;
    final TGeshkaH2OkHttp.Executor executor = new TGeshkaH2OkHttp.Executor("h2e2e");
    final long start = System.nanoTime();
    final CountDownLatch done = new CountDownLatch(1);
    MTProtoStream mtproto;
    TGeshkaH2Session session;
    final List<Outstanding> outstanding = new ArrayList<>();
    final Set<String> burstNonces = new HashSet<>();
    int burstSent;
    int burstAnswered;
    long burstBytes;
    int sent;
    int answered;
    int unexpected;
    int outOfOrder;
    final List<Double> latencies = new ArrayList<>();
    String failure;
    boolean finished;
    double openMs = -1;
    double hold;
    int exitCode = 1;

    TGeshkaH2E2e(Map<String, String> options) {
        this.options = options;
    }

    double elapsed() {
        return (System.nanoTime() - start) / 1e9;
    }

    void log(String text) {
        System.out.println(String.format(Locale.ROOT, "[%7.1f] %s", elapsed(), text));
    }

    double option(String name, double fallback) {
        String value = options.get(name);
        return value != null ? Double.parseDouble(value) : fallback;
    }

    void begin() throws Exception {
        String token = new String(Files.readAllBytes(Paths.get(options.get("token-file"))), StandardCharsets.UTF_8).trim();
        hold = option("hold", 300);
        mtproto = new MTProtoStream((int) option("dc", 2));
        TGeshkaH2Session.Config config = new TGeshkaH2Session.Config(token, options.getOrDefault("client", "android/0.0.0-e2e"), null);
        if (option("rotate", 0) > 0) {
            config.rotateOverride = option("rotate", 0);
        }
        TGeshkaH2OkHttp http = new TGeshkaH2OkHttp(options.get("url"), executor, TGeshkaH2OkHttp.createBaseClient(), this::log);
        session = new TGeshkaH2Session(config, http, executor);
        session.listener = new TGeshkaH2Session.Listener() {
            @Override
            public void onOpen(double seconds) {
                openMs = seconds * 1000.0;
                log(String.format(Locale.ROOT, "opened in %.0f ms", openMs));
            }

            @Override
            public void onData(byte[] data) {
                received(data);
            }

            @Override
            public void onFailure(TGeshkaH2Session.Failure value) {
                failure = value.toString();
                finish();
            }

            @Override
            public void onLog(String text) {
                log(text);
            }
        };
        int burst = (int) option("burst", 0);
        if (burst > 0) {
            log("burst of " + burst + " req_pq in the open");
            sendBurst(burst);
        }
        sendReqPQ(1);
        tick();
        double drop = option("drop", 0);
        if (drop > 0) {
            scheduleDrop(drop);
        }
        int burst2 = (int) option("burst2", 0);
        if (burst2 > 0) {
            executor.schedule(option("burst2-at", 30), () -> {
                if (!finished) {
                    log("burst of " + burst2 + " req_pq");
                    sendBurst(burst2);
                }
            });
        }
        executor.schedule(hold, () -> drain(System.nanoTime() + 20_000_000_000L));
    }

    void sendReqPQ(int count) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            byte[][] request = mtproto.reqPQ();
            bytes.write(request[0], 0, request[0].length);
            outstanding.add(new Outstanding(request[1], System.nanoTime()));
            sent++;
        }
        session.write(bytes.toByteArray());
    }

    void sendBurst(int count) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            byte[][] request = mtproto.reqPQ();
            bytes.write(request[0], 0, request[0].length);
            burstNonces.add(Arrays.toString(request[1]));
            burstSent++;
        }
        burstBytes += bytes.size();
        session.write(bytes.toByteArray());
    }

    void tick() {
        executor.schedule(option("every", 2), () -> {
            if (finished || elapsed() >= hold) {
                return;
            }
            sendReqPQ(1);
            tick();
        });
    }

    void scheduleDrop(double every) {
        executor.schedule(every, () -> {
            if (finished || elapsed() >= hold) {
                return;
            }
            session.dropCurrentStream();
            scheduleDrop(every);
        });
    }

    void received(byte[] data) {
        for (byte[] packet : mtproto.receive(data)) {
            byte[] nonce = MTProtoStream.resPQNonce(packet);
            if (nonce == null) {
                unexpected++;
                log("unexpected packet of " + packet.length + " bytes");
                continue;
            }
            int position = -1;
            for (int i = 0; i < outstanding.size(); i++) {
                if (Arrays.equals(outstanding.get(i).nonce, nonce)) {
                    position = i;
                    break;
                }
            }
            if (position < 0 && burstNonces.remove(Arrays.toString(nonce))) {
                burstAnswered++;
                continue;
            }
            if (position < 0) {
                unexpected++;
                log("resPQ with an unknown nonce");
                continue;
            }
            Outstanding item = outstanding.remove(position);
            if (position != 0) {
                outOfOrder++;
            }
            answered++;
            latencies.add((System.nanoTime() - item.sent) / 1e6);
        }
    }

    void drain(long deadline) {
        if (finished) {
            return;
        }
        if (outstanding.isEmpty() || System.nanoTime() > deadline) {
            session.close(true);
            finish();
            return;
        }
        executor.schedule(0.5, () -> drain(deadline));
    }

    void finish() {
        if (finished) {
            return;
        }
        finished = true;
        TGeshkaH2Session.Counters c = session.counters;
        List<Double> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        double median = sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2);
        double p90 = sorted.isEmpty() ? 0 : sorted.get(Math.min(sorted.size() - 1, sorted.size() * 9 / 10));
        System.out.println(String.format(Locale.ROOT, "held %.0f s, open %.0f ms", elapsed(), openMs));
        if (burstSent > 0) {
            System.out.println("burst req_pq " + burstSent + " (" + burstBytes + " bytes in one write), answered " + burstAnswered);
        }
        System.out.println("req_pq sent " + sent + ", answered " + answered + ", missing " + outstanding.size() + ", unexpected " + unexpected + ", out of order " + outOfOrder);
        System.out.println(String.format(Locale.ROOT, "resPQ latency median %.0f ms, p90 %.0f ms", median, p90));
        System.out.println("opens " + c.opens + ", rotations " + c.rotations + ", resumes " + c.resumes + ", byes " + c.byes + ", ignored reopens " + c.ignoredReopens + ", down retries " + c.downRetries);
        System.out.println("ups " + c.ups + ", up retries " + c.upRetries + ", duplicates " + c.upDuplicates + ", acks " + c.acks + ", gaps " + c.gaps + ", overlap " + c.overlapBytes + " bytes");
        System.out.println("bytes up " + c.bytesUp + ", down " + c.bytesDown);
        if (failure != null) {
            System.out.println("FAILURE: " + failure);
        }
        boolean ok = failure == null && outstanding.isEmpty() && unexpected == 0 && c.gaps == 0 && answered == sent;
        System.out.println(ok ? "RESULT: OK" : "RESULT: FAIL");
        exitCode = ok ? 0 : 1;
        done.countDown();
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            if (args[i].startsWith("-")) {
                options.put(args[i].substring(1), args[i + 1]);
            }
        }
        if (!options.containsKey("url") || !options.containsKey("token-file")) {
            System.out.println("usage: TGeshkaH2E2e -url https://... -token-file FILE [-client android/x] [-dc 2] [-hold 300] [-every 2] [-drop 0] [-burst 0] [-burst2 0 -burst2-at 30] [-rotate 0]");
            System.exit(2);
        }
        TGeshkaH2E2e run = new TGeshkaH2E2e(options);
        run.executor.execute(() -> {
            try {
                run.begin();
            } catch (Exception e) {
                run.failure = "start: " + e;
                System.out.println("FAILURE: " + run.failure);
                run.done.countDown();
            }
        });
        run.done.await();
        System.exit(run.exitCode);
    }
}
