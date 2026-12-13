package com.mihir.tvhome;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Minimal OpenAI-compatible chat client for the "Ask AI" pill.
 *
 * The credentials never live in the repository or in the APK: they are read from a JSON file in the
 * app's own external folder (/sdcard/Android/data/com.mihir.tvhome/files/ai.json), which only adb or
 * the app itself can write:
 *
 *   {"endpoint":"https://api.deepseek.com/v1/chat/completions",
 *    "model":"deepseek-chat", "key":"sk-...",
 *    "system":"Respostas curtas, em português do Brasil."}
 *
 * Any provider that speaks /chat/completions works (OpenAI, DeepSeek, Groq, OpenRouter, Ollama with
 * the OpenAI shim, LM Studio...). Without the file the pill explains how to set it up.
 */
final class AiClient {

    static final class Config {
        String endpoint = "";
        String model = "";
        String key = "";
        String system = "Responda em português do Brasil, em no máximo três frases curtas.";

        boolean usable() {
            return !endpoint.isEmpty() && !key.isEmpty();
        }

        String missing() {
            if (endpoint.isEmpty()) return "Falta ai.json com endpoint, model e key.";
            return "Falta a key em ai.json.";
        }
    }

    private AiClient() { }

    /** Reads /sdcard/Android/data/&lt;pkg&gt;/files/ai.json; falls back to the config.xml defaults. */
    static Config load(Context ctx) {
        Config c = new Config();
        c.endpoint = ctx.getString(R.string.ai_endpoint).trim();
        c.model = ctx.getString(R.string.ai_model).trim();
        File f = new File(ctx.getExternalFilesDir(null), "ai.json");
        if (!f.isFile()) return c;
        try (InputStream in = new FileInputStream(f)) {
            JSONObject o = new JSONObject(readAll(in));
            c.endpoint = o.optString("endpoint", c.endpoint).trim();
            c.model = o.optString("model", c.model).trim();
            c.key = o.optString("key", c.key).trim();
            c.system = o.optString("system", c.system).trim();
        } catch (Exception ignored) { }
        return c;
    }

    /** Blocking call: never run this on the UI thread. */
    static String ask(Config c, String question) {
        if (!c.usable()) return "error: " + c.missing();
        HttpURLConnection conn = null;
        try {
            JSONObject body = new JSONObject();
            body.put("model", c.model);
            body.put("temperature", 0.3);
            body.put("max_tokens", 400);
            JSONArray messages = new JSONArray();
            if (!c.system.isEmpty()) {
                messages.put(new JSONObject().put("role", "system").put("content", c.system));
            }
            messages.put(new JSONObject().put("role", "user").put("content", question));
            body.put("messages", messages);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(c.endpoint).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(45000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + c.key);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = in == null ? "" : readAll(in);
            if (code >= 400) {
                return "error: HTTP " + code + " " + shortJson(text);
            }
            JSONObject reply = new JSONObject(text);
            JSONArray choices = reply.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return "error: resposta sem choices";
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            String content = msg == null ? null : msg.optString("content", null);
            if (content == null || content.trim().isEmpty()) return "error: resposta vazia";
            return content.trim();
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String shortJson(String text) {
        String t = text == null ? "" : text.replace('\n', ' ').trim();
        return t.length() > 180 ? t.substring(0, 180) + "…" : t;
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        return sb.toString();
    }
}
