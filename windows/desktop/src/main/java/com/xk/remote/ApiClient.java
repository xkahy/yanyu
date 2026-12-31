package com.xk.remote;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import javax.net.ssl.SSLException;

/**
 * Client for the YanYu account API (Go backend, /api/v1/auth/* and /api/v1/devices).
 * All calls are asynchronous; callbacks run on a background thread, so callers wrap UI updates
 * with SwingUtilities.invokeLater.
 */
public final class ApiClient {
    private ApiClient() {}

    public interface Cb {
        void ok(JsonObject body);
        void fail(String message);
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(Long.getLong("xk.api.connect.timeout", 6000L)))
        .build();

    private static final Duration REQUEST_TIMEOUT = Duration.ofMillis(Long.getLong("xk.api.request.timeout", 12000L));

    public static void login(String base, String username, String password, Cb cb) {
        JsonObject b = new JsonObject();
        b.addProperty("username", username == null ? "" : username.trim());
        b.addProperty("password", password == null ? "" : password);
        call("POST", base, "/api/v1/auth/login", null, b, cb);
    }

    public static void register(String base, String username, String email, String password, Cb cb) {
        JsonObject b = new JsonObject();
        b.addProperty("username", username == null ? "" : username.trim());
        b.addProperty("email", email == null ? "" : email.trim());
        b.addProperty("password", password == null ? "" : password);
        call("POST", base, "/api/v1/auth/register", null, b, cb);
    }

    /** Changes the signed-in account password: POST /api/v1/auth/change-password {oldPassword,newPassword}. */
    public static void changePassword(String base, String token, String oldPassword, String newPassword, Cb cb) {
        JsonObject b = new JsonObject();
        b.addProperty("oldPassword", oldPassword == null ? "" : oldPassword);
        b.addProperty("newPassword", newPassword == null ? "" : newPassword);
        call("POST", base, "/api/v1/auth/change-password", token, b, cb);
    }

    public static void logout(String base, String token, Cb cb) {
        call("POST", base, "/api/v1/auth/logout", token, new JsonObject(), cb);
    }

    public static void me(String base, String token, Cb cb) {
        call("GET", base, "/api/v1/auth/me", token, null, cb);
    }

    public static void listDevices(String base, String token, Cb cb) {
        call("GET", base, "/api/v1/devices", token, null, cb);
    }

    public static void bindDevice(String base, String token, String deviceId, String deviceSecret, String name, Cb cb) {
        JsonObject b = new JsonObject();
        b.addProperty("deviceId", deviceId);
        b.addProperty("deviceSecret", deviceSecret);
        b.addProperty("name", name == null ? "" : name);
        call("POST", base, "/api/v1/devices", token, b, cb);
    }

    public static void unbindDevice(String base, String token, String id, Cb cb) {
        call("DELETE", base, "/api/v1/devices/" + urlEncode(id), token, null, cb);
    }

    // ---- port mappings (reverse tunnel HTTP/WS exposure) ----

    public static void listMappings(String base, String token, Cb cb) {
        call("GET", base, "/api/v1/mappings", token, null, cb);
    }

    public static void createMapping(String base, String token, String alias, int targetPort,
                                     String protocol, String note, Cb cb) {
        JsonObject b = new JsonObject();
        b.addProperty("alias", alias == null ? "" : alias);
        b.addProperty("targetHost", "127.0.0.1");
        b.addProperty("targetPort", targetPort);
        b.addProperty("protocol", protocol == null ? "http" : protocol);
        if (note != null) b.addProperty("note", note);
        call("POST", base, "/api/v1/mappings", token, b, cb);
    }

    public static void setMappingEnabled(String base, String token, String id, boolean enabled, Cb cb) {
        JsonObject b = new JsonObject();
        b.addProperty("enabled", enabled);
        call("PATCH", base, "/api/v1/mappings/" + urlEncode(id), token, b, cb);
    }

    public static void deleteMapping(String base, String token, String id, Cb cb) {
        call("DELETE", base, "/api/v1/mappings/" + urlEncode(id), token, null, cb);
    }

    /** Tunnel port ranges + per-device rdpPort + per-mapping tunnelPort + backend SSH templates. */
    public static void accountTunnel(String base, String token, Cb cb) {
        call("GET", base, "/api/v1/account/tunnel", token, null, cb);
    }

    /** Software update manifest (no auth required): GET /api/v1/update/latest?platform=windows&version=... */
    public static void latestUpdate(String base, String currentVersion, Cb cb) {
        call("GET", base, "/api/v1/update/latest?platform=windows&version=" + urlEncode(currentVersion == null ? "" : currentVersion), null, null, cb);
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    private static void call(String method, String baseInput, String path, String token, JsonObject body, Cb cb) {
        final String base = Theme.normalizeBase(baseInput);
        if (base == null) {
            if (cb != null) cb.fail("网络配置无效，请检查配置文件");
            return;
        }
        Thread t = new Thread(() -> {
            try {
                URI uri = URI.create(base + path);
                HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .header("User-Agent", "YanYuRemote-Desktop/" + Theme.VERSION);
                if (token != null && !token.isEmpty()) rb.header("Authorization", "Bearer " + token);
                if ("GET".equals(method)) {
                    rb.GET();
                } else if ("DELETE".equals(method)) {
                    rb.DELETE();
                } else {
                    rb.header("Content-Type", "application/json; charset=utf-8");
                    String json = body == null ? "{}" : body.toString();
                    if ("PATCH".equals(method)) rb.method("PATCH", HttpRequest.BodyPublishers.ofString(json));
                    else rb.POST(HttpRequest.BodyPublishers.ofString(json));
                }
                HttpResponse<String> resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                JsonObject obj = null;
                String raw = resp.body();
                if (raw != null && !raw.trim().isEmpty()) {
                    try {
                        com.google.gson.JsonElement el = JsonParser.parseString(raw);
                        if (el.isJsonObject()) obj = el.getAsJsonObject();
                    } catch (Exception ignore) { }
                }
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    if (cb != null) cb.ok(obj == null ? new JsonObject() : obj);
                } else {
                    String msg = null;
                    if (obj != null && obj.has("message") && !obj.get("message").isJsonNull()) {
                        msg = obj.get("message").getAsString();
                    }
                    if (msg == null || msg.trim().isEmpty()) {
                        if (obj != null && obj.has("error") && !obj.get("error").isJsonNull()) {
                            String code = obj.get("error").getAsString();
                            msg = codeText(code);
                        }
                    }
                    if (msg == null || msg.trim().isEmpty()) msg = "服务返回错误（HTTP " + resp.statusCode() + "）";
                    if (cb != null) cb.fail(msg);
                }
            } catch (Throwable e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                if (cb != null) cb.fail(friendly(e));
            }
        }, "yanyu-api");
        t.setDaemon(true);
        t.start();
    }

    private static String codeText(String code) {
        switch (code == null ? "" : code) {
            case "invalid_credentials": return "账号或密码错误";
            case "username_taken": return "该用户名已被注册";
            case "invalid_username": return "用户名格式不正确（3-20 位小写字母、数字或下划线）";
            case "invalid_password": return "密码长度需为 8-64 位";
            case "invalid_email": return "邮箱格式不正确";
            case "unauthorized": return "登录已过期，请重新登录";
            case "mapping_limit": return "映射数量已达上限";
            case "alias_taken": return "该别名已被占用";
            case "invalid_alias": return "别名格式不正确（2-32 位小写字母、数字、- 或 _）";
            case "invalid_target_port": return "本机端口需为 1-65535";
            case "invalid_target_host": return "仅支持映射本机地址 127.0.0.1";
            case "invalid_protocol": return "协议仅支持 http 或 ws";
            case "not_found": return "记录不存在";
            default: return null;
        }
    }

    private static String friendly(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        if (root instanceof HttpTimeoutException) return "连接超时，请检查网络后重试";
        if (root instanceof UnknownHostException) return "连接失败，请检查网络后重试";
        if (root instanceof ConnectException) return "连接失败，服务暂不可达，请稍后重试";
        if (root instanceof SSLException) return "安全连接失败，请检查网络后重试";
        if (root instanceof IOException) return "连接失败，请检查网络后重试";
        String m = root.getMessage();
        if (m == null || m.trim().isEmpty()) m = e.getClass().getSimpleName();
        return "请求失败：" + m;
    }
}
