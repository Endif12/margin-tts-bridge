package com.endif.marginbridge;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Google Cloud Text-to-Speech REST (v1 text:synthesize, API key auth). */
final class GoogleTts {
    private GoogleTts() {}

    static final class HttpError extends IOException {
        final int code;
        final long retryAfterMs;

        HttpError(int code, String message, long retryAfterMs) {
            super(message);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }
    }

    static byte[] synthesize(String text, String key, String voice) throws Exception {
        if (key == null || key.trim().isEmpty()) throw new IOException("没有 Google API Key");
        if (text == null || text.trim().isEmpty()) return new byte[0];
        String v = (voice == null || voice.trim().isEmpty())
                ? "cmn-CN-Chirp3-HD-Aoede" : voice.trim();
        JSONObject payload = new JSONObject()
                .put("input", new JSONObject().put("text", text))
                .put("voice", new JSONObject().put("languageCode", "cmn-CN").put("name", v))
                .put("audioConfig", new JSONObject().put("audioEncoding", "MP3"));
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://texttospeech.googleapis.com/v1/text:synthesize?key="
                        + URLEncoder.encode(key.trim(), "UTF-8")).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("User-Agent", "margin-tts-bridge");
        c.setFixedLengthStreamingMode(body.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body);
        }
        int code = c.getResponseCode();
        if (code != 200) {
            long retryAfter = 0;
            try {
                String ra = c.getHeaderField("Retry-After");
                if (ra != null && !ra.trim().isEmpty()) {
                    retryAfter = (long) (Double.parseDouble(ra.trim()) * 1000);
                }
            } catch (Exception ignored) {
            }
            String msg = "";
            try (InputStream es = c.getErrorStream()) {
                if (es != null) msg = new String(readAll(es), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
            if (msg.length() > 200) msg = msg.substring(0, 200);
            throw new HttpError(code, "Google HTTP " + code + (msg.isEmpty() ? "" : "：" + msg), retryAfter);
        }
        String raw;
        try (InputStream is = c.getInputStream()) {
            raw = new String(readAll(is), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
        JSONObject o = new JSONObject(raw);
        String b64 = o.optString("audioContent", "");
        if (b64.isEmpty()) throw new IOException("Google 没有返回音频");
        return Base64.getDecoder().decode(b64);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
