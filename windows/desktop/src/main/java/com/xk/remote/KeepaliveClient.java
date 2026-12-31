package com.xk.remote;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Client for the VPS RDP keep-alive service (keeps the Windows session active/unlocked while XKRemote is in use). */
public final class KeepaliveClient {
    private static final String BASE = "https://remote.example.com";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public static class Status {
        public String state = "stopped";
        public String message = "";
        public int width;
        public int height;
    }

    private KeepaliveClient() {}

    private static JsonObject post(String path, JsonObject body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(BASE + path))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
        if (resp.statusCode() >= 400) {
            String msg = o.has("message") ? o.get("message").getAsString() : (o.has("error") ? o.get("error").getAsString() : ("HTTP " + resp.statusCode()));
            throw new RuntimeException(msg);
        }
        return o;
    }

    public static JsonObject start(String owner, String user, String password) throws Exception {
        JsonObject b = new JsonObject();
        b.addProperty("owner", owner); b.addProperty("user", user); b.addProperty("password", password);
        // Lock-screen downgrade always asks for a 1080p RDP session.
        b.addProperty("width", 1920); b.addProperty("height", 1080);
        return post("/signal/keepalive/start", b);
    }

    public static JsonObject stop(String owner) throws Exception {
        JsonObject b = new JsonObject();
        b.addProperty("owner", owner);
        return post("/signal/keepalive/stop", b);
    }

    public static Status status() throws Exception { return status(null); }

    /** Reads keepalive status, optionally scoped to this controller's device id. */
    public static Status status(String owner) throws Exception {
        String url = BASE + "/signal/keepalive/status";
        if (owner != null && !owner.isEmpty()) {
            url += "?owner=" + java.net.URLEncoder.encode(owner, "UTF-8");
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(8)).GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
        Status s = new Status();
        s.state = o.has("state") ? o.get("state").getAsString() : "unknown";
        s.message = o.has("message") ? o.get("message").getAsString() : "";
        s.width = o.has("width") ? o.get("width").getAsInt() : 0;
        s.height = o.has("height") ? o.get("height").getAsInt() : 0;
        return s;
    }
}