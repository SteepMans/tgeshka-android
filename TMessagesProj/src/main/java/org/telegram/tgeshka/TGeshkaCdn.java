/*
 * This file is part of TGeshka, an unofficial client based on Telegram for Android.
 * It is licensed under GNU GPL v. 2 or later.
 */

package org.telegram.tgeshka;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.ConnectionsManager;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * The spare path to the gateway through the CDN (HTTP transport, docs/tg-protocol-h2.md). When a WebSocket of
 * tgnet does not open in 4 s, tgnet hands one end of a socket pair here ({@link #open}); a {@link Bridge} carries
 * its bytes over a {@link TGeshkaH2Session}. The route (direct or CDN) is kept here and in tgnet: while it is the
 * CDN, new connections go there at once; every 5 minutes and on every change of the network the direct entry is
 * tried again, and when it answers, the connections go back to it.
 */
public final class TGeshkaCdn {

    public static final int ROUTE_DIRECT_OPENED = 0;
    public static final int ROUTE_DIRECT_FAILED = 1;

    private static final String PREFS = "tgeshka_gateway";
    private static final String KEY_ROUTE = "route";
    /** Tests only: the CDN at this address, always (CI emulator). Not in the settings. */
    private static final String KEY_TEST_URL = "cdn_test_url";

    private static final long PROBE_MIN = 5 * 60 * 1000L;
    private static final long PROBE_MAX = 60 * 60 * 1000L;
    private static final long PROBE_TICK = 60 * 1000L;
    /** A WebSocket that fails this soon after a successful probe means the probe does not tell the truth. */
    private static final long PROBE_FLAP = 2 * 60 * 1000L;

    private static final Object lock = new Object();
    private static TGeshkaH2OkHttp.Executor executor;
    private static OkHttpClient baseClient;
    private static boolean started;

    private static volatile boolean routeCdn;
    private static volatile boolean testMode;
    private static volatile String url = "";

    // Executor thread only.
    private static final Set<Bridge> bridges = new HashSet<>();
    private static long probeInterval = PROBE_MIN;
    private static long lastProbe;
    private static long lastProbeOk;
    private static boolean probing;

    private static final AtomicInteger openSessions = new AtomicInteger();
    private static final AtomicLong bytesUp = new AtomicLong();
    private static final AtomicLong bytesDown = new AtomicLong();
    private static volatile long lastOpenMillis;

    private TGeshkaCdn() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String buildUrl() {
        String value = BuildConfig.TGESHKA_CDN_URL;
        return value == null ? "" : value.trim();
    }

    private static boolean isValidUrl(String value) {
        return value != null && value.startsWith("https://") && value.length() > "https://".length();
    }

    /**
     * The CDN works for the gateway of the build only: a key of another gateway means nothing there. An empty
     * TGESHKA_CDN_URL at build time turns the path off.
     */
    public static boolean isAvailable() {
        return !url.isEmpty();
    }

    /** Called from {@link TGeshkaGateway#applyToNative()}; reads the settings and passes the route to tgnet. */
    static void configure() {
        String test = prefs().getString(KEY_TEST_URL, "");
        testMode = isValidUrl(test);
        String value = testMode ? test : buildUrl();
        url = isValidUrl(value) && (testMode || !TGeshkaGateway.hasCustomUrl()) ? value : "";
        routeCdn = isAvailable() && (testMode || "cdn".equals(prefs().getString(KEY_ROUTE, "")));
        ConnectionsManager.native_setGatewayRoute(routeCdn);
        if (isAvailable()) {
            start();
        }
    }

    private static TGeshkaH2OkHttp.Executor executor() {
        synchronized (lock) {
            if (executor == null) {
                executor = new TGeshkaH2OkHttp.Executor("TGeshkaH2");
            }
            return executor;
        }
    }

    private static OkHttpClient baseClient() {
        synchronized (lock) {
            if (baseClient == null) {
                baseClient = TGeshkaH2OkHttp.createBaseClient();
            }
            return baseClient;
        }
    }

    private static void start() {
        synchronized (lock) {
            if (started) {
                return;
            }
            started = true;
        }
        executor().schedule(PROBE_TICK / 1000.0, TGeshkaCdn::probeTick);
        try {
            ConnectivityManager manager = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    onNetworkChanged();
                }

                @Override
                public void onLost(Network network) {
                    onNetworkChanged();
                }
            };
            if (Build.VERSION.SDK_INT >= 24) {
                manager.registerDefaultNetworkCallback(callback);
            } else {
                manager.registerNetworkCallback(new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback);
            }
        } catch (Throwable e) {
            FileLog.e(e, false);
        }
    }

    private static void log(String text) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("TGeshka CDN: " + text);
        }
    }

    // MARK: Route

    private static synchronized void setRoute(boolean cdn) {
        if (routeCdn == cdn) {
            return;
        }
        routeCdn = cdn;
        ConnectionsManager.native_setGatewayRoute(cdn);
        prefs().edit().putString(KEY_ROUTE, cdn ? "cdn" : "direct").apply();
        log("route: " + (cdn ? "CDN" : "direct"));
        TGeshkaGateway.postChanged();
    }

    /** From tgnet (a network thread): the WebSocket opened, or did not open and the connection went to the CDN. */
    public static void onRoute(int account, int event) {
        executor().execute(() -> {
            if (!isAvailable() || testMode) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (event == ROUTE_DIRECT_OPENED) {
                probeInterval = PROBE_MIN;
                setRoute(false);
            } else if (event == ROUTE_DIRECT_FAILED) {
                if (!routeCdn && lastProbeOk != 0 && now - lastProbeOk < PROBE_FLAP) {
                    probeInterval = Math.min(probeInterval * 2, PROBE_MAX);
                    log("direct entry failed right after a probe, next probe in " + probeInterval / 1000 + " s");
                }
                lastProbe = now;
                setRoute(true);
            }
        });
    }

    /** Reconnect from the settings: the direct entry first again. The route changes before tgnet reconnects. */
    public static void resetRoute() {
        if (!isAvailable()) {
            return;
        }
        if (!testMode) {
            setRoute(false);
        }
        executor().execute(() -> {
            probeInterval = PROBE_MIN;
            closeAll();
        });
    }

    private static void onNetworkChanged() {
        executor().schedule(2.0, () -> probe(true));
    }

    private static void probeTick() {
        try {
            probe(false);
        } finally {
            executor().schedule(PROBE_TICK / 1000.0, TGeshkaCdn::probeTick);
        }
    }

    /** GET /v1/info on the direct entry: when it answers, the direct entry works again. */
    private static void probe(boolean force) {
        if (!isAvailable() || testMode || probing || !TGeshkaGateway.hasToken()) {
            return;
        }
        if (!routeCdn && bridges.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastProbe < probeInterval) {
            return;
        }
        probing = true;
        lastProbe = now;
        Request request;
        try {
            request = new Request.Builder()
                    .url(TGeshkaGateway.infoUrl(TGeshkaGateway.getUrl()))
                    .header("Authorization", "Bearer " + TGeshkaGateway.getToken())
                    .header("X-TGeshka-Client", TGeshkaGateway.clientName())
                    .get()
                    .build();
        } catch (Exception e) {
            probing = false;
            return;
        }
        OkHttpClient client = baseClient().newBuilder().callTimeout(5, TimeUnit.SECONDS).build();
        client.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                executor().execute(() -> {
                    probing = false;
                    log("probe of the direct entry: no answer");
                });
            }

            @Override
            public void onResponse(Call call, Response response) {
                int code = response.code();
                response.close();
                executor().execute(() -> {
                    probing = false;
                    log("probe of the direct entry: HTTP " + code);
                    if (code == 200) {
                        lastProbeOk = SystemClock.elapsedRealtime();
                        setRoute(false);
                        closeAll();
                    }
                });
            }
        });
    }

    private static void closeAll() {
        for (Bridge bridge : new ArrayList<>(bridges)) {
            bridge.close(true);
        }
    }

    // MARK: Connections

    /**
     * From tgnet (a network thread): carry the connection whose other end is {@code fd} through the CDN. On true
     * the fd is ours and is closed here; on false tgnet closes it.
     */
    public static boolean open(int account, int fd, String hint) {
        if (!isAvailable() || !TGeshkaGateway.hasToken()) {
            return false;
        }
        ParcelFileDescriptor pfd;
        try {
            pfd = ParcelFileDescriptor.adoptFd(fd);
        } catch (Throwable e) {
            FileLog.e(e, false);
            return false;
        }
        try {
            new Bridge(account, pfd, hint).start();
        } catch (Throwable e) {
            FileLog.e(e, false);
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
        return true;
    }

    /** {open sessions, bytes up, bytes down, last open ms} */
    static long[] stats() {
        return new long[]{openSessions.get(), bytesUp.get(), bytesDown.get(), lastOpenMillis};
    }

    public static boolean isRouteCdn() {
        return routeCdn;
    }

    public static int openSessions() {
        return openSessions.get();
    }

    private static void report(int code, String reason) {
        TGeshkaGateway.onNativeError(code, reason);
    }

    /** One tgnet connection over one HTTP session. */
    private static final class Bridge {
        private static final byte[] END = new byte[0];
        /** MSG_NOSIGNAL: tgnet may close its end at any moment. */
        private static final int NO_SIGNAL = 0x4000;

        final int account;
        final ParcelFileDescriptor pfd;
        final FileDescriptor fd;
        final String hint;
        final LinkedBlockingQueue<byte[]> toTgnet = new LinkedBlockingQueue<>();
        final AtomicInteger users = new AtomicInteger(2);
        TGeshkaH2Session session;
        boolean opened;
        boolean closed;

        Bridge(int account, ParcelFileDescriptor pfd, String hint) {
            this.account = account;
            this.pfd = pfd;
            this.fd = pfd.getFileDescriptor();
            this.hint = hint == null ? "" : hint;
        }

        void start() {
            // The session exists before the reader posts the first bytes: both go through the same executor.
            executor().execute(this::begin);
            Thread reader = new Thread(this::readLoop, "TGeshkaCdnRead");
            Thread writer = new Thread(this::writeLoop, "TGeshkaCdnWrite");
            reader.setDaemon(true);
            writer.setDaemon(true);
            reader.start();
            writer.start();
        }

        private void begin() {
            if (closed) {
                return;
            }
            bridges.add(this);
            TGeshkaH2Session.Config config = new TGeshkaH2Session.Config(TGeshkaGateway.getToken(), TGeshkaGateway.clientName(), hint.isEmpty() ? null : hint);
            TGeshkaH2OkHttp http = new TGeshkaH2OkHttp(url, executor(), baseClient(), text -> log("account" + account + ": " + text));
            session = new TGeshkaH2Session(config, http, executor());
            session.listener = new TGeshkaH2Session.Listener() {
                @Override
                public void onOpen(double seconds) {
                    opened = true;
                    lastOpenMillis = (long) (seconds * 1000.0);
                    openSessions.incrementAndGet();
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.d("TGeshka CDN: account" + account + " HTTP transport opened in " + lastOpenMillis + " ms, dc address " + (hint.isEmpty() ? "-" : hint));
                    }
                    TGeshkaGateway.postChanged();
                }

                @Override
                public void onData(byte[] data) {
                    bytesDown.addAndGet(data.length);
                    toTgnet.offer(data);
                }

                @Override
                public void onFailure(TGeshkaH2Session.Failure failure) {
                    failed(failure);
                }

                @Override
                public void onLog(String text) {
                    log("account" + account + ": " + text);
                }
            };
        }

        /** Executor thread. */
        private void failed(TGeshkaH2Session.Failure failure) {
            log("account" + account + ": HTTP transport failed: " + failure);
            switch (failure.kind) {
                case TGeshkaH2Session.Failure.END:
                    if (failure.code == TGeshkaGateway.ERROR_TOKEN_REVOKED) {
                        ConnectionsManager.native_gatewayRejected();
                    }
                    if (failure.code != 1000 && failure.code != 1001) {
                        report(failure.code, failure.text);
                    }
                    break;
                case TGeshkaH2Session.Failure.REFUSED:
                    if (failure.status == 404) {
                        ConnectionsManager.native_gatewayRejected();
                        report(TGeshkaGateway.ERROR_REJECTED, "http 404");
                    } else if (failure.status == 429) {
                        report(TGeshkaGateway.ERROR_LIMIT, failure.text);
                    } else if (failure.status != 409 && failure.status != 410) {
                        report(TGeshkaGateway.ERROR_CDN, "http " + failure.status + " " + failure.text);
                        if (!opened) {
                            cdnFailed();
                        }
                    }
                    break;
                default:
                    report(TGeshkaGateway.ERROR_CDN, failure.text);
                    if (!opened) {
                        cdnFailed();
                    }
                    break;
            }
            close(false);
        }

        /** The CDN did not open either: the next connection tries the direct entry again. */
        private void cdnFailed() {
            if (!testMode) {
                setRoute(false);
            }
        }

        /** Executor thread. Data for tgnet already received is written before its end is shut down. */
        void close(boolean fin) {
            if (closed) {
                return;
            }
            closed = true;
            bridges.remove(this);
            if (session != null) {
                session.close(fin);
            }
            if (opened) {
                openSessions.decrementAndGet();
                TGeshkaGateway.postChanged();
            }
            toTgnet.offer(END);
        }

        private void readLoop() {
            byte[] buffer = new byte[64 * 1024];
            try {
                while (true) {
                    int read = Os.read(fd, buffer, 0, buffer.length);
                    if (read <= 0) {
                        break;
                    }
                    byte[] chunk = new byte[read];
                    System.arraycopy(buffer, 0, chunk, 0, read);
                    bytesUp.addAndGet(read);
                    executor().execute(() -> {
                        if (!closed && session != null) {
                            session.write(chunk);
                        }
                    });
                }
            } catch (Throwable e) {
                // Shut down or closed by tgnet.
            }
            // tgnet closed its end (or the bridge shut it down): the session ends with fin.
            executor().execute(() -> close(true));
            release();
        }

        private void writeLoop() {
            try {
                while (true) {
                    byte[] data = toTgnet.take();
                    if (data == END) {
                        break;
                    }
                    int offset = 0;
                    while (offset < data.length) {
                        offset += Os.sendto(fd, data, offset, data.length - offset, NO_SIGNAL, null, 0);
                    }
                }
            } catch (Throwable e) {
                // tgnet closed its end.
            }
            try {
                Os.shutdown(fd, OsConstants.SHUT_RDWR);
            } catch (Throwable ignored) {
            }
            executor().execute(() -> close(true));
            release();
        }

        private void release() {
            if (users.decrementAndGet() == 0) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
