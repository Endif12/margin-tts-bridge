package com.endif.marginbridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loopback-only HTTP bridge. Binds 127.0.0.1 explicitly, requires a bearer
 * token on everything except /health, and answers CORS for Obsidian's
 * http://localhost origin (requestUrl bypasses it anyway).
 */
final class HttpBridge {
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private static final int MAX_HEAD = 16 * 1024;

    interface Routes {
        String healthJson();

        String stateJson();

        String play(String body) throws Exception;

        String control(String body) throws Exception;
    }

    private final int port;
    private final String token;
    private final Routes routes;
    private ServerSocket socket;
    private Thread thread;
    private final ExecutorService workers = Executors.newCachedThreadPool();

    HttpBridge(int port, String token, Routes routes) {
        this.port = port;
        this.token = token;
        this.routes = routes;
    }

    synchronized void start() {
        if (thread != null) return;
        thread = new Thread(() -> {
            try {
                socket = new ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"));
                while (!socket.isClosed()) {
                    Socket s = socket.accept();
                    workers.submit(() -> handle(s));
                }
            } catch (IOException ignored) {
                // Port busy or service stopped: the UI status stays "not running".
            }
        }, "bridge-http");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void stop() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        socket = null;
        thread = null;
    }

    boolean isRunning() {
        return thread != null && socket != null && !socket.isClosed();
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(10000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            String requestLine = readLine(in, MAX_HEAD);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            Map<String, String> headers = new HashMap<>();
            int headBytes = 0;
            String line;
            while ((line = readLine(in, MAX_HEAD)) != null && !line.isEmpty()) {
                headBytes += line.length();
                if (headBytes > MAX_HEAD) return;
                int colon = line.indexOf(':');
                if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }

            if ("OPTIONS".equals(method)) {
                write(out, 204, "text/plain", new byte[0]);
                return;
            }

            if ("GET".equals(method) && "/health".equals(path)) {
                write(out, 200, "application/json", utf8(routes.healthJson()));
                return;
            }

            if (!authorized(headers)) {
                write(out, 401, "application/json", utf8("{\"error\":\"unauthorized\"}"));
                return;
            }

            if ("GET".equals(method) && "/state".equals(path)) {
                write(out, 200, "application/json", utf8(routes.stateJson()));
                return;
            }

            String body = "";
            String len = headers.get("content-length");
            if (len != null) {
                int n;
                try {
                    n = Integer.parseInt(len);
                } catch (NumberFormatException e) {
                    n = 0;
                }
                if (n > MAX_BODY) {
                    write(out, 413, "application/json", utf8("{\"error\":\"请求体过大\"}"));
                    return;
                }
                body = new String(readN(in, n), StandardCharsets.UTF_8);
            }

            if ("POST".equals(method) && "/play".equals(path)) {
                try {
                    write(out, 200, "application/json", utf8(routes.play(body)));
                } catch (Exception e) {
                    write(out, 400, "application/json", utf8("{\"error\":" + json(String.valueOf(e.getMessage())) + "}"));
                }
                return;
            }

            if ("POST".equals(method) && "/control".equals(path)) {
                try {
                    write(out, 200, "application/json", utf8(routes.control(body)));
                } catch (Exception e) {
                    write(out, 400, "application/json", utf8("{\"error\":" + json(String.valueOf(e.getMessage())) + "}"));
                }
                return;
            }

            write(out, 404, "application/json", utf8("{\"error\":\"not found\"}"));
        } catch (Exception ignored) {
            // A dead connection must never take the bridge down.
        }
    }

    private boolean authorized(Map<String, String> headers) {
        String auth = headers.get("authorization");
        return auth != null && auth.equals("Bearer " + token);
    }

    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') out.write(c);
            if (out.size() > max) break;
        }
        if (c == -1 && out.size() == 0) return null;
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int left = n;
        while (left > 0) {
            int r = in.read(buf, 0, Math.min(buf.length, left));
            if (r <= 0) break;
            out.write(buf, 0, r);
            left -= r;
        }
        return out.toByteArray();
    }

    private static void write(OutputStream out, int status, String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: " + type + "; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: http://localhost\r\n"
                + "Access-Control-Allow-Headers: Authorization, Content-Type\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            default: return "OK";
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String json(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
