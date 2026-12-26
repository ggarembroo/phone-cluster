package ai.phonecluster.stand;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import ai.phonecluster.stand.core.ApiKeyProxy;
import ai.phonecluster.stand.core.CertKit;
import ai.phonecluster.stand.core.PairCode;
import ai.phonecluster.stand.core.TlsTunnelClient;
import ai.phonecluster.stand.core.TlsTunnelServer;

public class MainActivity extends Activity {
  private static final int BG = 0xFF070A0F;
  private static final int PANEL = 0xFF101721;
  private static final int PANEL_2 = 0xFF151E2A;
  private static final int LINE = 0xFF263345;
  private static final int TEXT = 0xFFF4F7F2;
  private static final int MUTED = 0xFF8C99A9;
  private static final int ACCENT = 0xFFB8FF3D;
  private static final int CYAN = 0xFF55D7FF;
  private static final int DANGER = 0xFFFF6572;

  private static final int REQ_MODEL = 41;
  private static final int REQ_NOTIFICATIONS = 42;

  /** LAN-facing authenticated TLS tunnel port advertised in the pair code. */
  private static final int NODE_PORT = 50053;
  /** ggml-rpc-server port. Bound to 127.0.0.1 only. */
  private static final int RPC_INTERNAL_PORT = 50054;
  /** llama-server port. Bound to 127.0.0.1 only, protected by a per-session API key. */
  private static final int SERVER_PORT = 8080;

  /**
   * Model readiness timeout. The old fixed 90 s was shorter than loading a
   * multi-GB model over Wi-Fi. We budget a pessimistic 1 MiB/s transfer over
   * the tunnel plus a 10 minute floor, capped at 3 hours.
   */
  private static final long READY_FLOOR_MS = 10L * 60L * 1000L;
  private static final long READY_CEILING_MS = 180L * 60L * 1000L;
  private static final long READY_BYTES_PER_MS = 1024L; // ~1 MiB/s
  private static final int MAX_MODEL_RESTARTS = 3;

  private static final int SCREEN_HOME = 0;
  private static final int SCREEN_HOST = 1;
  private static final int SCREEN_RUN = 2;
  private static final int SCREEN_CHAT = 3;

  private int screen = SCREEN_HOME;
  private String modelPath;
  private String modelName;
  private String endpointDraft = "";
  /** Full pc1:// code (contains the pairing token). Never log this value. */
  private String hostEndpoint = "";
  private volatile ProcessController nodeProcess;
  private volatile ProcessController modelProcess;
  private volatile TlsTunnelServer tunnelServer;
  private volatile TlsTunnelClient tunnelClient;
  private volatile ApiKeyProxy apiKeyProxy;
  private volatile String sessionApiKey;
  private volatile boolean intentionalStop = true;
  private volatile boolean nodeActive;
  private volatile boolean sessionActive;
  private volatile boolean nodeStarting;
  private volatile boolean sessionStarting;
  private volatile int modelRestarts;
  private SecretVault vault;
  private ClusterNsd nsd;
  private WebView webView;
  private TextView nodeStatus;
  private TextView endpointView;
  private TextView modelView;
  private TextView chatBench;
  private EditText endpointInput;
  private TextView chatStatus;
  private final ExecutorService io = Executors.newSingleThreadExecutor();

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    Window window = getWindow();
    window.setStatusBarColor(BG);
    window.setNavigationBarColor(BG);
    window.getDecorView().setSystemUiVisibility(0);
    showHome();
  }

  @Override
  public void onBackPressed() {
    if (screen == SCREEN_CHAT) {
      stopModel();
      showRun();
      return;
    }
    if (screen == SCREEN_HOST || screen == SCREEN_RUN) {
      if (screen == SCREEN_HOST) stopNode();
      if (screen == SCREEN_RUN && nsd != null) nsd.stopDiscovery();
      showHome();
      return;
    }
    super.onBackPressed();
  }

  @Override
  protected void onDestroy() {
    // While a foreground service keeps a role alive, a background Activity
    // may be destroyed by the system; only tear roles down when the user is
    // actually finishing the Activity.
    if (isFinishing()) {
      stopNode();
      stopModel();
      ClusterService.stop(this);
      io.shutdownNow();
      if (webView != null) {
        webView.destroy();
        webView = null;
      }
    }
    super.onDestroy();
  }

  private void showHome() {
    screen = SCREEN_HOME;
    LinearLayout page = page();
    addBrand(page);
    addSpace(page, 26);
    addHero(page);
    addSpace(page, 22);
    addRoleCard(
        page,
        "01 / HOST NODE",
        "Turn this phone into compute. Loopback ggml-rpc-server behind an authenticated TLS tunnel. No model required.",
        "HOST A NODE",
        false,
        this::showHost);
    addSpace(page, 12);
    addRoleCard(
        page,
        "02 / RUN MODEL",
        "Pick a GGUF model, paste the host's pc1:// pair code, and open the local chat. The model stays on this phone.",
        "PAIR AND RUN",
        true,
        this::showRun);
    addSpace(page, 24);
    addPairingNote(page);
    addFooter(page);
    setPage(page);
  }

  private void showHost() {
    screen = SCREEN_HOST;
    LinearLayout page = page();
    addBack(page, this::showHome);
    addKicker(page, "ROLE 01 / COMPUTE NODE", ACCENT);
    addTitle(page, "HOST A NODE", 38);
    addBody(page, "Share this phone on the local network. Tensor work reaches it only through the authenticated TLS tunnel.");
    addSpace(page, 22);

    LinearLayout status = card(PANEL, 22, LINE, 1);
    nodeStatus = text("NODE OFFLINE", 12, MUTED, Typeface.MONOSPACE);
    nodeStatus.setLetterSpacing(0.1f);
    status.addView(nodeStatus);
    addSpace(status, 14);
    status.addView(label("PAIR CODE (PASTE ON THE MODEL PHONE)", 10, MUTED));
    addSpace(status, 6);
    endpointView = text(hostEndpoint.isEmpty() ? "start the node to get a pc1:// pair code" : hostEndpoint, 13, TEXT, Typeface.MONOSPACE);
    endpointView.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
    endpointView.setTextIsSelectable(true);
    status.addView(endpointView);
    addSpace(status, 16);
    LinearLayout statusActions = row();
    statusActions.addView(action("START NODE", true, this::startNode), weight());
    statusActions.addView(spaceView(8));
    statusActions.addView(action("COPY", false, this::copyEndpoint), weight());
    statusActions.addView(spaceView(8));
    statusActions.addView(action("STOP", false, this::stopNode), weight());
    status.addView(statusActions);
    page.addView(status);
    addSpace(page, 16);
    addWarning(page, "The pc1:// code is a secret: it pins this node's TLS certificate and carries the pairing token. "
        + "Share it only with your model phone. Wi-Fi / hotspot / USB tethering only, never port-forward.");
    addSpace(page, 18);
    addLogCard(page);
    addSpace(page, 18);
    addBody(page, "ggml-rpc-server listens on 127.0.0.1:" + RPC_INTERNAL_PORT + " only. LAN clients reach nothing "
        + "but: " + NODE_PORT + " (TLS 1.3/1.2 + pin + HMAC token). While the node runs, a foreground service "
        + "and wakelock keep it alive with the screen off.");
    addFooter(page);
    setPage(page);
    if (nodeProcess != null && nodeProcess.isRunning()) {
      nodeStatus.setText("NODE LISTENING");
      nodeStatus.setTextColor(ACCENT);
      endpointView.setText(hostEndpoint);
    }
  }

  private void showRun() {
    screen = SCREEN_RUN;
    LinearLayout page = page();
    addBack(page, this::showHome);
    addKicker(page, "ROLE 02 / MODEL PHONE", CYAN);
    addTitle(page, "RUN A MODEL", 38);
    addBody(page, "Choose a local GGUF model and paste the pc1:// pair code from the host phone. "
        + "Several codes separated by spaces or commas are tried in order (failover).");
    addSpace(page, 22);

    LinearLayout pair = card(PANEL, 22, LINE, 1);
    pair.addView(label("PAIR CODE", 11, MUTED));
    addSpace(pair, 8);
    endpointInput = new EditText(this);
    endpointInput.setText(endpointDraft);
    endpointInput.setHint("pc1://192.168.42.1:50053?fp=...&t=...");
    endpointInput.setHintTextColor(0xFF586779);
    endpointInput.setTextColor(TEXT);
    endpointInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    endpointInput.setTypeface(Typeface.MONOSPACE);
    endpointInput.setSingleLine(true);
    endpointInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    endpointInput.setBackground(rounded(PANEL_2, 14, LINE, 1));
    endpointInput.setPadding(dp(14), dp(12), dp(14), dp(12));
    pair.addView(endpointInput, matchWidth());
    addSpace(pair, 12);
    LinearLayout pairActions = row();
    pairActions.addView(action("PASTE FROM CLIPBOARD", false, this::pasteEndpoint), weight());
    pairActions.addView(spaceView(8));
    pairActions.addView(action("DISCOVER (NSD)", false, this::discoverNodes), weight());
    pair.addView(pairActions);
    page.addView(pair);
    addSpace(page, 14);

    LinearLayout model = card(PANEL, 22, LINE, 1);
    model.addView(label("LOCAL MODEL", 11, MUTED));
    addSpace(model, 8);
    modelView = text(modelName == null ? "no GGUF selected" : modelName, 15, modelName == null ? MUTED : TEXT, Typeface.MONOSPACE);
    modelView.setMaxLines(2);
    model.addView(modelView);
    addSpace(model, 14);
    model.addView(action("CHOOSE GGUF", false, this::chooseModel), matchWidth());
    page.addView(model);
    addSpace(page, 18);

    page.addView(action("START SESSION", true, this::startSession), matchWidth());
    addSpace(page, 10);
    addBody(page, "Model files are copied into the app's private storage. Nothing is uploaded. The local chat is "
        + "served through a per-session API-key guard.");
    addSpace(page, 18);
    addLogCard(page);
    addFooter(page);
    setPage(page);
  }

  private void showChat() {
    screen = SCREEN_CHAT;
    FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(BG);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    root.addView(column);

    LinearLayout top = new LinearLayout(this);
    top.setGravity(Gravity.CENTER_VERTICAL);
    top.setPadding(dp(16), dp(10), dp(16), dp(10));
    top.setBackgroundColor(BG);
    TextView live = text("● LIVE", 11, ACCENT, Typeface.MONOSPACE);
    live.setLetterSpacing(0.12f);
    top.addView(live);
    chatStatus = text("  local session", 11, MUTED, Typeface.MONOSPACE);
    top.addView(chatStatus);
    top.addView(spaceView(0, 1, 1));
    chatBench = text("", 10, ACCENT, Typeface.MONOSPACE);
    chatBench.setPadding(0, 0, dp(8), 0);
    top.addView(chatBench);
    top.addView(action("BENCH", false, this::runBench));
    top.addView(spaceView(8));
    top.addView(action("END", false, this::endSession));
    column.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

    View line = new View(this);
    line.setBackgroundColor(LINE);
    column.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

    webView = new WebView(this);
    WebSettings settings = webView.getSettings();
    settings.setJavaScriptEnabled(true);
    settings.setDomStorageEnabled(true);
    settings.setAllowFileAccess(false);
    settings.setAllowContentAccess(false);
    settings.setMediaPlaybackRequiresUserGesture(true);
    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
    settings.setSafeBrowsingEnabled(true);
    webView.setWebViewClient(new WebViewClient() {
      @Override
      public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        Uri uri = request.getUrl();
        if (uri == null || apiKeyProxy == null) return true;
        return !("127.0.0.1".equals(uri.getHost()) && uri.getPort() == apiKeyProxy.port());
      }
    });
    webView.setBackgroundColor(BG);
    column.addView(webView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    // The bootstrap URL trades its one-time query secret for an HttpOnly
    // cookie via 302 and then loads the llama-server UI through the local
    // API-key-injecting proxy.
    webView.loadUrl(apiKeyProxy == null ? "about:blank" : apiKeyProxy.webViewUrl());

    setContentView(root);
  }

  private void startNode() {
    if (nodeStarting || (nodeProcess != null && nodeProcess.isRunning())) {
      toast(nodeStarting ? "Node is starting..." : "Node is already running");
      return;
    }
    final String ip = localIpv4();
    if (ip == null) {
      toast("No local IPv4 address. Connect Wi-Fi or USB tethering.");
      return;
    }
    ensureNotificationPermission();
    nodeStarting = true;
    showHost();
    nodeStatus.setText("STARTING...");
    nodeStatus.setTextColor(CYAN);
    io.execute(() -> {
      ProcessController rpc = null;
      TlsTunnelServer server = null;
      try {
        SecretVault v = vault();
        char[] p12Pass = v.getOrCreate("node_p12_pass", 24).toCharArray();
        CertKit.Identity identity = CertKit.loadOrCreateIdentity(nodeIdentityFile(), p12Pass);
        String token = v.getOrCreate("node_token", PairCode.TOKEN_BYTES);
        byte[] tokenBytes = PairCode.decode(token);
        InetAddress bindAddress = InetAddress.getByName(ip);

        rpc = new ProcessController(nativeBinary("libpc_ggml_rpc_server.so"), "node", new ProcessController.Listener() {
          @Override
          public void onLine(String line) {
            appendLog(line);
          }

          @Override
          public void onExit(int code) {
            appendLog("node process exited (" + code + ")");
            runOnUiThread(() -> {
              if (nodeProcess != null && !nodeProcess.isRunning()) stopNode();
            });
          }
        });
        boolean ok = rpc.start(
            "-H", "127.0.0.1",
            "-p", String.valueOf(RPC_INTERNAL_PORT),
            "-t", String.valueOf(threads()));
        if (!ok) throw new IllegalStateException("could not start ggml-rpc-server");

        server = new TlsTunnelServer(bindAddress, NODE_PORT, identity, tokenBytes,
            "127.0.0.1", RPC_INTERNAL_PORT, this::appendLog);
        server.start();
        final PairCode pair = PairCode.create(ip, NODE_PORT, identity.fingerprint, token);
        final ProcessController rpcFinal = rpc;
        final TlsTunnelServer serverFinal = server;
        runOnUiThread(() -> {
          nodeStarting = false;
          if (isFinishing() || !rpcFinal.isRunning()) {
            serverFinal.stop();
            rpcFinal.stop();
            if (!isFinishing()) {
              appendLog("node start failed: ggml-rpc-server exited immediately");
              toast("Node start failed: ggml-rpc-server exited");
              if (screen == SCREEN_HOST && nodeStatus != null) {
                nodeStatus.setText("NODE OFFLINE");
                nodeStatus.setTextColor(MUTED);
              }
            }
            return;
          }
          nodeProcess = rpcFinal;
          tunnelServer = serverFinal;
          nodeActive = true;
          hostEndpoint = pair.format();
          ClusterService.start(this, "Node " + pair.endpoint() + " (TLS)");
          if (nsd == null) nsd = new ClusterNsd(this);
          String model = Build.MODEL == null ? "android" : Build.MODEL.replaceAll("[^A-Za-z0-9-]", "");
          nsd.register("phone-cluster-" + model, NODE_PORT, identity.fingerprint, this::appendLog);
          if (screen == SCREEN_HOST) {
            nodeStatus.setText("NODE LISTENING");
            nodeStatus.setTextColor(ACCENT);
            endpointView.setText(hostEndpoint);
          } else {
            toast("Node is listening on " + pair.endpoint());
          }
          appendLog("node: TLS tunnel bound to " + pair.endpoint() + " (" + pair.redacted() + ")");
          appendLog("node: ggml-rpc-server on 127.0.0.1:" + RPC_INTERNAL_PORT + " (loopback only)");
          appendLog("node: foreground service + wakelock active");
        });
      } catch (Exception e) {
        final String msg = brief(e);
        if (server != null) server.stop();
        if (rpc != null) rpc.stop();
        runOnUiThread(() -> {
          nodeStarting = false;
          appendLog("node start failed: " + msg);
          toast("Node start failed: " + msg);
          if (screen == SCREEN_HOST && nodeStatus != null) {
            nodeStatus.setText("NODE OFFLINE");
            nodeStatus.setTextColor(MUTED);
          }
        });
      }
    });
  }

  private void stopNode() {
    ProcessController p = nodeProcess;
    nodeProcess = null;
    if (p != null) p.stop();
    TlsTunnelServer server = tunnelServer;
    tunnelServer = null;
    if (server != null) server.stop();
    if (nsd != null) {
      nsd.unregister();
      nsd.stopDiscovery();
    }
    nodeActive = false;
    if (!sessionActive) ClusterService.stop(this);
    if (screen == SCREEN_HOST && nodeStatus != null) {
      nodeStatus.setText("NODE OFFLINE");
      nodeStatus.setTextColor(MUTED);
    }
  }

  private void startSession() {
    if (sessionStarting || (modelProcess != null && modelProcess.isRunning())) {
      toast(sessionStarting ? "Session is starting..." : "Session is already running");
      return;
    }
    if (modelPath == null || !new File(modelPath).isFile()) {
      toast("Choose a GGUF model first");
      return;
    }
    String raw = endpointInput == null ? "" : endpointInput.getText().toString().trim();
    final List<PairCode> endpoints;
    try {
      endpoints = PairCode.parseList(raw);
    } catch (IllegalArgumentException e) {
      toast(e.getMessage());
      return;
    }
    ensureNotificationPermission();
    sessionStarting = true;
    endpointDraft = raw;
    final String model = modelPath;
    io.execute(() -> {
      TlsTunnelClient client = null;
      ApiKeyProxy proxy = null;
      try {
        client = new TlsTunnelClient(endpoints, this::appendLog);
        client.start();
        if (!client.probe()) {
          client.stop();
          sessionStarting = false;
          runOnUiThread(() -> toast("Node is unreachable or rejected the pair code. Check Wi-Fi and the code."));
          return;
        }
        final String apiKey = ApiKeyProxy.newSecret(32);
        proxy = new ApiKeyProxy("127.0.0.1", SERVER_PORT, apiKey, ApiKeyProxy.newSecret(16), this::appendLog);
        proxy.start();

        tunnelClient = client;
        apiKeyProxy = proxy;
        sessionApiKey = apiKey;
        sessionActive = true;
        modelRestarts = 0;
        intentionalStop = false;
        final TlsTunnelClient clientFinal = client;
        final int localRpcPort = clientFinal.localPort();
        final String endpointLabel = endpoints.get(0).endpoint();
        runOnUiThread(() -> ClusterService.start(this, "Session via " + endpointLabel + " (TLS)"));

        if (!launchModelProcess(model, localRpcPort, apiKey)) {
          throw new IllegalStateException("could not start llama-server");
        }
        appendLog("model: llama-server on 127.0.0.1:" + SERVER_PORT + " --rpc 127.0.0.1:" + localRpcPort
            + " (API key + local proxy active)");
        sessionStarting = false;
        awaitReady(model, true);
      } catch (Exception e) {
        final String msg = brief(e);
        if (client != null) client.stop();
        if (proxy != null) proxy.stop();
        sessionStarting = false;
        runOnUiThread(() -> {
          appendLog("session start failed: " + msg);
          toast("Session start failed: " + msg);
          stopModel();
        });
      }
    });
  }

  /** Launches llama-server against the loopback tunnel and the API-key guarded port. */
  private boolean launchModelProcess(String modelFile, int localRpcPort, String apiKey) {
    intentionalStop = false;
    final ProcessController[] holder = new ProcessController[1];
    ProcessController p = new ProcessController(nativeBinary("libpc_llama_server.so"), "model", new ProcessController.Listener() {
      @Override
      public void onLine(String line) {
        appendLog(line);
      }

      @Override
      public void onExit(int code) {
        appendLog("model process exited (" + code + ")");
        runOnUiThread(() -> onModelProcessExit(holder[0], code));
      }
    });
    holder[0] = p;
    boolean ok = p.start(
        "-m", modelFile,
        "--rpc", "127.0.0.1:" + localRpcPort,
        "--host", "127.0.0.1",
        "--port", String.valueOf(SERVER_PORT),
        "--api-key", apiKey,
        "-ngl", "99",
        "-c", "2048",
        "-t", String.valueOf(threads()));
    if (!ok) return false;
    modelProcess = p;
    return true;
  }

  private void onModelProcessExit(ProcessController p, int code) {
    if (p == null || p != modelProcess) return;
    if (intentionalStop) return;
    if (screen != SCREEN_CHAT) return; // startup failures are handled by awaitReady()
    if (modelRestarts >= MAX_MODEL_RESTARTS) {
      appendLog("model: giving up after " + modelRestarts + " restarts");
      toast("Session ended: node link lost");
      stopModel();
      showRun();
      return;
    }
    modelRestarts++;
    final long delay = 1000L << (modelRestarts - 1); // 1s, 2s, 4s
    if (chatStatus != null) {
      chatStatus.setText("  reconnecting...");
      chatStatus.setTextColor(CYAN);
    }
    appendLog("model: link lost; restarting llama-server in " + delay + " ms (retry "
        + modelRestarts + "/" + MAX_MODEL_RESTARTS + ")");
    final TlsTunnelClient client = tunnelClient;
    final String modelFile = modelPath;
    final String key = sessionApiKey;
    if (client == null || key == null || modelFile == null) {
      stopModel();
      showRun();
      return;
    }
    final int rpcPort = client.localPort();
    io.execute(() -> {
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      if (intentionalStop || tunnelClient != client) return;
      if (!launchModelProcess(modelFile, rpcPort, key)) {
        runOnUiThread(() -> onModelProcessExit(modelProcess, -1));
        return;
      }
      awaitReady(modelFile, false);
    });
  }

  /**
   * Polls llama-server /health until it returns 200 or the process dies or the
   * size-based timeout expires. Runs the wait on the IO executor.
   */
  private void awaitReady(String modelFile, boolean firstStart) {
    final long timeoutMs = readyTimeoutMs(modelFile);
    io.execute(() -> {
      boolean ready = waitForHealth(timeoutMs);
      runOnUiThread(() -> {
        ProcessController p = modelProcess;
        if (ready && p != null && p.isRunning() && !intentionalStop) {
          modelRestarts = 0;
          if (screen == SCREEN_CHAT && chatStatus != null) {
            chatStatus.setText("  local session");
            chatStatus.setTextColor(MUTED);
            toast("Node reconnected");
          } else {
            showChat();
          }
          return;
        }
        if (intentionalStop) return;
        if (p != null && !p.isRunning()) {
          if (screen != SCREEN_CHAT) {
            toast("llama-server exited. Check the log.");
            stopModel();
            showRun();
          }
          // In chat, onModelProcessExit() has already scheduled a retry.
          return;
        }
        appendLog("model: readiness timeout after " + (timeoutMs / 1000) + " s");
        toast("Model did not become ready in time. Check the log.");
        stopModel();
        showRun();
      });
    });
  }

  private boolean waitForHealth(long timeoutMs) {
    long start = System.currentTimeMillis();
    long end = start + timeoutMs;
    long nextLog = start + 15000;
    while (System.currentTimeMillis() < end) {
      if (intentionalStop) return false;
      ProcessController p = modelProcess;
      String key = sessionApiKey;
      if (p == null || !p.isRunning() || key == null) return false;
      try {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + SERVER_PORT + "/health").openConnection();
        c.setConnectTimeout(700);
        c.setReadTimeout(1500);
        c.setRequestProperty("Authorization", "Bearer " + key);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in != null) {
          try (InputStream body = in) {
            byte[] buf = new byte[512];
            while (body.read(buf) != -1) {
              // drain
            }
          }
        }
        if (code == 200) return true;
      } catch (Exception ignored) {
      }
      long now = System.currentTimeMillis();
      if (now >= nextLog) {
        appendLog("model: loading... " + ((now - start) / 1000) + " s (timeout " + (timeoutMs / 1000) + " s)");
        nextLog += 15000;
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  /**
   * Loading a large GGUF goes through the tunnel at Wi-Fi speed. Budget a
   * pessimistic 1 MiB/s plus a 10 minute floor, capped at 3 hours.
   */
  static long readyTimeoutMs(String path) {
    long size = path == null ? 0 : new File(path).length();
    long transfer = size / READY_BYTES_PER_MS;
    return Math.max(READY_FLOOR_MS, Math.min(READY_CEILING_MS, READY_FLOOR_MS + transfer));
  }

  private void stopModel() {
    intentionalStop = true;
    ProcessController p = modelProcess;
    modelProcess = null;
    if (p != null) p.stop();
    TlsTunnelClient client = tunnelClient;
    tunnelClient = null;
    if (client != null) client.stop();
    ApiKeyProxy proxy = apiKeyProxy;
    apiKeyProxy = null;
    if (proxy != null) proxy.stop();
    sessionApiKey = null;
    sessionActive = false;
    modelRestarts = 0;
    sessionStarting = false;
    if (webView != null) {
      webView.destroy();
      webView = null;
    }
    if (!nodeActive) ClusterService.stop(this);
  }

  private void endSession() {
    stopModel();
    showRun();
  }

  private void discoverNodes() {
    if (nsd == null) nsd = new ClusterNsd(this);
    nsd.discover(new ClusterNsd.DiscoveryListener() {
      @Override
      public void onNode(final String host, final int port, final String fp, final String name) {
        runOnUiThread(() -> {
          appendLog("nsd: found " + name + " at " + host + ":" + port
              + (fp == null ? "" : " fp=" + (fp.length() > 8 ? fp.substring(0, 8) + ".." : fp)));
          if (endpointInput != null && fp != null && host != null
              && endpointInput.getText().toString().trim().isEmpty()) {
            endpointInput.setText("pc1://" + host + ":" + port + "?fp=" + fp + "&t=");
            endpointInput.setSelection(endpointInput.getText().length());
            toast("Node found. Paste the pair code from the host (token is not broadcast)");
          }
        });
      }

      @Override
      public void onLog(final String line) {
        runOnUiThread(() -> appendLog(line));
      }
    });
  }

  private void chooseModel() {
    if (endpointInput != null) endpointDraft = endpointInput.getText().toString().trim();
    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.setType("*/*");
    startActivityForResult(intent, REQ_MODEL);
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode != REQ_MODEL || resultCode != RESULT_OK || data == null || data.getData() == null) {
      return;
    }
    Uri uri = data.getData();
    String name = displayName(uri);
    if (name == null || !name.toLowerCase(Locale.US).endsWith(".gguf")) {
      toast("Choose a .gguf file");
      return;
    }
    toast("Copying model...");
    io.execute(() -> {
      try {
        File dir = new File(getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, "phone-cluster.gguf");
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(out)) {
          if (in == null) throw new IllegalStateException("Could not open the selected file");
          byte[] buffer = new byte[1024 * 1024];
          int n;
          while ((n = in.read(buffer)) > 0) os.write(buffer, 0, n);
        }
        modelPath = out.getAbsolutePath();
        modelName = name;
        runOnUiThread(() -> {
          toast("Model ready");
          if (screen == SCREEN_RUN) showRun();
        });
      } catch (Exception e) {
        runOnUiThread(() -> toast("Model copy failed: " + e.getMessage()));
      }
    });
  }

  private void copyEndpoint() {
    if (hostEndpoint == null || hostEndpoint.isEmpty()) {
      toast("Start the node first");
      return;
    }
    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
    if (cm == null) return;
    cm.setPrimaryClip(ClipData.newPlainText("Phone Cluster pair code", hostEndpoint));
    toast("Pair code copied");
  }

  private void pasteEndpoint() {
    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
    if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null) {
      toast("Clipboard is empty");
      return;
    }
    ClipData clip = cm.getPrimaryClip();
    if (clip.getItemCount() == 0) return;
    CharSequence value = clip.getItemAt(0).coerceToText(this);
    if (endpointInput != null) {
      endpointInput.setText(String.valueOf(value).trim());
      endpointInput.setSelection(endpointInput.getText().length());
    }
  }

  private void runBench() {
    if (chatBench != null) chatBench.setText("running");
    final String key = sessionApiKey;
    io.execute(() -> {
      String result = "benchmark failed";
      if (key != null) {
        try {
          HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + SERVER_PORT + "/completion").openConnection();
          c.setRequestMethod("POST");
          c.setConnectTimeout(5000);
          c.setReadTimeout(180000);
          c.setDoOutput(true);
          c.setRequestProperty("Content-Type", "application/json");
          c.setRequestProperty("Authorization", "Bearer " + key);
          String body = "{\"prompt\":\"The capital of France is\",\"n_predict\":32,\"temperature\":0,\"stream\":false}";
          try (OutputStream os = c.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
          }
          int code = c.getResponseCode();
          if (code >= 200 && code < 300) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
              String line;
              while ((line = r.readLine()) != null) sb.append(line);
            }
            JSONObject json = new JSONObject(sb.toString());
            JSONObject timings = json.optJSONObject("timings");
            double tps = timings == null ? 0 : timings.optDouble("predicted_per_second", 0);
            if (tps <= 0 && timings != null) {
              double n = timings.optDouble("predicted_n", 0);
              double ms = timings.optDouble("predicted_ms", 0);
              if (n > 0 && ms > 0) tps = n / (ms / 1000.0);
            }
            result = String.format(Locale.US, "%.2f tok/s", tps);
          } else {
            result = "HTTP " + code;
          }
        } catch (Exception e) {
          result = "benchmark failed";
        }
      }
      final String value = result;
      runOnUiThread(() -> {
        if (chatBench != null) chatBench.setText(value);
        toast(value);
      });
    });
  }

  private void ensureNotificationPermission() {
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
    }
  }

  private SecretVault vault() throws Exception {
    if (vault == null) vault = new SecretVault(getApplicationContext());
    return vault;
  }

  private File nodeIdentityFile() {
    return new File(getFilesDir(), "node-identity.p12");
  }

  private String displayName(Uri uri) {
    try (android.database.Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
      if (cursor != null && cursor.moveToFirst()) {
        int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
        if (index >= 0) return cursor.getString(index);
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  private String nativeBinary(String name) {
    return new File(getApplicationInfo().nativeLibraryDir, name).getAbsolutePath();
  }

  private int threads() {
    int cores = Runtime.getRuntime().availableProcessors();
    return Math.max(2, Math.min(4, cores));
  }

  private String localIpv4() {
    String best = null;
    int bestScore = -1;
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
          InetAddress address = ia.getAddress();
          if (!(address instanceof Inet4Address) || address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
          String ip = address.getHostAddress();
          if (ip == null) continue;
          int score = 0;
          if (ip.startsWith("192.168.42.")) score += 10;
          if (name.contains("wlan") || name.contains("wifi")) score += 5;
          if (name.contains("rndis") || name.contains("usb")) score += 6;
          if (name.contains("eth")) score += 3;
          if (score > bestScore) {
            bestScore = score;
            best = ip;
          }
        }
      }
    } catch (Exception ignored) {
    }
    return best;
  }

  private void appendLog(String line) {
    if (line == null) return;
    runOnUiThread(() -> {
      View current = findViewById(android.R.id.content);
      TextView log = current == null ? null : current.findViewWithTag("log");
      if (log == null) return;
      String old = log.getText().toString();
      String next = (old + line + "\n");
      if (next.length() > 12000) next = next.substring(next.length() - 12000);
      log.setText(next);
    });
  }

  private static String brief(Exception e) {
    String m = e.getMessage();
    return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
  }

  private void addBrand(LinearLayout page) {
    LinearLayout mark = row();
    mark.setGravity(Gravity.CENTER_VERTICAL);
    TextView dot = text("●", 13, ACCENT, Typeface.DEFAULT);
    mark.addView(dot);
    TextView kicker = text("  OPEN MOBILE AI STAND / 0.2", 10, ACCENT, Typeface.MONOSPACE);
    kicker.setLetterSpacing(0.14f);
    mark.addView(kicker);
    page.addView(mark);
  }

  private void addHero(LinearLayout page) {
    LinearLayout hero = card(PANEL, 28, LINE, 1);
    TextView label = text("SPLIT INFERENCE", 10, CYAN, Typeface.MONOSPACE);
    label.setLetterSpacing(0.16f);
    hero.addView(label);
    addSpace(hero, 14);
    TextView title = text("ONE MODEL.\nTWO PHONES.", 38, TEXT, Typeface.DEFAULT_BOLD);
    title.setLineSpacing(dp(2), 0.9f);
    hero.addView(title);
    addSpace(hero, 12);
    hero.addView(body("Run a local LLM across two Android phones with standard ggml-rpc inside a pinned TLS tunnel. No cloud. No account. No PC."));
    addSpace(hero, 22);
    LinearLayout diagram = row();
    diagram.setGravity(Gravity.CENTER_VERTICAL);
    TextView a = chip("PHONE A", CYAN);
    TextView bridge = text("  ↔  ", 22, ACCENT, Typeface.MONOSPACE);
    TextView b = chip("PHONE B", ACCENT);
    diagram.addView(a);
    diagram.addView(bridge);
    diagram.addView(b);
    hero.addView(diagram);
    addSpace(hero, 14);
    TextView foot = text("llama.cpp  ·  ggml-rpc  ·  TLS 1.3/1.2 + token", 11, MUTED, Typeface.MONOSPACE);
    hero.addView(foot);
    page.addView(hero);
  }

  private void addRoleCard(LinearLayout page, String label, String description, String button, boolean primary, Runnable action) {
    LinearLayout card = card(PANEL, 22, LINE, 1);
    TextView l = text(label, 10, primary ? CYAN : ACCENT, Typeface.MONOSPACE);
    l.setLetterSpacing(0.14f);
    card.addView(l);
    addSpace(card, 10);
    card.addView(body(description));
    addSpace(card, 16);
    card.addView(action(button, primary, action), matchWidth());
    page.addView(card);
  }

  private void addPairingNote(LinearLayout page) {
    LinearLayout note = card(PANEL_2, 20, 0xFF334258, 1);
    note.addView(label("HOW PAIRING WORKS", 10, MUTED));
    addSpace(note, 10);
    note.addView(body("01  Host starts a node and copies its pc1:// pair code (address + certificate fingerprint + token).\n"
        + "02  Model phone pastes the code and starts the session.\n"
        + "03  RPC rides inside TLS. Chat opens locally behind a per-session API key."));
    page.addView(note);
  }

  private void addFooter(LinearLayout page) {
    addSpace(page, 24);
    TextView f = text("TLS TUNNEL  /  PINNED IDENTITY  /  LOOPBACK-ONLY RPC  /  OPEN STAND", 9, 0xFF586779, Typeface.MONOSPACE);
    f.setLetterSpacing(0.08f);
    f.setGravity(Gravity.CENTER);
    page.addView(f);
  }

  private void addLogCard(LinearLayout page) {
    LinearLayout logCard = card(0xFF0B1119, 18, LINE, 1);
    logCard.addView(label("SESSION LOG", 10, MUTED));
    addSpace(logCard, 8);
    TextView log = text("waiting for a role...", 11, 0xFF9AA9B7, Typeface.MONOSPACE);
    log.setTag("log");
    log.setMaxLines(14);
    log.setVerticalScrollBarEnabled(true);
    log.setMovementMethod(new android.text.method.ScrollingMovementMethod());
    logCard.addView(log);
    page.addView(logCard);
  }

  private void addBack(LinearLayout page, Runnable action) {
    TextView back = text("‹  BACK", 12, MUTED, Typeface.MONOSPACE);
    back.setPadding(0, dp(4), 0, dp(18));
    back.setOnClickListener(v -> action.run());
    page.addView(back);
  }

  private void addKicker(LinearLayout page, String text, int color) {
    TextView t = text(text, 10, color, Typeface.MONOSPACE);
    t.setLetterSpacing(0.12f);
    page.addView(t);
  }

  private void addTitle(LinearLayout page, String title, int size) {
    addSpace(page, 10);
    TextView t = text(title, size, TEXT, Typeface.DEFAULT_BOLD);
    t.setLetterSpacing(-0.03f);
    page.addView(t);
    addSpace(page, 10);
  }

  private void addBody(LinearLayout page, String text) {
    page.addView(body(text));
  }

  private TextView body(String text) {
    TextView t = text(text, 14, MUTED, Typeface.DEFAULT);
    t.setLineSpacing(dp(4), 1.0f);
    return t;
  }

  private void addWarning(LinearLayout page, String text) {
    LinearLayout warning = card(0xFF201A15, 16, 0xFF5D4321, 1);
    TextView t = text("!", 12, 0xFFFFB86B, Typeface.MONOSPACE);
    warning.addView(t);
    addSpace(warning, 6);
    warning.addView(body(text));
    page.addView(warning);
  }

  private LinearLayout page() {
    ScrollView scroll = new ScrollView(this);
    scroll.setFillViewport(true);
    scroll.setBackgroundColor(BG);
    scroll.setClipToPadding(false);
    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setPadding(dp(22), dp(20), dp(22), dp(36));
    scroll.addView(page);
    page.setTag(scroll);
    return page;
  }

  private void setPage(LinearLayout page) {
    ScrollView scroll = (ScrollView) page.getTag();
    setContentView(scroll);
  }

  private LinearLayout card(int color, int radius, int stroke, int strokeWidth) {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(18), dp(18), dp(18), dp(18));
    card.setBackground(rounded(color, radius, stroke, strokeWidth));
    return card;
  }

  private GradientDrawable rounded(int color, int radius, int stroke, int strokeWidth) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(dp(radius));
    if (strokeWidth > 0) d.setStroke(dp(strokeWidth), stroke);
    return d;
  }

  private TextView chip(String label, int color) {
    TextView v = text(label, 10, color, Typeface.MONOSPACE);
    v.setGravity(Gravity.CENTER);
    v.setPadding(dp(10), dp(8), dp(10), dp(8));
    v.setBackground(rounded(0xFF0B1119, 10, color, 1));
    return v;
  }

  private TextView action(String label, boolean primary, Runnable action) {
    TextView v = text(label, 12, primary ? BG : TEXT, Typeface.DEFAULT_BOLD);
    v.setGravity(Gravity.CENTER);
    v.setPadding(dp(12), dp(13), dp(12), dp(13));
    v.setBackground(primary
        ? rounded(ACCENT, 14, ACCENT, 1)
        : rounded(PANEL_2, 14, LINE, 1));
    v.setClickable(true);
    v.setFocusable(true);
    v.setOnClickListener(x -> action.run());
    return v;
  }

  private TextView label(String text, int size, int color) {
    TextView t = text(text, size, color, Typeface.MONOSPACE);
    t.setLetterSpacing(0.1f);
    return t;
  }

  private TextView text(String text, int size, int color, Typeface typeface) {
    TextView t = new TextView(this);
    t.setText(text);
    t.setTextColor(color);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
    t.setTypeface(typeface);
    return t;
  }

  private LinearLayout row() {
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    return row;
  }

  private Space spaceView(int widthDp) {
    return spaceView(widthDp, 0, 0);
  }

  private Space spaceView(int widthDp, int heightDp, int weight) {
    Space s = new Space(this);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        widthDp > 0 ? dp(widthDp) : 0,
        heightDp > 0 ? dp(heightDp) : 0,
        weight);
    s.setLayoutParams(lp);
    return s;
  }

  private LinearLayout.LayoutParams weight() {
    return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
  }

  private LinearLayout.LayoutParams matchWidth() {
    return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  private void addSpace(LinearLayout parent, int dp) {
    Space s = new Space(this);
    s.setLayoutParams(new LinearLayout.LayoutParams(1, dp(dp)));
    parent.addView(s);
  }

  private int dp(int value) {
    return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
  }

  private void toast(String text) {
    Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
  }

  private static final class ProcessController {
    interface Listener {
      void onLine(String line);
      void onExit(int code);
    }

    private final String binary;
    private final String tag;
    private final Listener listener;
    private Process process;
    private Thread reader;
    private Thread waiter;

    ProcessController(String binary, String tag, Listener listener) {
      this.binary = binary;
      this.tag = tag;
      this.listener = listener;
    }

    boolean start(String... args) {
      try {
        List<String> command = new ArrayList<>();
        command.add(binary);
        Collections.addAll(command, args);
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("HOME", System.getProperty("user.home", "/data/local/tmp"));
        final Process proc = pb.start();
        process = proc;
        reader = new Thread(() -> {
          try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) listener.onLine(line);
          } catch (Exception ignored) {
          }
        }, tag + "-reader");
        reader.setDaemon(true);
        reader.start();
        waiter = new Thread(() -> {
          int code = -1;
          try {
            code = proc.waitFor();
          } catch (InterruptedException ignored) {
          }
          listener.onExit(code);
        }, tag + "-waiter");
        waiter.setDaemon(true);
        waiter.start();
        return true;
      } catch (Exception e) {
        listener.onLine("launch failed: " + e.getMessage());
        return false;
      }
    }

    boolean isRunning() {
      Process p = process;
      return p != null && p.isAlive();
    }

    /** Non-blocking stop: never call Process.waitFor() on the UI thread. */
    void stop() {
      final Process p = process;
      process = null;
      if (p == null) return;
      p.destroy();
      Thread t = new Thread(() -> {
        try {
          if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (InterruptedException e) {
          p.destroyForcibly();
          Thread.currentThread().interrupt();
        }
      }, tag + "-stop");
      t.setDaemon(true);
      t.start();
    }
  }
}
