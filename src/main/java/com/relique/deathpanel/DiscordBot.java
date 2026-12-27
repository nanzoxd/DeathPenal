package com.relique.deathpanel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.logging.Logger;

/** Very small Discord client: REST calls plus the gateway, using only the JDK (no libraries). */
final class DiscordBot {
    private static final String API = "https://discord.com/api/v10";
    private static final String GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final String token;
    private final Logger log;
    private final BiConsumer<String, JsonObject> onEvent;

    private volatile WebSocket socket;
    private volatile boolean closed, acked = true;
    private volatile String sessionId, resumeUrl;
    private volatile Long seq;
    private ScheduledFuture<?> heartbeat;

    DiscordBot(String token, Logger log, BiConsumer<String, JsonObject> onEvent) {
        this.token = token;
        this.log = log;
        this.onEvent = onEvent;
    }

    void start() { timer.execute(this::connect); }

    void stop() {
        closed = true;
        timer.shutdownNow();
        WebSocket s = socket;
        if (s != null) s.abort();
    }

    private void connect() {
        if (closed) return;
        String url = sessionId != null && resumeUrl != null ? resumeUrl + "/?v=10&encoding=json" : GATEWAY;
        http.newWebSocketBuilder().buildAsync(URI.create(url), new Listener()).whenComplete((s, err) -> {
            if (err != null) {
                log.warning("Discord connect failed: " + err.getMessage());
                reconnect(null);
            }
        });
    }

    /** Drops the current socket (if it is still the current one) and connects again. */
    private synchronized void reconnect(WebSocket from) {
        if (closed || (from != null && from != socket)) return;
        socket = null;
        if (heartbeat != null) heartbeat.cancel(false);
        if (from != null) from.abort();
        timer.schedule(this::connect, 5, TimeUnit.SECONDS);
    }

    private synchronized void send(int op, JsonElement data) {
        WebSocket s = socket;
        if (s == null) return;
        JsonObject o = new JsonObject();
        o.addProperty("op", op);
        o.add("d", data);
        try {
            s.sendText(o.toString(), true).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warning("Discord send failed: " + e.getMessage());
        }
    }

    private void beat(WebSocket s) {
        if (!acked) { reconnect(s); return; }
        acked = false;
        send(1, seq == null ? com.google.gson.JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(seq));
    }

    private void receive(WebSocket ws, String text) {
        JsonObject m = JsonParser.parseString(text).getAsJsonObject();
        int op = m.get("op").getAsInt();
        if (m.has("s") && !m.get("s").isJsonNull()) seq = m.get("s").getAsLong();
        switch (op) {
            case 10 -> {
                long every = m.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                acked = true;
                heartbeat = timer.scheduleAtFixedRate(() -> beat(ws), every / 2, every, TimeUnit.MILLISECONDS);
                JsonObject d = new JsonObject();
                d.addProperty("token", token);
                if (sessionId != null) {
                    d.addProperty("session_id", sessionId);
                    d.addProperty("seq", seq);
                    send(6, d);
                } else {
                    d.addProperty("intents", 0);
                    JsonObject props = new JsonObject();
                    props.addProperty("os", "linux");
                    props.addProperty("browser", "relique");
                    props.addProperty("device", "relique");
                    d.add("properties", props);
                    send(2, d);
                }
            }
            case 11 -> acked = true;
            case 1 -> { acked = true; beat(ws); }
            case 7 -> reconnect(ws);
            case 9 -> { sessionId = null; reconnect(ws); }
            case 0 -> {
                String type = m.get("t").getAsString();
                JsonObject d = m.getAsJsonObject("d");
                if (type.equals("READY")) {
                    sessionId = d.get("session_id").getAsString();
                    resumeUrl = d.get("resume_gateway_url").getAsString();
                    log.info("Discord death panel: bot connected.");
                }
                onEvent.accept(type, d);
            }
            default -> { }
        }
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override public void onOpen(WebSocket ws) {
            if (closed) { ws.abort(); return; } // stopped while still connecting
            socket = ws;
            ws.request(1);
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String text = buf.toString();
                buf.setLength(0);
                try {
                    receive(ws, text);
                } catch (Throwable t) {
                    log.warning("Discord event error: " + t);
                }
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            if (code == 4004 || code >= 4010) {
                log.severe("Discord refused the bot (code " + code + " " + reason + "). Check discord.yml, then /deathpanel reload.");
                closed = true;
            } else {
                reconnect(ws);
            }
            return null;
        }

        @Override public void onError(WebSocket ws, Throwable error) { reconnect(ws); }
    }

    /** JSON request, with an optional PNG attachment called inv.png. Blocking: never call on the server thread. */
    JsonElement rest(String method, String path, JsonElement body, byte[] png) {
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(API + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bot " + token)
                    .header("User-Agent", "DiscordBot (relique, 1.0)");
            String json = body == null ? "" : body.toString();
            if (png == null) {
                rb.header("Content-Type", "application/json");
                rb.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
            } else {
                String b = "relique" + System.nanoTime();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write(("--" + b + "\r\nContent-Disposition: form-data; name=\"payload_json\"\r\n"
                        + "Content-Type: application/json\r\n\r\n" + json + "\r\n--" + b
                        + "\r\nContent-Disposition: form-data; name=\"files[0]\"; filename=\"inv.png\"\r\n"
                        + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(png);
                out.write(("\r\n--" + b + "--\r\n").getBytes(StandardCharsets.UTF_8));
                rb.header("Content-Type", "multipart/form-data; boundary=" + b);
                rb.method(method, HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
            }
            for (int attempt = 0; attempt < 3; attempt++) {
                HttpResponse<String> r = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 429) {
                    double wait = JsonParser.parseString(r.body()).getAsJsonObject().get("retry_after").getAsDouble();
                    Thread.sleep((long) (wait * 1000) + 100);
                    continue;
                }
                if (r.statusCode() / 100 != 2) {
                    log.warning("Discord " + method + " " + path.replaceAll("/[A-Za-z0-9_.\\-]{40,}", "/***")
                            + " -> HTTP " + r.statusCode() + " " + r.body());
                    return null;
                }
                return r.body().isEmpty() ? new JsonObject() : JsonParser.parseString(r.body());
            }
        } catch (Exception e) {
            log.warning("Discord request failed: " + e);
        }
        return null;
    }
}
