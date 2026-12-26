package ai.phonecluster.stand.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Model-phone side of the transport.
 *
 * llama-server is launched with {@code --rpc 127.0.0.1:<localPort>}. This
 * class owns that loopback listener. Every accepted local connection is
 * dialed out over pinned TLS to the first reachable node from the pair-code
 * list (primary first, then backups) and authenticated with the token
 * handshake. If the node disappears, the listener stays up: the next local
 * connection (for example after llama-server is restarted by the app) tries
 * the endpoint list again.
 */
public final class TlsTunnelClient {
  public interface Listener {
    void onLog(String line);
  }

  private static final int CONNECT_TIMEOUT_MS = 5000;

  private final List<PairCode> endpoints;
  private final Listener listener;
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private final AtomicInteger preferred = new AtomicInteger(0);

  private volatile boolean running;
  private ServerSocket localServer;
  private Thread acceptThread;
  private volatile PairCode activeEndpoint;

  public TlsTunnelClient(List<PairCode> endpoints, Listener listener) {
    if (endpoints == null || endpoints.isEmpty()) {
      throw new IllegalArgumentException("at least one pair code is required");
    }
    this.endpoints = Collections.unmodifiableList(new ArrayList<>(endpoints));
    this.listener = listener == null ? line -> { } : listener;
  }

  public synchronized void start() throws IOException {
    if (running) return;
    ServerSocket ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4);
    localServer = ss;
    running = true;
    acceptThread = new Thread(this::acceptLoop, "pc-tunnel-client");
    acceptThread.setDaemon(true);
    acceptThread.start();
    listener.onLog("tunnel: local RPC endpoint 127.0.0.1:" + localPort() + " -> " + endpoints.size() + " node(s)");
  }

  public int localPort() {
    ServerSocket ss = localServer;
    return ss == null ? -1 : ss.getLocalPort();
  }

  public PairCode activeEndpoint() {
    return activeEndpoint;
  }

  public synchronized void stop() {
    running = false;
    try {
      if (localServer != null) localServer.close();
    } catch (IOException ignored) {
    }
    for (Socket s : sockets) Pipe.closeQuietly(s);
    sockets.clear();
  }

  /**
   * Lightweight health probe: runs the TLS + token handshake with kind=PING on
   * each endpoint and expects PONG. It never connects to ggml-rpc-server, so
   * it cannot disturb a running RPC session.
   */
  public boolean probe() {
    for (int i = 0; i < endpoints.size(); i++) {
      PairCode ep = endpoints.get(i);
      SSLSocket s = null;
      try {
        s = dialRaw(ep, TunnelAuth.KIND_PING);
        s.setSoTimeout(CONNECT_TIMEOUT_MS);
        TunnelAuth.readPong(s.getInputStream());
        preferred.set(i);
        activeEndpoint = ep;
        Pipe.closeQuietly(s);
        return true;
      } catch (Exception e) {
        Pipe.closeQuietly(s);
        listener.onLog("probe: " + ep.endpoint() + " failed (" + brief(e) + ")");
      }
    }
    return false;
  }

  private void acceptLoop() {
    while (running) {
      final Socket local;
      try {
        local = localServer.accept();
      } catch (IOException e) {
        break;
      }
      Thread t = new Thread(() -> handleLocal(local), "pc-tunnel-client-conn");
      t.setDaemon(true);
      t.start();
    }
  }

  private void handleLocal(Socket local) {
    sockets.add(local);
    SSLSocket remote = null;
    try {
      if (!local.getInetAddress().isLoopbackAddress()) {
        listener.onLog("tunnel: rejected non-loopback local client");
        return;
      }
      local.setTcpNoDelay(true);
      remote = dialAny(TunnelAuth.KIND_RPC);
      if (remote == null) {
        listener.onLog("tunnel: no reachable node, closing local RPC connection");
        return;
      }
      sockets.add(remote);
      Pipe.relay(local, remote, "pc-tunnel-client");
    } catch (Exception e) {
      listener.onLog("tunnel: RPC relay ended (" + brief(e) + ")");
    } finally {
      sockets.remove(local);
      if (remote != null) sockets.remove(remote);
      Pipe.closeQuietly(local);
      Pipe.closeQuietly(remote);
    }
  }

  private SSLSocket dialAny(int kind) {
    int n = endpoints.size();
    int start = ((preferred.get() % n) + n) % n;
    for (int i = 0; i < n; i++) {
      int idx = (start + i) % n;
      PairCode ep = endpoints.get(idx);
      SSLSocket s = null;
      try {
        s = dialRaw(ep, kind);
        preferred.set(idx);
        activeEndpoint = ep;
        listener.onLog("tunnel: connected to " + ep.endpoint() + " (" + ep.redacted() + ")");
        return s;
      } catch (Exception e) {
        Pipe.closeQuietly(s);
        listener.onLog("tunnel: " + ep.endpoint() + " unavailable (" + brief(e) + ")");
      }
    }
    return null;
  }

  private SSLSocket dialRaw(PairCode ep, int kind) throws Exception {
    SSLContext ctx = CertKit.pinnedClientContext(ep.fp);
    SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket();
    s.setTcpNoDelay(true);
    s.setSoTimeout(CONNECT_TIMEOUT_MS);
    s.setEnabledProtocols(CertKit.restrictProtocols(ctx));
    s.connect(new InetSocketAddress(ep.host, ep.port), CONNECT_TIMEOUT_MS);
    s.startHandshake();
    InputStream in = s.getInputStream();
    OutputStream out = s.getOutputStream();
    TunnelAuth.clientAuth(in, out, ep.tokenBytes(), kind);
    s.setSoTimeout(0);
    return s;
  }

  private static String brief(Exception e) {
    String m = e.getMessage();
    return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
  }
}
