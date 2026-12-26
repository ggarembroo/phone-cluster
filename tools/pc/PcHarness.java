import ai.phonecluster.stand.core.ApiKeyProxy;
import ai.phonecluster.stand.core.CertKit;
import ai.phonecluster.stand.core.PairCode;
import ai.phonecluster.stand.core.TlsTunnelClient;
import ai.phonecluster.stand.core.TlsTunnelServer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Desktop smoke test for the pure-Java transport core (no Android device
 * needed). Exercises PairCode, CertKit, TlsTunnelServer/Client and ApiKeyProxy
 * against fake ggml-rpc and llama-server endpoints.
 *
 * Usage: java -cp out PcHarness <workDir>
 */
public final class PcHarness {
  private static int passed = 0;
  private static final List<String> failures = new ArrayList<>();

  public static void main(String[] args) {
    try {
      run(args);
    } catch (Throwable t) {
      t.printStackTrace();
      System.out.println("ABORTED by " + t);
      System.exit(1);
    }
  }

  private static void run(String[] args) throws Exception {
    File work = new File(args.length > 0 ? args[0] : "build/pc");
    work.mkdirs();
    final char[] password = "pc-test-password".toCharArray();

    // ---------- 1. PairCode ----------
    String fp;
    String token;
    CertKit.Identity identity;
    File p12 = new File(work, "node-identity.p12");
    if (p12.exists()) p12.delete();
    identity = CertKit.loadOrCreateIdentity(p12, password);
    fp = identity.fingerprint;
    token = PairCode.newToken();
    check("identity fingerprint is 43 base64url chars", fp.length() == 43);
    check("pkcs12 file was created", p12.isFile() && p12.length() > 0);
    CertKit.Identity reloaded = CertKit.loadOrCreateIdentity(p12, password);
    check("identity is stable across reload", fp.equals(reloaded.fingerprint));
    try (FileOutputStream out = new FileOutputStream(new File(work, "cert.der"))) {
      out.write(identity.der);
    }
    String pem = "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(identity.der)
        + "\n-----END CERTIFICATE-----\n";
    Files.write(new File(work, "cert.pem").toPath(), pem.getBytes(StandardCharsets.US_ASCII));

    PairCode code = PairCode.create("127.0.0.1", 50053, fp, token);
    String formatted = code.format();
    PairCode parsed = PairCode.parse(formatted);
    check("pair code round-trip", parsed.host.equals("127.0.0.1") && parsed.port == 50053
        && parsed.fp.equals(fp) && parsed.token.equals(token));
    check("pair code toString is redacted", !code.toString().contains(token) && code.toString().contains("***"));
    check("pair code list parses two codes",
        PairCode.parseList(formatted + ", " + formatted).size() == 2);
    expectReject("plain host:port is rejected", "192.168.1.5:50053");
    expectReject("pc1 with hostname is rejected", "pc1://example.com:50053?fp=" + fp + "&t=" + token);
    expectReject("pc1 without token is rejected", "pc1://127.0.0.1:50053?fp=" + fp);

    // ---------- 2. tunnel + transport ----------
    final ServerSocket echo = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
    final AtomicInteger echoConns = new AtomicInteger();
    Thread echoThread = new Thread(() -> {
      while (!echo.isClosed()) {
        try {
          final Socket s = echo.accept();
          echoConns.incrementAndGet();
          Thread t = new Thread(() -> {
            try {
              byte[] buf = new byte[16384];
              int n;
              while ((n = s.getInputStream().read(buf)) != -1) {
                s.getOutputStream().write(buf, 0, n);
                s.getOutputStream().flush();
              }
            } catch (Exception ignored) {
            } finally {
              try { s.close(); } catch (Exception ignored) { }
            }
          });
          t.setDaemon(true);
          t.start();
        } catch (Exception e) {
          break;
        }
      }
    }, "fake-rpc");
    echoThread.setDaemon(true);
    echoThread.start();

    final List<String> logs = new ArrayList<>();
    TlsTunnelServer server = new TlsTunnelServer(InetAddress.getByName("127.0.0.1"), 0, identity,
        code.tokenBytes(), "127.0.0.1", echo.getLocalPort(), line -> logs.add("S " + line));
    server.start();
    int tlsPort = server.port();
    PairCode live = PairCode.create("127.0.0.1", tlsPort, fp, token);

    TlsTunnelClient client = new TlsTunnelClient(Arrays.asList(live), line -> logs.add("C " + line));
    client.start();
    check("tunnel client binds loopback", client.localPort() > 0);

    byte[] payload = new byte[256 * 1024 + 37];
    new java.util.Random(42).nextBytes(payload);
    try (Socket local = new Socket("127.0.0.1", client.localPort())) {
      local.setSoTimeout(15000);
      local.setTcpNoDelay(true);
      local.getOutputStream().write(payload);
      local.getOutputStream().flush();
      byte[] back = readExact(local.getInputStream(), payload.length);
      check("RPC bytes pass through TLS tunnel unchanged (256 KiB)", Arrays.equals(payload, back));
      byte[] small = "second-request-same-tunnel".getBytes(StandardCharsets.UTF_8);
      local.getOutputStream().write(small);
      local.getOutputStream().flush();
      check("tunnel is full duplex/streaming", Arrays.equals(small, readExact(local.getInputStream(), small.length)));
    } catch (Exception e) {
      check("RPC relay works: " + e, false);
    }

    check("PING probe succeeds without touching RPC", client.probe());
    check("probe did not open a second RPC connection", echoConns.get() == 1);

    // wrong token must be rejected before any RPC byte is relayed
    PairCode badTokenCode = PairCode.create("127.0.0.1", tlsPort, fp, PairCode.newToken());
    TlsTunnelClient badToken = new TlsTunnelClient(Arrays.asList(badTokenCode), line -> { });
    badToken.start();
    boolean rejected = false;
    try (Socket s = new Socket("127.0.0.1", badToken.localPort())) {
      s.setSoTimeout(5000);
      s.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
      s.getOutputStream().flush();
      int r = s.getInputStream().read();
      rejected = (r == -1);
    } catch (Exception e) {
      rejected = true;
    }
    check("wrong token is rejected and local connection is closed", rejected);
    badToken.stop();

    // wrong fingerprint must fail the TLS pin before the handshake completes
    String wrongFp = PairCode.encode(new byte[32]);
    PairCode badFpCode = PairCode.create("127.0.0.1", tlsPort, wrongFp, token);
    TlsTunnelClient badFp = new TlsTunnelClient(Arrays.asList(badFpCode), line -> { });
    badFp.start();
    check("wrong certificate fingerprint fails pinning", !badFp.probe());
    badFp.stop();

    // failover: dead primary, live backup
    String deadIp = "127.0.0.1";
    PairCode dead = PairCode.create(deadIp, 1, fp, token);
    TlsTunnelClient failover = new TlsTunnelClient(Arrays.asList(dead, live), line -> logs.add("F " + line));
    failover.start();
    check("failover probe skips dead primary", failover.probe() && failover.activeEndpoint() != null
        && failover.activeEndpoint().port == tlsPort);
    try (Socket local = new Socket("127.0.0.1", failover.localPort())) {
      local.setSoTimeout(15000);
      byte[] msg = "failover-ok".getBytes(StandardCharsets.UTF_8);
      local.getOutputStream().write(msg);
      local.getOutputStream().flush();
      check("failover relays through backup node", Arrays.equals(msg, readExact(local.getInputStream(), msg.length)));
    } catch (Exception e) {
      check("failover relays through backup node: " + e, false);
    }
    failover.stop();

    // ---------- 3. API-key proxy ----------
    final String apiKey = ApiKeyProxy.newSecret(32);
    final String session = ApiKeyProxy.newSecret(16);
    HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext("/", ex -> {
      String path = ex.getRequestURI().getPath();
      String auth = ex.getRequestHeaders().getFirst("Authorization");
      if ("/health".equals(path)) {
        send(ex, 200, "{\"status\":\"ok\"}");
        return;
      }
      if ("/".equals(path)) {
        send(ex, 200, "<html>ui</html>");
        return;
      }
      if ("/completion".equals(path)) {
        if (!("Bearer " + apiKey).equals(auth)) {
          send(ex, 401, "{\"error\":\"Invalid API Key\"}");
          return;
        }
        send(ex, 200, "{\"timings\":{\"predicted_per_second\":12.5}}");
        return;
      }
      send(ex, 404, "not found");
    });
    http.start();
    int upstreamPort = http.getAddress().getPort();

    ApiKeyProxy proxy = new ApiKeyProxy("127.0.0.1", upstreamPort, apiKey, session, line -> logs.add("P " + line));
    proxy.start();
    int proxyPort = proxy.port();

    // direct llama-server access without key -> 401
    check("upstream rejects missing API key with 401", status("GET", "http://127.0.0.1:" + upstreamPort + "/completion", null, null) == 401);
    // proxy without cookie -> 403
    check("proxy rejects request without session cookie with 403", status("POST", "http://127.0.0.1:" + proxyPort + "/completion", null, "{}") == 403);
    // first load with query secret -> 302 + cookie
    HttpURLConnection first = open("GET", proxy.webViewUrl(), null, null);
    first.setInstanceFollowRedirects(false);
    int firstCode = first.getResponseCode();
    String setCookie = first.getHeaderField("Set-Cookie");
    String location = first.getHeaderField("Location");
    check("WebView bootstrap returns 302 with HttpOnly cookie and clean Location",
        firstCode == 302 && setCookie != null && setCookie.contains("pc_auth=" + session)
            && setCookie.contains("HttpOnly") && "/".equals(location));
    String cookie = "pc_auth=" + session;
    check("UI assets load with session cookie", status("GET", "http://127.0.0.1:" + proxyPort + "/", cookie, null) == 200);
    BodyAndCode bench = body("POST", "http://127.0.0.1:" + proxyPort + "/completion", cookie,
        "{\"prompt\":\"hi\",\"n_predict\":1}");
    check("proxy injects Authorization for cookie-authenticated bench", bench.code == 200 && bench.body.contains("12.5"));
    check("proxy injects Authorization for X-PC-Auth bench",
        status("POST", "http://127.0.0.1:" + proxyPort + "/completion", null, "{}") == 403
            && statusWithHeader("POST", "http://127.0.0.1:" + proxyPort + "/completion", "X-PC-Auth", session, "{}") == 200);
    proxy.stop();

    // ---------- 4. WebSocket-style upgrade through the proxy ----------
    ServerSocket wsUpstream = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
    Thread wsThread = new Thread(() -> {
      try (Socket s = wsUpstream.accept()) {
        InputStream in = s.getInputStream();
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
          hdr.write(b);
          byte[] h = hdr.toByteArray();
          int n = h.length;
          if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n' && h[n - 2] == '\r' && h[n - 1] == '\n') break;
        }
        String h = hdr.toString("ISO-8859-1");
        boolean hasKey = h.contains("Authorization: Bearer " + apiKey) && h.toLowerCase().contains("upgrade: websocket");
        s.getOutputStream().write((hasKey
            ? "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
            : "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        if (hasKey) {
          byte[] buf = new byte[1024];
          int n;
          while ((n = in.read(buf)) != -1) {
            s.getOutputStream().write(buf, 0, n);
            s.getOutputStream().flush();
          }
        }
      } catch (Exception ignored) {
      }
    });
    wsThread.setDaemon(true);
    wsThread.start();
    ApiKeyProxy wsProxy = new ApiKeyProxy("127.0.0.1", wsUpstream.getLocalPort(), apiKey, session, line -> { });
    wsProxy.start();
    try (Socket s = new Socket("127.0.0.1", wsProxy.port())) {
      s.setSoTimeout(5000);
      String req = "GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
          + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\nCookie: pc_auth=" + session + "\r\n\r\n";
      s.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      InputStream in = s.getInputStream();
      ByteArrayOutputStream h = new ByteArrayOutputStream();
      int b;
      while ((b = in.read()) != -1) {
        h.write(b);
        byte[] a = h.toByteArray();
        int n = a.length;
        if (n >= 4 && a[n - 4] == '\r' && a[n - 3] == '\n' && a[n - 2] == '\r' && a[n - 1] == '\n') break;
      }
      boolean upgraded = h.toString("ISO-8859-1").startsWith("HTTP/1.1 101");
      s.getOutputStream().write("ws-frame".getBytes(StandardCharsets.UTF_8));
      s.getOutputStream().flush();
      boolean echoed = upgraded && Arrays.equals("ws-frame".getBytes(StandardCharsets.UTF_8), readExact(in, 8));
      check("WebSocket upgrade is proxied with injected API key", echoed);
    } catch (Exception e) {
      check("WebSocket upgrade is proxied with injected API key: " + e, false);
    }
    wsProxy.stop();
    wsUpstream.close();

    // optional: print logs when verbose
    if (System.getenv("PC_VERBOSE") != null) {
      for (String l : logs) System.out.println("  log| " + l);
    }
    for (String l : logs) {
      if (l.contains(token)) {
        check("no log line leaks the pairing token", false);
        break;
      }
    }

    client.stop();
    server.stop();
    echo.close();
    http.stop(0);

    System.out.println();
    System.out.println("PASSED " + passed + ", FAILED " + failures.size());
    for (String f : failures) System.out.println("FAIL: " + f);
    if (!failures.isEmpty()) System.exit(1);
  }

  private static void expectReject(String name, String value) {
    if (value == null) return; // placeholder for documentation-only entries
    try {
      PairCode.parse(value);
      check(name, false);
    } catch (IllegalArgumentException e) {
      check(name, true);
    }
  }

  private static void check(String name, boolean ok) {
    if (ok) {
      passed++;
      System.out.println("PASS  " + name);
    } else {
      failures.add(name);
      System.out.println("FAIL  " + name);
    }
  }

  private static byte[] readExact(InputStream in, int len) throws Exception {
    byte[] buf = new byte[len];
    int off = 0;
    while (off < len) {
      int n = in.read(buf, off, len - off);
      if (n < 0) throw new java.io.EOFException("expected " + len + " bytes, got " + off);
      off += n;
    }
    return buf;
  }

  private static HttpURLConnection open(String method, String url, String cookie, String body) throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setRequestMethod(method);
    c.setConnectTimeout(5000);
    c.setReadTimeout(10000);
    c.setInstanceFollowRedirects(false);
    if (cookie != null) c.setRequestProperty("Cookie", cookie);
    if (body != null) {
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/json");
      try (OutputStream os = c.getOutputStream()) {
        os.write(body.getBytes(StandardCharsets.UTF_8));
      }
    }
    return c;
  }

  private static int status(String method, String url, String cookie, String body) throws Exception {
    return body(method, url, cookie, body).code;
  }

  private static int statusWithHeader(String method, String url, String name, String value, String body) throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setRequestMethod(method);
    c.setConnectTimeout(5000);
    c.setReadTimeout(10000);
    c.setInstanceFollowRedirects(false);
    c.setRequestProperty(name, value);
    if (body != null) {
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/json");
      try (OutputStream os = c.getOutputStream()) {
        os.write(body.getBytes(StandardCharsets.UTF_8));
      }
    }
    return c.getResponseCode();
  }

  private static BodyAndCode body(String method, String url, String cookie, String body) throws Exception {
    HttpURLConnection c = open(method, url, cookie, body);
    int code = c.getResponseCode();
    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
    String text = "";
    if (in != null) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      text = out.toString("UTF-8");
    }
    return new BodyAndCode(code, text);
  }

  private static void send(HttpExchange ex, int code, String body) throws java.io.IOException {
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(code, b.length);
    ex.getResponseBody().write(b);
    ex.close();
  }

  private static final class BodyAndCode {
    final int code;
    final String body;

    BodyAndCode(int code, String body) {
      this.code = code;
      this.body = body;
    }
  }
}
