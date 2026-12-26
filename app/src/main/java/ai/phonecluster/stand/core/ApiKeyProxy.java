package ai.phonecluster.stand.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Loopback guard for llama-server.
 *
 * llama-server is started with a random {@code --api-key} and keeps listening
 * on 127.0.0.1:8080. Other apps on the phone share loopback, so the port is
 * not private. The WebView cannot add an Authorization header to the bundled
 * UI assets or to fetch()/WebSocket calls, therefore it talks to this proxy on
 * another loopback port:
 *
 *   WebView --(pc_auth cookie)--> ApiKeyProxy --(Authorization: Bearer key)--> llama-server
 *
 * The proxy injects the key into every upstream request. Requests without
 * the per-session cookie (or X-PC-Auth header / pc_auth query on first load)
 * get 403 and never reach llama-server. Non-upgrade requests are forwarded
 * with Connection: close so that every request goes through header injection.
 */
public final class ApiKeyProxy {
  public interface Listener {
    void onLog(String line);
  }

  public static final String AUTH_COOKIE = "pc_auth";
  public static final String AUTH_HEADER = "X-PC-Auth";
  public static final String AUTH_QUERY = "pc_auth";

  private final String upstreamHost;
  private final int upstreamPort;
  private final String apiKey;
  private final String sessionSecret;
  private final Listener listener;
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

  private volatile boolean running;
  private ServerSocket serverSocket;
  private Thread acceptThread;

  public ApiKeyProxy(String upstreamHost, int upstreamPort, String apiKey, String sessionSecret, Listener listener) {
    if (apiKey == null || apiKey.isEmpty()) throw new IllegalArgumentException("apiKey is required");
    if (sessionSecret == null || sessionSecret.isEmpty()) throw new IllegalArgumentException("sessionSecret is required");
    this.upstreamHost = upstreamHost;
    this.upstreamPort = upstreamPort;
    this.apiKey = apiKey;
    this.sessionSecret = sessionSecret;
    this.listener = listener == null ? line -> { } : listener;
  }

  public static String newSecret(int bytes) {
    byte[] raw = new byte[bytes];
    new SecureRandom().nextBytes(raw);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
  }

  public synchronized void start() throws IOException {
    if (running) return;
    ServerSocket ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
    serverSocket = ss;
    running = true;
    acceptThread = new Thread(this::acceptLoop, "pc-api-key-proxy");
    acceptThread.setDaemon(true);
    acceptThread.start();
  }

  public int port() {
    ServerSocket ss = serverSocket;
    return ss == null ? -1 : ss.getLocalPort();
  }

  /** URL to load in the WebView: sets the per-session cookie and redirects to "/". */
  public String webViewUrl() {
    return "http://127.0.0.1:" + port() + "/?" + AUTH_QUERY + "=" + sessionSecret;
  }

  /** API base for native code (bench) that talks to llama-server directly. */
  public String upstreamBaseUrl() {
    return "http://" + upstreamHost + ":" + upstreamPort;
  }

  public String apiKey() {
    return apiKey;
  }

  public synchronized void stop() {
    running = false;
    try {
      if (serverSocket != null) serverSocket.close();
    } catch (IOException ignored) {
    }
    for (Socket s : sockets) Pipe.closeQuietly(s);
    sockets.clear();
  }

  private void acceptLoop() {
    while (running) {
      final Socket client;
      try {
        client = serverSocket.accept();
      } catch (IOException e) {
        break;
      }
      sockets.add(client);
      Thread t = new Thread(() -> handle(client), "pc-api-key-proxy-conn");
      t.setDaemon(true);
      t.start();
    }
  }

  private void handle(Socket client) {
    Socket up = null;
    try {
      if (!client.getInetAddress().isLoopbackAddress()) return;
      client.setTcpNoDelay(true);
      client.setSoTimeout(15000);
      BufferedInputStream cin = new BufferedInputStream(client.getInputStream(), 16 * 1024);
      byte[] headerBytes = readHeaders(cin, 32 * 1024);
      if (headerBytes == null) {
        respond(client, 400, "Bad Request");
        return;
      }
      String text = new String(headerBytes, StandardCharsets.ISO_8859_1);
      String[] lines = text.split("\r\n");
      if (lines.length == 0) {
        respond(client, 400, "Bad Request");
        return;
      }
      String[] reqLine = lines[0].split(" ");
      if (reqLine.length != 3) {
        respond(client, 400, "Bad Request");
        return;
      }
      String method = reqLine[0];
      String target = reqLine[1];
      String version = reqLine[2];
      if (!target.startsWith("/") || target.indexOf('\r') >= 0 || target.indexOf('\n') >= 0
          || !version.startsWith("HTTP/1.")) {
        respond(client, 400, "Bad Request");
        return;
      }
      List<String[]> headers = new ArrayList<>();
      for (int i = 1; i < lines.length; i++) {
        String line = lines[i];
        if (line.isEmpty()) continue;
        int colon = line.indexOf(':');
        if (colon <= 0) continue;
        headers.add(new String[]{line.substring(0, colon).trim(), line.substring(colon + 1).trim()});
      }

      boolean cookieOk = cookieMatches(headerValue(headers, "Cookie"));
      boolean queryOk = queryMatches(target);
      boolean headerOk = constantTimeEquals(headerValue(headers, AUTH_HEADER));
      if (!cookieOk && !queryOk && !headerOk) {
        listener.onLog("api proxy: 403 for " + method + " " + pathOnly(target));
        respond(client, 403, "Forbidden");
        return;
      }
      if (queryOk && !cookieOk) {
        // Trade the URL secret for an HttpOnly cookie and strip it from the URL.
        String location = stripAuthQuery(target);
        String resp = "HTTP/1.1 302 Found\r\n"
            + "Location: " + location + "\r\n"
            + "Set-Cookie: " + AUTH_COOKIE + "=" + sessionSecret + "; Path=/; HttpOnly; SameSite=Strict\r\n"
            + "Cache-Control: no-store\r\n"
            + "Content-Length: 0\r\n"
            + "Connection: close\r\n\r\n";
        OutputStream out = client.getOutputStream();
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return;
      }

      String upgrade = headerValue(headers, "Upgrade");
      boolean websocket = upgrade != null && "websocket".equalsIgnoreCase(upgrade.trim());

      up = new Socket();
      up.setTcpNoDelay(true);
      up.connect(new InetSocketAddress(upstreamHost, upstreamPort), 5000);
      sockets.add(up);

      StringBuilder req = new StringBuilder();
      req.append(method).append(' ').append(target).append(' ').append(version).append("\r\n");
      for (String[] h : headers) {
        String lower = h[0].toLowerCase(Locale.US);
        if ("authorization".equals(lower) || "x-pc-auth".equals(lower)
            || "connection".equals(lower) || "keep-alive".equals(lower)
            || "proxy-connection".equals(lower)) {
          continue;
        }
        if (!websocket && ("upgrade".equals(lower) || lower.startsWith("sec-websocket-"))) {
          continue;
        }
        req.append(h[0]).append(": ").append(h[1]).append("\r\n");
      }
      req.append(websocket ? "Connection: Upgrade\r\n" : "Connection: close\r\n");
      req.append("Authorization: Bearer ").append(apiKey).append("\r\n\r\n");
      OutputStream upOut = up.getOutputStream();
      upOut.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
      upOut.flush();

      client.setSoTimeout(0);
      final Socket upstream = up;
      listener.onLog("api proxy: " + method + " " + pathOnly(target) + (websocket ? " (websocket)" : "") + " -> upstream");
      Pipe.relayStreams(cin, client.getOutputStream(), upstream.getInputStream(), upOut,
          () -> Pipe.closeQuietly(client), () -> Pipe.closeQuietly(upstream), "pc-apiproxy");
      listener.onLog("api proxy: relay finished for " + pathOnly(target));
    } catch (Exception e) {
      listener.onLog("api proxy: " + brief(e));
    } finally {
      sockets.remove(client);
      if (up != null) sockets.remove(up);
      Pipe.closeQuietly(client);
      Pipe.closeQuietly(up);
    }
  }

  /** Reads up to and including CRLFCRLF; returns null on EOF or oversized header. */
  private static byte[] readHeaders(InputStream in, int max) throws IOException {
    final byte[] end = {'\r', '\n', '\r', '\n'};
    ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
    int matched = 0;
    while (buf.size() < max) {
      int b = in.read();
      if (b < 0) return null;
      buf.write(b);
      if (b == end[matched]) {
        matched++;
      } else {
        matched = (b == '\r') ? 1 : 0;
      }
      if (matched == end.length) return buf.toByteArray();
    }
    return null;
  }

  private static String headerValue(List<String[]> headers, String name) {
    for (String[] h : headers) {
      if (h[0].equalsIgnoreCase(name)) return h[1];
    }
    return null;
  }

  private boolean constantTimeEquals(String value) {
    if (value == null) return false;
    return MessageDigest.isEqual(value.getBytes(StandardCharsets.UTF_8),
        sessionSecret.getBytes(StandardCharsets.UTF_8));
  }

  private boolean cookieMatches(String cookieHeader) {
    if (cookieHeader == null) return false;
    for (String part : cookieHeader.split(";")) {
      String p = part.trim();
      int eq = p.indexOf('=');
      if (eq <= 0) continue;
      if (AUTH_COOKIE.equals(p.substring(0, eq).trim()) && constantTimeEquals(p.substring(eq + 1).trim())) {
        return true;
      }
    }
    return false;
  }

  private boolean queryMatches(String target) {
    String query = queryOf(target);
    if (query == null) return false;
    for (String part : query.split("&")) {
      int eq = part.indexOf('=');
      if (eq > 0 && AUTH_QUERY.equals(part.substring(0, eq)) && constantTimeEquals(part.substring(eq + 1))) {
        return true;
      }
    }
    return false;
  }

  private static String queryOf(String target) {
    int q = target.indexOf('?');
    if (q < 0 || q == target.length() - 1) return null;
    int hash = target.indexOf('#', q);
    return hash < 0 ? target.substring(q + 1) : target.substring(q + 1, hash);
  }

  private static String pathOnly(String target) {
    int q = target.indexOf('?');
    int hash = target.indexOf('#');
    int end = target.length();
    if (q >= 0) end = Math.min(end, q);
    if (hash >= 0) end = Math.min(end, hash);
    return target.substring(0, end);
  }

  private static String stripAuthQuery(String target) {
    int q = target.indexOf('?');
    if (q < 0) return pathOnly(target);
    String path = target.substring(0, q);
    if (path.isEmpty()) path = "/";
    String query = target.substring(q + 1);
    StringBuilder keep = new StringBuilder();
    for (String part : query.split("&")) {
      if (part.isEmpty()) continue;
      int eq = part.indexOf('=');
      if (eq > 0 && AUTH_QUERY.equals(part.substring(0, eq))) continue;
      if (keep.length() > 0) keep.append('&');
      keep.append(part);
    }
    return keep.length() == 0 ? path : path + "?" + keep;
  }

  private static void respond(Socket client, int code, String reason) throws IOException {
    String resp = "HTTP/1.1 " + code + " " + reason + "\r\n"
        + "Content-Length: 0\r\n"
        + "Cache-Control: no-store\r\n"
        + "Connection: close\r\n\r\n";
    OutputStream out = client.getOutputStream();
    out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
  }

  private static String brief(Exception e) {
    String m = e.getMessage();
    return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
  }
}
