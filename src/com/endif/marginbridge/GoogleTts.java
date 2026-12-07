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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Google Cloud Text-to-Speech REST (v1 text:synthesize, API key auth). */
final class GoogleTts {
    private GoogleTts() {}

    // Google rejects "sentences that are too long" with an opaque 400 long
    // before its documented 5,000-byte request limit. Keep each request well
    // under that and join the MP3 frames locally.
    private static final int MAX_CHUNK = 90;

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
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (String chunk : chunks(text)) {
            byte[] audio = synthesizeOne(chunk, key.trim(), v);
            int start = id3End(audio);
            all.write(audio, start, audio.length - start);
        }
        return all.toByteArray();
    }

    // Drop the ID3v2 header so concatenated chunks don't put metadata frames
    // in the middle of the stream.
    private static int id3End(byte[] b) {
        if (b == null || b.length < 10) return 0;
        if (b[0] != 'I' || b[1] != 'D' || b[2] != '3') return 0;
        int size = ((b[6] & 0x7f) << 21) | ((b[7] & 0x7f) << 14)
                | ((b[8] & 0x7f) << 7) | (b[9] & 0x7f);
        int end = 10 + size;
        return end > 0 && end <= b.length ? end : 0;
    }

    static List<String> chunks(String text) {
        List<String> out = new ArrayList<>();
        String s = String.valueOf(text);
        int start = 0;
        while (start < s.length()) {
            int end = Math.min(s.length(), start + MAX_CHUNK);
            if (end < s.length()) {
                int cut = -1;
                for (int i = end; i > start + 20; i--) {
                    char c = s.charAt(i - 1);
                    if (c == '。' || c == '！' || c == '？' || c == '；'
                            || c == '，' || c == '、' || c == '：'
                            || c == ' ' || c == '\n') {
                        cut = i;
                        break;
                    }
                }
                if (cut > start) end = cut;
            }
            String part = s.substring(start, end);
            if (!part.trim().isEmpty()) out.add(part);
            start = end;
        }
        return out;
    }

    private static byte[] synthesizeOne(String text, String key, String voice) throws Exception {
        JSONObject payload = new JSONObject()
                .put("input", new JSONObject().put("text", text))
                .put("voice", new JSONObject().put("languageCode", "cmn-CN").put("name", voice))
                .put("audioConfig", new JSONObject().put("audioEncoding", "MP3"));
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://texttospeech.googleapis.com/v1/text:synthesize?key="
                        + URLEncoder.encode(key, "UTF-8")).openConnection();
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
