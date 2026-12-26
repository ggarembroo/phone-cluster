import ai.phonecluster.stand.core.ApiKeyProxy;
import ai.phonecluster.stand.core.CertKit;
import ai.phonecluster.stand.core.PairCode;
import ai.phonecluster.stand.core.TlsTunnelServer;

import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Long-running desktop fixture for manual checks with openssl s_client / curl
 * (see README.md "Desktop smoke test" and docs/SECURITY.md). Prints the ports and
 * secrets it generated, then serves until the process is killed.
 *
 * Usage: java -cp out PcServe <workDir>
 */
public final class PcServe {
  public static void main(String[] args) throws Exception {
    File work = new File(args.length > 0 ? args[0] : "build/pc-serve");
    work.mkdirs();
    CertKit.Identity identity = CertKit.loadOrCreateIdentity(new File(work, "node-identity.p12"),
        "pc-serve-password".toCharArray());
    try (FileOutputStream out = new FileOutputStream(new File(work, "cert.der"))) {
      out.write(identity.der);
    }
    String token = PairCode.newToken();

    // Fake ggml-rpc endpoint: echoes bytes back.
    final ServerSocket echo = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
    Thread t = new Thread(() -> {
      while (true) {
        try {
          final Socket s = echo.accept();
          Thread c = new Thread(() -> {
            try {
              byte[] buf = new byte[8192];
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
          c.setDaemon(true);
          c.start();
        } catch (Exception e) {
          return;
        }
      }
    }, "pc-serve-echo");
    t.setDaemon(true);
    t.start();

    TlsTunnelServer tunnel = new TlsTunnelServer(InetAddress.getByName("127.0.0.1"), 0, identity,
        PairCode.decode(token), "127.0.0.1", echo.getLocalPort(), line -> System.out.println("[tunnel] " + line));
    tunnel.start();
    PairCode code = PairCode.create("127.0.0.1", tunnel.port(), identity.fingerprint, token);

    // Fake llama-server: /health public, /completion requires Bearer key.
    final String apiKey = ApiKeyProxy.newSecret(32);
    HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext("/", ex -> {
      String path = ex.getRequestURI().getPath();
      String auth = ex.getRequestHeaders().getFirst("Authorization");
      int codeOut;
      String body;
      if ("/health".equals(path)) {
        codeOut = 200;
        body = "{\"status\":\"ok\"}";
      } else if ("/".equals(path)) {
        codeOut = 200;
        body = "<html><body>fake llama-server ui</body></html>";
      } else if ("/completion".equals(path)) {
        if (!("Bearer " + apiKey).equals(auth)) {
          codeOut = 401;
          body = "{\"error\":{\"message\":\"Invalid API Key\",\"code\":401}}";
        } else {
          codeOut = 200;
          body = "{\"content\":\"ok\",\"timings\":{\"predicted_per_second\":12.5}}";
        }
      } else {
        codeOut = 404;
        body = "{\"error\":\"not found\"}";
      }
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().set("Content-Type", "application/json");
      ex.sendResponseHeaders(codeOut, b.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(b);
      }
    });
    http.start();
    String proxySecret = ApiKeyProxy.newSecret(16);
    ApiKeyProxy proxy = new ApiKeyProxy("127.0.0.1", http.getAddress().getPort(), apiKey, proxySecret,
        line -> System.out.println("[proxy] " + line));
    proxy.start();

    System.out.println("CERT=" + new File(work, "cert.der").getAbsolutePath());
    System.out.println("TLS_PORT=" + tunnel.port());
    System.out.println("RPC_PORT=" + echo.getLocalPort());
    System.out.println("UPSTREAM_PORT=" + http.getAddress().getPort());
    System.out.println("PROXY_PORT=" + proxy.port());
    System.out.println("PROXY_SECRET=" + proxySecret);
    System.out.println("API_KEY=" + apiKey);
    System.out.println("PAIR_CODE=" + code.format());
    System.out.println("READY");
    System.out.flush();
    Thread.sleep(Long.MAX_VALUE);
  }
}
