package ai.phonecluster.stand.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Compute-node side of the transport.
 *
 * ggml-rpc-server is started on 127.0.0.1:<rpcPort> (never on 0.0.0.0).
 * This class listens on one concrete LAN address (the Wi-Fi / USB-tethering
 * IPv4 picked by the UI), terminates TLS 1.3/1.2 with the node's self-signed
 * ECDSA P-256 identity, checks the mutual HMAC token handshake, and only then
 * pipes the connection to the loopback RPC server.
 */
public final class TlsTunnelServer {
  public interface Listener {
    void onLog(String line);
  }

  private final InetAddress bindAddress;
  private final int requestedPort;
  private final CertKit.Identity identity;
  private final byte[] token;
  private final String rpcHost;
  private final int rpcPort;
  private final Listener listener;
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean rpcBusy = new AtomicBoolean(false);

  private volatile boolean running;
  private SSLServerSocket serverSocket;
  private Thread acceptThread;

  public TlsTunnelServer(InetAddress bindAddress, int port, CertKit.Identity identity, byte[] token,
      String rpcHost, int rpcPort, Listener listener) {
    if (bindAddress == null || bindAddress.isAnyLocalAddress()) {
      throw new IllegalArgumentException("tunnel must bind to one concrete interface address");
    }
    if (token == null || token.length != PairCode.TOKEN_BYTES) {
      throw new IllegalArgumentException("token must be " + PairCode.TOKEN_BYTES + " bytes");
    }
    this.bindAddress = bindAddress;
    this.requestedPort = port;
    this.identity = identity;
    this.token = token.clone();
    this.rpcHost = rpcHost;
    this.rpcPort = rpcPort;
    this.listener = listener == null ? line -> { } : listener;
  }

  public synchronized void start() throws IOException {
    if (running) return;
    SSLContext ctx = identity.serverContext;
    SSLServerSocket ss = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
    ss.setReuseAddress(true);
    ss.setEnabledProtocols(CertKit.restrictProtocols(ctx));
    ss.setNeedClientAuth(false);
    ss.bind(new InetSocketAddress(bindAddress, requestedPort), 8);
    serverSocket = ss;
    running = true;
    acceptThread = new Thread(this::acceptLoop, "pc-tunnel-server");
    acceptThread.setDaemon(true);
    acceptThread.start();
    listener.onLog("tunnel: TLS listener on " + bindAddress.getHostAddress() + ":" + port());
  }

  public int port() {
    SSLServerSocket ss = serverSocket;
    return ss == null ? -1 : ss.getLocalPort();
  }

  public synchronized void stop() {
    running = false;
    try {
      if (serverSocket != null) serverSocket.close();
    } catch (IOException ignored) {
    }
    for (Socket s : sockets) Pipe.closeQuietly(s);
    sockets.clear();
    rpcBusy.set(false);
  }

  private void acceptLoop() {
    while (running) {
      final Socket raw;
      try {
        raw = serverSocket.accept();
      } catch (IOException e) {
        break;
      }
      sockets.add(raw);
      Thread t = new Thread(() -> handle(raw), "pc-tunnel-server-conn");
      t.setDaemon(true);
      t.start();
    }
  }

  private void handle(Socket raw) {
    Socket upstream = null;
    boolean relayed = false;
    String remote = String.valueOf(raw.getRemoteSocketAddress());
    try {
      raw.setTcpNoDelay(true);
      raw.setSoTimeout(5000);
      SSLSocket tls = (SSLSocket) raw;
      tls.startHandshake();
      InputStream in = tls.getInputStream();
      OutputStream out = tls.getOutputStream();
      int kind = TunnelAuth.serverAuth(in, out, token);
      if (kind == TunnelAuth.KIND_PING) {
        TunnelAuth.writePong(out);
        listener.onLog("tunnel: ping ok from " + remote);
        return;
      }
      if (!rpcBusy.compareAndSet(false, true)) {
        listener.onLog("tunnel: RPC busy, rejecting " + remote);
        return;
      }
      try {
        upstream = new Socket();
        upstream.setTcpNoDelay(true);
        upstream.connect(new InetSocketAddress(rpcHost, rpcPort), 5000);
        sockets.add(upstream);
        tls.setSoTimeout(0);
        listener.onLog("tunnel: authenticated RPC client " + remote);
        relayed = true;
        Pipe.relay(tls, upstream, "pc-rpc-server");
      } finally {
        rpcBusy.set(false);
      }
    } catch (Exception e) {
      listener.onLog("tunnel: connection rejected (" + brief(e) + ")");
    } finally {
      if (!relayed) Pipe.closeQuietly(raw);
      if (upstream != null) sockets.remove(upstream);
      sockets.remove(raw);
      Pipe.closeQuietly(raw);
      Pipe.closeQuietly(upstream);
    }
  }

  private static String brief(Exception e) {
    String m = e.getMessage();
    return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
  }
}
