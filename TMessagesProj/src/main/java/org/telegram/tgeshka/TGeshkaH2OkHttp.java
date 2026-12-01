/*
 * This file is part of TGeshka, an unofficial client based on Telegram for Android.
 * It is licensed under GNU GPL v. 2 or later.
 */

package org.telegram.tgeshka;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * The HTTP layer of {@link TGeshkaH2Session} on OkHttp. HTTPS goes as HTTP/2 (ALPN h2), as the CDN needs: over
 * HTTP/1.1 the edge holds the down stream in 16 KB pieces. Every down stream gets a connection pool (and a
 * connection) of its own, so a dead connection is dropped with its stream and never taken for the next one; the
 * ups of a session share one pool. All callbacks come on the executor of the session.
 * Plain Java with OkHttp, no Android: the e2e harness in Tools/tgeshka/h2 runs it against the gateway.
 */
public final class TGeshkaH2OkHttp implements TGeshkaH2Session.Http {

    public interface Log {
        void log(String text);
    }

    /** One thread for the sessions: every method and callback of a session runs on it. */
    public static final class Executor implements TGeshkaH2Session.Scheduler {
        private final ScheduledThreadPoolExecutor executor;

        public Executor(String name) {
            ThreadFactory factory = runnable -> {
                Thread thread = new Thread(runnable, name);
                thread.setDaemon(true);
                return thread;
            };
            executor = new ScheduledThreadPoolExecutor(1, factory);
            executor.setRemoveOnCancelPolicy(true);
        }

        @Override
        public double now() {
            return System.nanoTime() / 1_000_000_000.0;
        }

        @Override
        public TGeshkaH2Session.Cancellable schedule(double delay, Runnable block) {
            AtomicBoolean cancelled = new AtomicBoolean();
            ScheduledFuture<?> future = executor.schedule(() -> {
                if (!cancelled.get()) {
                    run(block);
                }
            }, Math.max(0L, (long) (delay * 1000.0)), TimeUnit.MILLISECONDS);
            return () -> {
                cancelled.set(true);
                future.cancel(false);
            };
        }

        public void execute(Runnable block) {
            executor.execute(() -> run(block));
        }

        private static void run(Runnable block) {
            try {
                block.run();
            } catch (Throwable e) {
                // One broken callback must not stop the thread of all sessions.
                e.printStackTrace();
            }
        }
    }

    /**
     * The client the layers share: one dispatcher (its limits are far above the per-host default of 5, since every
     * open down stream holds a call), HTTP/2 first, no cache, no cookies.
     */
    public static OkHttpClient createBaseClient() {
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(512);
        dispatcher.setMaxRequestsPerHost(512);
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    private final HttpUrl baseUrl;
    private final Executor executor;
    private final OkHttpClient base;
    private final Log log;
    private OkHttpClient upClient;
    private volatile boolean invalidated;
    private boolean protocolWarned;

    public TGeshkaH2OkHttp(String baseUrl, Executor executor, OkHttpClient base, Log log) {
        this.baseUrl = HttpUrl.parse(baseUrl);
        this.executor = executor;
        this.base = base;
        this.log = log;
    }

    private Request build(TGeshkaH2Session.Request request) {
        if (baseUrl == null) {
            return null;
        }
        String path = baseUrl.encodedPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        HttpUrl.Builder url = baseUrl.newBuilder().encodedPath(path + request.path).query(null);
        for (String[] item : request.query) {
            url.addQueryParameter(item[0], item[1]);
        }
        Request.Builder builder = new Request.Builder().url(url.build()).get();
        for (String[] header : request.headers) {
            builder.header(header[0], header[1]);
        }
        return builder.build();
    }

    private void checkProtocol(Response response) {
        if (response.protocol() != Protocol.HTTP_2 && !protocolWarned) {
            protocolWarned = true;
            if (log != null) {
                log.log("answer over " + response.protocol() + ", not HTTP/2: the CDN may hold the down stream");
            }
        }
    }

    @Override
    public TGeshkaH2Session.Cancellable openDown(TGeshkaH2Session.Request request, int stream, TGeshkaH2Session.DownSink sink) {
        // Own pool: the connection lives and dies with this stream. No silent retries: the open request carries
        // the first bytes of the stream, a repeat would open a second session.
        OkHttpClient client = base.newBuilder()
                .connectionPool(new ConnectionPool(1, 5, TimeUnit.SECONDS))
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
        Request built = build(request);
        if (invalidated || built == null) {
            executor.execute(() -> sink.downEnded(stream, 0, invalidated ? "invalidated" : "bad url"));
            return () -> {
            };
        }
        Call call = client.newCall(built);
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                executor.execute(() -> sink.downEnded(stream, 0, describe(e)));
                client.connectionPool().evictAll();
            }

            @Override
            public void onResponse(Call call, Response response) {
                int status = response.code();
                checkProtocol(response);
                String error = null;
                try (ResponseBody body = response.body()) {
                    if (body != null) {
                        InputStream in = body.byteStream();
                        byte[] buffer = new byte[16 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            byte[] chunk = Arrays.copyOf(buffer, read);
                            executor.execute(() -> sink.downData(stream, status, chunk));
                        }
                    }
                } catch (IOException e) {
                    error = describe(e);
                }
                String ended = error;
                executor.execute(() -> sink.downEnded(stream, status, ended));
                client.connectionPool().evictAll();
            }
        });
        return () -> {
            call.cancel();
            client.connectionPool().evictAll();
        };
    }

    private OkHttpClient upClient() {
        if (upClient == null) {
            upClient = base.newBuilder()
                    .connectionPool(new ConnectionPool(2, 60, TimeUnit.SECONDS))
                    .build();
        }
        return upClient;
    }

    @Override
    public void sendUp(TGeshkaH2Session.Request request, TGeshkaH2Session.UpCallback callback) {
        if (invalidated) {
            return;
        }
        Request built = build(request);
        if (built == null) {
            return;
        }
        Call upCall = upClient().newCall(built);
        if (request.timeout > 0) {
            upCall.timeout().timeout((long) (request.timeout * 1000.0), TimeUnit.MILLISECONDS);
        }
        upCall.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                String error = describe(e);
                executor.execute(() -> callback.done(null, error));
            }

            @Override
            public void onResponse(Call call, Response response) {
                int status = response.code();
                boolean duplicate = "1".equals(response.header(TGeshkaH2Wire.DUP_HEADER));
                byte[] body = new byte[0];
                try (ResponseBody responseBody = response.body()) {
                    if (responseBody != null) {
                        body = readLimited(responseBody.byteStream(), 4096);
                    }
                } catch (IOException ignored) {
                }
                TGeshkaH2Session.Response answer = new TGeshkaH2Session.Response(status, duplicate, body);
                executor.execute(() -> callback.done(answer, null));
            }
        });
    }

    @Override
    public void resetUp() {
        OkHttpClient old = upClient;
        upClient = null;
        if (old != null) {
            old.connectionPool().evictAll();
        }
    }

    @Override
    public void invalidate() {
        invalidated = true;
        resetUp();
    }

    private static byte[] readLimited(InputStream in, int limit) throws IOException {
        List<byte[]> parts = new ArrayList<>();
        int total = 0;
        byte[] buffer = new byte[1024];
        int read;
        while ((read = in.read(buffer)) > 0) {
            if (total < limit) {
                int take = Math.min(read, limit - total);
                parts.add(Arrays.copyOf(buffer, take));
                total += take;
            }
        }
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    private static String describe(IOException e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message != null ? ": " + message : "");
    }
}
