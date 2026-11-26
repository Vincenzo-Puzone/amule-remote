package it.vincenzo.amuleremote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal blocking client for the eMule-Qt REST API (/api/v1). Every call carries the fixed
 * API key in X-Api-Key: there is no login or session. Call off the UI thread.
 */
public class Api {

    public static class ApiException extends Exception {
        public final int status;
        public final String code;
        ApiException(int status, String code, String message) {
            super(message == null || message.isEmpty() ? (code == null || code.isEmpty() ? "HTTP " + status : code) : message);
            this.status = status;
            this.code = code == null ? "" : code;
        }
    }

    /** Default port of the eMule-Qt web server. */
    static final int DEFAULT_PORT = 4711;
    /** Largest page the API hands out. */
    private static final int PAGE = 1000;

    private volatile String base = "";      // e.g. http://192.168.1.46:4711
    private volatile String key = "";

    public void configure(String baseUrl, String apiKey) {
        this.base = normalize(baseUrl);
        this.key = apiKey == null ? "" : apiKey.trim();
    }

    public String getBase() { return base; }

    public static String normalize(String url) {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) return u;
        String low = u.toLowerCase(java.util.Locale.ROOT);
        if (!low.startsWith("http://") && !low.startsWith("https://")) {
            String host = u.split("[/:]")[0].toLowerCase(java.util.Locale.ROOT);
            // Tailscale Serve / Funnel names are HTTPS on 443.
            u = (host.endsWith(".ts.net") ? "https://" : "http://") + u;
        }
        boolean https = u.toLowerCase(java.util.Locale.ROOT).startsWith("https://");
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        String hostPart = u.substring(u.indexOf("://") + 3);
        int slash = hostPart.indexOf('/');
        String hostOnly = slash >= 0 ? hostPart.substring(0, slash) : hostPart;
        boolean hasPort = hostOnly.startsWith("[") ? hostOnly.contains("]:") : hostOnly.contains(":");
        if (!hasPort && !https) {
            String rest = slash >= 0 ? hostPart.substring(slash) : "";
            u = u.substring(0, u.indexOf("://") + 3) + hostOnly + ":" + DEFAULT_PORT + rest;
        }
        return u;
    }

    /**
     * Address typed without http:// or https:// -> the URLs worth trying, most likely first.
     * Domain names are usually behind an HTTPS reverse proxy on 443; IPs and LAN names
     * usually reach eMule-Qt directly on 4711.
     */
    public static java.util.List<String> candidates(String input) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String u = input == null ? "" : input.trim();
        String low = u.toLowerCase(java.util.Locale.ROOT);
        if (low.startsWith("http://") || low.startsWith("https://")) { out.add(normalize(u)); return out; }
        String hostPort = u.split("/", 2)[0];
        String rest = u.substring(hostPort.length());
        while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        String host = hostPort, port = null;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && !hostPort.endsWith("]") && hostPort.indexOf(':') == colon) {
            host = hostPort.substring(0, colon);
            port = hostPort.substring(colon + 1);
        }
        if ("443".equals(port)) { out.add("https://" + host + rest); return out; }
        if (port != null) { out.add("http://" + hostPort + rest); out.add("https://" + hostPort + rest); return out; }
        String h = host.toLowerCase(java.util.Locale.ROOT);
        boolean local = h.matches("[0-9.]+") || h.startsWith("[") || !h.contains(".")
                || h.endsWith(".lan") || h.endsWith(".local") || h.endsWith(".home") || h.endsWith(".internal");
        String https = "https://" + host + rest, http = "http://" + host + ":" + DEFAULT_PORT + rest;
        if (local) { out.add(http); out.add(https); } else { out.add(https); out.add(http); }
        return out;
    }

    /** Tries each candidate URL; keeps the first one where eMule-Qt answers and accepts the key. */
    public JSONObject connectAny(String input, String apiKey) throws Exception {
        Exception last = null;
        for (String url : candidates(input)) {
            configure(url, apiKey);
            try {
                return check();
            } catch (ApiException e) {
                // eMule-Qt itself answered (wrong key…): this is the right server.
                if (e.status == 401 || e.status == 403) throw e;
                last = e;
            } catch (IOException e) {
                last = e;
            }
            android.util.Log.d("AmuleApi", "candidate " + url + " failed: " + last);
        }
        throw last != null ? last : new ApiException(0, "not_configured", "Indirizzo non valido");
    }

    /** One authenticated call that proves both the address and the key are right. */
    public JSONObject check() throws IOException, ApiException, JSONException {
        return get("app");
    }

    /** Opens a long-lived GET (Server-Sent Events). Caller reads and disconnects. */
    public HttpURLConnection openStream(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/v1/" + path).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(60000); // the server sends a comment line every 15 s; silence = dead link
        c.setRequestProperty("Accept", "text/event-stream");
        c.setRequestProperty("X-Api-Key", key);
        return c;
    }

    public JSONObject get(String path) throws IOException, ApiException, JSONException { return raw("GET", path, null); }
    public JSONObject post(String path, JSONObject body) throws IOException, ApiException, JSONException { return raw("POST", path, body); }
    public JSONObject patch(String path, JSONObject body) throws IOException, ApiException, JSONException { return raw("PATCH", path, body); }
    public JSONObject delete(String path, JSONObject body) throws IOException, ApiException, JSONException { return raw("DELETE", path, body); }

    /** Reads every page of a {items,total,offset,limit} list. Extra query may be "" or "a=b&c=d". */
    public JSONArray listAll(String path, String query) throws IOException, ApiException, JSONException {
        JSONArray all = new JSONArray();
        String sep = path.contains("?") ? "&" : "?";
        for (int offset = 0; ; offset += PAGE) {
            JSONObject r = get(path + sep + "limit=" + PAGE + "&offset=" + offset + (query == null || query.isEmpty() ? "" : "&" + query));
            JSONArray items = r.optJSONArray("items");
            if (items == null) break;
            for (int i = 0; i < items.length(); i++) all.put(items.get(i));
            if (items.length() < PAGE || all.length() >= r.optInt("total", 0)) break;
        }
        return all;
    }

    /** Escapes one path segment (server addresses may be IPv6 or host names). */
    public static String seg(String s) {
        try { return URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Exception e) { return s; }
    }

    private JSONObject raw(String method, String path, JSONObject body) throws IOException, ApiException, JSONException {
        if (base.isEmpty()) throw new ApiException(0, "not_configured", "Server non configurato");
        URL url = new URL(base + "/api/v1/" + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        setMethod(c, method);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("X-Api-Key", key);
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = c.getOutputStream()) { os.write(bytes); }
            }
            int status = c.getResponseCode();
            InputStream is = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = is == null ? "" : readAll(is);
            JSONObject payload = null;
            if (!text.isEmpty()) {
                try { payload = new JSONObject(text); } catch (JSONException ignored) { }
            }
            android.util.Log.d("AmuleApi", method + " " + path + " -> " + status + " "
                    + (text.length() > 300 ? text.substring(0, 300) + "…" : text));
            if (status >= 400) {
                String msg = "";
                JSONObject err = payload == null ? null : payload.optJSONObject("error");
                if (err != null) msg = err.optString("message");
                String code = status == 401 ? "invalid_key" : status == 429 ? "rate_limited" : "";
                throw new ApiException(status, code, msg);
            }
            return payload == null ? new JSONObject() : payload;
        } catch (IOException e) {
            android.util.Log.w("AmuleApi", method + " " + path + " failed: " + e);
            throw e;
        } finally {
            c.disconnect();
        }
    }

    /** HttpURLConnection may reject PATCH; fall back to setting the field directly. */
    private static void setMethod(HttpURLConnection c, String method) throws IOException {
        try {
            c.setRequestMethod(method);
        } catch (java.net.ProtocolException e) {
            try {
                Field f = HttpURLConnection.class.getDeclaredField("method");
                f.setAccessible(true);
                f.set(c, method);
            } catch (Exception ex) {
                throw e;
            }
        }
    }

    private static String readAll(InputStream is) throws IOException {
        try (InputStream in = is) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
