package com.mihir.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Minimal MCP server over HTTP (JSON-RPC 2.0), bound to the LAN.
 *
 * Protocol: POST /mcp with Authorization: Bearer &lt;token&gt;. The token is handed out once by
 * POST /pair {"code":"123456"}, where the code is shown on the TV when the server is enabled and
 * expires after five minutes. Everything is off until the owner long-presses the Settings pill.
 *
 * Tools are limited to what the launcher can do itself: status, app list, launch, media transport,
 * volume, input switching and an on-screen message. No shell, no arbitrary intents.
 */
public final class McpServer {

    public interface Host {
        String statusJson();
        String appsJson();
        String screenJson();
        boolean launch(String pkg);
        boolean media(String action);
        boolean volume(String action, int value);
        boolean input(String name);
        boolean click(String query);
        boolean global(String action);
        boolean type(String text);
        boolean openUri(String uri);
        String profilesStatus();
        String traktStatus();
        String traktLogin();
        boolean traktLogout();
        void message(String text);
    }

    private final Object lock = new Object();
    private ServerSocket server;
    private Thread thread;
    private volatile boolean running;
    private String token;
    private String code;
    private long codeUntil;
    private Host host;

    public synchronized boolean isRunning() {
        return running;
    }

    public synchronized void start(int port, String token, String code, Host host) throws IOException {
        stop();
        this.token = token;
        this.code = code;
        this.codeUntil = System.currentTimeMillis() + 5 * 60 * 1000L;
        this.host = host;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new java.net.InetSocketAddress(port));
        running = true;
        thread = new Thread(() -> {
            while (running) {
                try {
                    final Socket s = server.accept();
                    new Thread(() -> handle(s), "mcp-conn").start();
                } catch (IOException e) {
                    break;
                }
            }
        }, "mcp-accept");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        server = null;
        if (thread != null) { thread.interrupt(); thread = null; }
    }

    // ---------------------------------------------------------------- http

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(8000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase();
            String path = parts[1];

            int length = 0;
            String auth = null;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int i = line.indexOf(':');
                if (i <= 0) continue;
                String h = line.substring(0, i).trim().toLowerCase();
                String v = line.substring(i + 1).trim();
                if ("content-length".equals(h)) {
                    try { length = Integer.parseInt(v); } catch (NumberFormatException ignored) { }
                } else if ("authorization".equals(h)) {
                    auth = v;
                }
            }
            byte[] body = new byte[Math.max(0, Math.min(length, 1 << 20))];
            int off = 0;
            while (off < body.length) {
                int r = in.read(body, off, body.length - off);
                if (r < 0) break;
                off += r;
            }
            String json = new String(body, 0, off, StandardCharsets.UTF_8);

            if ("GET".equals(method) && "/".equals(path)) {
                respond(out, 200, "{\"name\":\"tvhome\",\"mcp\":\"/mcp\"}");
                return;
            }
            if ("POST".equals(method) && "/pair".equals(path)) {
                respond(out, 200, pair(json));
                return;
            }
            if (!"POST".equals(method) || !"/mcp".equals(path)) {
                respond(out, 404, "{\"error\":\"not found\"}");
                return;
            }
            if (!authorized(auth)) {
                respond(out, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            String reply = rpc(json);
            if (reply == null) {
                respond(out, 202, "{}");
            } else {
                respond(out, 200, reply);
            }
        } catch (Exception ignored) {
        }
    }

    private boolean authorized(String auth) {
        if (auth == null || token == null) return false;
        String a = auth.trim();
        if (a.toLowerCase().startsWith("bearer ")) a = a.substring(7).trim();
        return token.equals(a);
    }

    private String pair(String body) {
        try {
            JSONObject req = new JSONObject(body);
            if (code != null && System.currentTimeMillis() < codeUntil
                    && code.equals(req.optString("code"))) {
                JSONObject ok = new JSONObject();
                ok.put("token", token);
                return ok.toString();
            }
        } catch (Exception ignored) { }
        return "{\"error\":\"invalid code\"}";
    }

    // ---------------------------------------------------------------- json-rpc

    private String rpc(String body) {
        try {
            JSONObject req = new JSONObject(body);
            boolean notification = !req.has("id");
            Object id = req.opt("id");
            String method = req.optString("method");

            if (notification) {
                // notifications/initialized and friends: nothing to answer.
                return null;
            }
            if ("initialize".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("protocolVersion", "2025-06-18");
                result.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                result.put("serverInfo", new JSONObject().put("name", "tvhome").put("version", "1.0"));
                return ok(id, result);
            }
            if ("ping".equals(method)) {
                return ok(id, new JSONObject());
            }
            if ("tools/list".equals(method)) {
                return ok(id, new JSONObject().put("tools", tools()));
            }
            if ("tools/call".equals(method)) {
                JSONObject params = req.optJSONObject("params");
                if (params == null) return error(id, -32602, "params required");
                String name = params.optString("name");
                JSONObject args = params.optJSONObject("arguments");
                String text = call(name, args == null ? new JSONObject() : args);
                JSONObject result = new JSONObject();
                JSONArray content = new JSONArray();
                content.put(new JSONObject().put("type", "text").put("text", text));
                result.put("content", content);
                result.put("isError", text.startsWith("error:"));
                return ok(id, result);
            }
            return error(id, -32601, "unknown method: " + method);
        } catch (Exception e) {
            return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"parse error\"}}";
        }
    }

    private JSONArray tools() {
        JSONArray list = new JSONArray();
        try {
            list.put(tool("get_status", "TV state: foreground app, what is playing, volume, time"));
            list.put(tool("list_apps", "Installed TV apps with package and label"));
            list.put(tool("launch_app", "Open an app", pkgSchema("package")));
            list.put(tool("media", "Transport control on the active session",
                    actionSchema("play|pause|next|previous")));
            list.put(tool("volume", "Change the TV volume",
                    actionSchema("up|down|mute|level").put("value", 50)));
            list.put(tool("set_input", "Switch to an input by label (hdmi1, av, live tv...)",
                    pkgSchema("name")));
            list.put(tool("show_message", "Show a short message on the TV", pkgSchema("text")));
            list.put(tool("read_screen", "Visible text/descriptions with bounds (needs accessibility)"));
            list.put(tool("click_text", "Click the clickable element whose text contains the query",
                    pkgSchema("text")));
            list.put(tool("global_action", "Global navigation",
                    actionSchemaArg("action", "back|home|recents|notifications")));
            list.put(tool("type_text", "Set the text of the focused input field", pkgSchema("text")));
            list.put(tool("open_uri", "Open a title by URI (https or an app link). "
                    + "file:, content:, intent: and javascript: are refused.",
                    pkgSchema("uri")));
            list.put(tool("profiles_status", "Launcher modes: active one, dock size, hidden apps, PIN"));
            list.put(tool("trakt_status", "Trakt: configured? linked? how many playback items"));
            list.put(tool("trakt_login", "Start the Trakt device-code pairing; returns the code "
                    + "and the URL the owner must visit"));
            list.put(tool("trakt_logout", "Forget the Trakt tokens on the TV"));
        } catch (Exception ignored) { }
        return list;
    }

    private JSONObject tool(String name, String description) {
        return tool(name, description, new JSONObject());
    }

    private JSONObject tool(String name, String description, JSONObject props) {
        try {
            JSONObject schema = new JSONObject();
            schema.put("type", "object");
            schema.put("properties", props);
            return new JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("inputSchema", schema);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private JSONObject pkgSchema(String prop) {
        try {
            JSONObject p = new JSONObject();
            p.put(prop, new JSONObject().put("type", "string"));
            return p;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private JSONObject actionSchema(String action) {
        return actionSchemaArg("action", action);
    }

    private JSONObject actionSchemaArg(String prop, String description) {
        try {
            JSONObject p = new JSONObject();
            p.put(prop, new JSONObject().put("type", "string").put("description", description));
            return p;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private String call(String name, JSONObject args) {
        try {
            switch (name) {
                case "get_status": return host.statusJson();
                case "list_apps": return host.appsJson();
                case "launch_app": {
                    String pkg = args.optString("package");
                    return host.launch(pkg) ? "ok" : "error: cannot launch " + pkg;
                }
                case "media": {
                    String a = args.optString("action");
                    return host.media(a) ? "ok" : "error: no active media session";
                }
                case "volume": {
                    String a = args.optString("action");
                    int v = args.optInt("value", 50);
                    return host.volume(a, v) ? "ok" : "error: cannot change volume";
                }
                case "set_input": {
                    String n = args.optString("name");
                    return host.input(n) ? "ok" : "error: input not found: " + n;
                }
                case "show_message": {
                    host.message(args.optString("text"));
                    return "ok";
                }
                case "read_screen":
                    return host.screenJson();
                case "click_text":
                    return host.click(args.optString("text")) ? "ok" : "error: not found";
                case "global_action":
                    return host.global(args.optString("action")) ? "ok" : "error: unknown action";
                case "type_text":
                    return host.type(args.optString("text")) ? "ok" : "error: no focused field";
                case "open_uri":
                    return host.openUri(args.optString("uri")) ? "ok" : "error: cannot open uri";
                case "profiles_status":
                    return host.profilesStatus();
                case "trakt_status":
                    return host.traktStatus();
                case "trakt_login":
                    return host.traktLogin();
                case "trakt_logout":
                    return host.traktLogout() ? "ok" : "error: cannot logout";
                default:
                    return "error: unknown tool " + name;
            }
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    private String ok(Object id, JSONObject result) {
        try {
            return new JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id == null ? JSONObject.NULL : id)
                    .put("result", result)
                    .toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private String error(Object id, int code, String message) {
        try {
            return new JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id == null ? JSONObject.NULL : id)
                    .put("error", new JSONObject().put("code", code).put("message", message))
                    .toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (c == -1 && buf.size() == 0) return null;
        return buf.toString("UTF-8");
    }

    private static void respond(OutputStream out, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + (status < 400 ? "OK" : "Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }
}
