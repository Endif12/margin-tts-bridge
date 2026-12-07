package com.endif.marginbridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Azure Speech REST (same endpoint/format the Obsidian plugin uses). */
final class AzureTts {
    private AzureTts() {}

    // Carries the status so the service can decide whether to retry: 429 is
    // Azure throttling (free tier: 20 requests/minute) and clears up after a
    // short wait, while 401/403 mean the key or region is wrong.
    static final class HttpError extends IOException {
        final int code;
        final long retryAfterMs;

        HttpError(int code, String message, long retryAfterMs) {
            super(message);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }
    }

    static byte[] synthesize(String text, String key, String region, String voice) throws IOException {
        if (key == null || key.trim().isEmpty()) throw new IOException("没有 Azure Key");
        if (text == null || text.trim().isEmpty()) return new byte[0];
        String v = (voice == null || voice.trim().isEmpty()) ? "zh-CN-XiaoxiaoNeural" : voice.trim();
        String ssml = "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" xml:lang=\"zh-CN\">"
                + "<voice name=\"" + escape(v) + "\">" + escape(text) + "</voice></speak>";
        String host = (region == null || region.trim().isEmpty()) ? "eastasia" : region.trim();
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://" + host + ".tts.speech.microsoft.com/cognitiveservices/v1").openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Ocp-Apim-Subscription-Key", key.trim());
        c.setRequestProperty("Content-Type", "application/ssml+xml");
        c.setRequestProperty("X-Microsoft-OutputFormat", "audio-24khz-48kbitrate-mono-mp3");
        c.setRequestProperty("User-Agent", "margin-tts-bridge");
        byte[] body = ssml.getBytes(StandardCharsets.UTF_8);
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
            throw new HttpError(code, "Azure HTTP " + code + (msg.isEmpty() ? "" : "：" + msg), retryAfter);
        }
        try (InputStream is = c.getInputStream()) {
            return readAll(is);
        } finally {
            c.disconnect();
        }
    }

    static String escape(String s) {
        return String.valueOf(s).replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
