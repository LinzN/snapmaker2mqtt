/*
 * Copyright (c) 2026 MirraNET, Niklas Linz. All rights reserved.
 *
 * This file is part of the MirraNET project and is licensed under the
 * GNU Lesser General Public License v3.0 (LGPLv3).
 *
 * You may use, distribute and modify this code under the terms
 * of the LGPLv3 license. You should have received a copy of the
 * license along with this file. If not, see <https://www.gnu.org/licenses/lgpl-3.0.html>
 * or contact: niklas.linz@mirranet.de
 */

package de.mirranet.snapmaker.moonraker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * JSON-RPC client for the Moonraker WebSocket API ({@code ws://<host>:7125/websocket}),
 * which the Snapmaker U1 ships out of the box.
 *
 * <p>Handles request/response correlation, notifications and automatic reconnects.
 * All listener callbacks and all completions of {@link #call} futures run on a single
 * event thread, so listeners never see concurrent calls.
 *
 * <p>A watchdog pings the printer every {@value #PING_INTERVAL_SECONDS} s. If nothing at all arrives
 * for {@value #DEAD_AFTER_SECONDS} s the connection is treated as dead and re-established. Without
 * it a printer that is switched off or loses Wi-Fi leaves a half-open TCP connection behind that
 * never reports an error, and the client would wait for messages forever.
 */
public class MoonrakerClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MoonrakerClient.class.getName());
    private static final long REQUEST_TIMEOUT_SECONDS = 15;
    static final long PING_INTERVAL_SECONDS = 15;
    static final long DEAD_AFTER_SECONDS = 45;

    private final String host;
    private final int port;
    private final String apiKey;
    private final MoonrakerListener listener;
    private final HttpClient httpClient;
    private final ScheduledExecutorService executor;
    private final Map<Long, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong(1);

    private volatile WebSocket webSocket;
    private volatile boolean closed;
    private volatile long reconnectDelayMs = 1000;
    private volatile long lastReceived;
    /** The JDK WebSocket allows only one outstanding send, so all sends are chained here. */
    private final Object sendLock = new Object();
    private CompletableFuture<?> sendChain = CompletableFuture.completedFuture(null);

    /**
     * @param host     printer IP or host name
     * @param port     Moonraker port, 7125 on the U1
     * @param apiKey   Moonraker API key, only needed if [authorization] is enabled; may be null
     * @param listener receives connection changes and notifications
     */
    public MoonrakerClient(String host, int port, String apiKey, MoonrakerListener listener) {
        this.host = host;
        this.port = port;
        this.apiKey = apiKey;
        this.listener = listener;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "moonraker-" + host);
            t.setDaemon(true);
            return t;
        });
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isConnected() {
        return webSocket != null;
    }

    /**
     * Starts connecting in the background. Reconnects automatically until {@link #close()}.
     */
    public void start() {
        executor.execute(this::connect);
        executor.scheduleWithFixedDelay(this::watchdog, PING_INTERVAL_SECONDS, PING_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Runs a task on the event thread (the thread that runs all listener callbacks).
     */
    public void execute(Runnable task) {
        if (executor.isShutdown()) {
            return;
        }
        executor.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Task on Moonraker thread failed", e);
            }
        });
    }

    /**
     * Schedules a task on the event thread.
     */
    public void schedule(Runnable task, long delay, TimeUnit unit) {
        if (!executor.isShutdown()) {
            executor.schedule(() -> execute(task), delay, unit);
        }
    }

    /**
     * Sends a JSON-RPC request.
     *
     * @param method Moonraker method, e.g. {@code printer.objects.query}
     * @param params parameters, or {@code null}
     * @return future completed with the {@code result} value (a {@link JSONObject}, {@link JSONArray}
     * or plain value), or exceptionally with {@link MoonrakerException}
     */
    public CompletableFuture<Object> call(String method, JSONObject params) {
        WebSocket ws = webSocket;
        CompletableFuture<Object> future = new CompletableFuture<>();
        if (ws == null) {
            future.completeExceptionally(new MoonrakerException("not connected to the printer", -1));
            return future;
        }
        long id = ids.getAndIncrement();
        JSONObject request = new JSONObject();
        request.put("jsonrpc", "2.0");
        request.put("method", method);
        if (params != null) {
            request.put("params", params);
        }
        request.put("id", id);
        pending.put(id, future);
        // never block here: this runs on the event thread, and a send to a dead connection can hang
        send(ws, () -> ws.sendText(request.toString(), true)).whenComplete((r, e) -> {
            if (e != null) {
                CompletableFuture<Object> f = pending.remove(id);
                if (f != null) {
                    f.completeExceptionally(new MoonrakerException("sending failed: " + rootMessage(e), -1));
                }
            }
        });
        return future.orTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((r, e) -> {
            pending.remove(id);
            if (e instanceof TimeoutException) {
                LOG.warning("Moonraker request '" + method + "' to " + host + " timed out");
            }
        });
    }

    /**
     * Runs a G-code script ({@code printer.gcode.script}).
     */
    public CompletableFuture<Object> runGcode(String script) {
        return call("printer.gcode.script", new JSONObject().put("script", script));
    }

    @Override
    public void close() {
        closed = true;
        WebSocket ws = webSocket;
        webSocket = null;
        if (ws != null) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
        }
        executor.shutdownNow();
    }

    // ---- connection handling

    private CompletableFuture<WebSocket> send(WebSocket ws, java.util.function.Supplier<CompletableFuture<WebSocket>> op) {
        synchronized (sendLock) {
            CompletableFuture<WebSocket> next = sendChain.exceptionally(e -> null).thenCompose(v -> op.get());
            sendChain = next;
            return next;
        }
    }

    /** Pings the printer and drops the connection if it has gone silent. */
    private void watchdog() {
        WebSocket ws = webSocket;
        if (ws == null || closed) {
            return;
        }
        long silentMs = System.currentTimeMillis() - lastReceived;
        if (silentMs > DEAD_AFTER_SECONDS * 1000) {
            ws.abort();
            onClosed(ws, "no answer from the printer for " + silentMs / 1000 + " s");
            return;
        }
        send(ws, () -> ws.sendPing(ByteBuffer.allocate(0)));
    }

    private void connect() {
        if (closed) {
            return;
        }
        URI uri = URI.create("ws://" + host + ":" + port + "/websocket");
        WebSocket.Builder builder = httpClient.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("X-Api-Key", apiKey);
        }
        builder.buildAsync(uri, new SocketListener()).whenComplete((ws, error) -> {
            if (error != null) {
                LOG.warning("Cannot connect to Moonraker at " + uri + ": " + rootMessage(error)
                        + " - retrying in " + reconnectDelayMs / 1000 + " s");
                scheduleReconnect();
            }
        });
    }

    private void scheduleReconnect() {
        if (closed || executor.isShutdown()) {
            return;
        }
        long delay = reconnectDelayMs;
        reconnectDelayMs = Math.min(reconnectDelayMs * 2, 30_000);
        executor.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
    }

    private void onOpened(WebSocket ws) {
        synchronized (sendLock) {
            sendChain = CompletableFuture.completedFuture(null);
        }
        lastReceived = System.currentTimeMillis();
        webSocket = ws;
        reconnectDelayMs = 1000;
        LOG.info("Connected to Moonraker at " + host + ":" + port);
        execute(listener::onConnected);
    }

    private void onClosed(WebSocket ws, String reason) {
        if (webSocket != ws) {
            return;
        }
        webSocket = null;
        MoonrakerException error = new MoonrakerException("connection closed: " + reason, -1);
        pending.values().forEach(f -> f.completeExceptionally(error));
        pending.clear();
        if (closed) {
            return;
        }
        LOG.warning("Moonraker connection to " + host + " lost: " + reason);
        execute(listener::onDisconnected);
        scheduleReconnect();
    }

    private void onMessage(String text) {
        JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (JSONException e) {
            LOG.warning("Invalid JSON from Moonraker: " + e.getMessage());
            return;
        }
        if (msg.has("id") && (msg.has("result") || msg.has("error"))) {
            CompletableFuture<Object> future = pending.remove(msg.optLong("id", -1));
            if (future == null) {
                return;
            }
            JSONObject error = msg.optJSONObject("error");
            if (error != null) {
                MoonrakerException ex = new MoonrakerException(error.optString("message", "unknown error"),
                        error.optInt("code", -1));
                execute(() -> future.completeExceptionally(ex));
            } else {
                Object result = msg.get("result");
                execute(() -> future.complete(result));
            }
            return;
        }
        String method = msg.optString("method", null);
        if (method != null) {
            JSONArray params = msg.optJSONArray("params");
            JSONArray safeParams = params == null ? new JSONArray() : params;
            execute(() -> listener.onNotification(method, safeParams));
        }
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
    }

    private final class SocketListener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket ws) {
            onOpened(ws);
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            lastReceived = System.currentTimeMillis();
            buffer.append(data);
            if (last) {
                String text = buffer.toString();
                buffer.setLength(0);
                onMessage(text);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
            lastReceived = System.currentTimeMillis();
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            onClosed(ws, "closed by printer (" + statusCode + ")");
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            onClosed(ws, rootMessage(error));
        }
    }
}
