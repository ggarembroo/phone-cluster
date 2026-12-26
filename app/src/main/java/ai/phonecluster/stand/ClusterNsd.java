package ai.phonecluster.stand;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Minimal NSD/mDNS helper on top of android.net.nsd.NsdManager.
 *
 * Service type: _kruko-cluster._tcp.  TXT: fp=<cert sha256 b64url>, v=1.
 * Only the public certificate fingerprint is advertised; the pairing token is
 * never published over mDNS. Discovery is a convenience on top of manual pair
 * code paste; full pairing still requires the pair code (which carries t=...).
 */
final class ClusterNsd {
  interface LogSink {
    void onLog(String line);
  }

  interface DiscoveryListener {
    void onNode(String host, int port, String fingerprint, String serviceName);
    void onLog(String line);
  }

  private static final String TAG = "ClusterNsd";
  private static final String SERVICE_TYPE = "_kruko-cluster._tcp.";

  private final Context context;
  private final NsdManager nsd;
  private final WifiManager.MulticastLock multicastLock;
  private NsdManager.RegistrationListener registrationListener;
  private NsdManager.DiscoveryListener discoveryListener;

  ClusterNsd(Context context) {
    this.context = context.getApplicationContext();
    this.nsd = (NsdManager) this.context.getSystemService(Context.NSD_SERVICE);
    WifiManager wm = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    WifiManager.MulticastLock lock = null;
    if (wm != null) {
      try {
        lock = wm.createMulticastLock("phonecluster:mdns");
        lock.setReferenceCounted(false);
      } catch (Exception e) {
        lock = null;
      }
    }
    this.multicastLock = lock;
  }

  void register(String instanceName, int port, String fingerprint, final LogSink log) {
    if (nsd == null) {
      log.onLog("nsd: unavailable on this device");
      return;
    }
    unregister();
    try {
      NsdServiceInfo info = new NsdServiceInfo();
      info.setServiceName(instanceName);
      info.setServiceType(SERVICE_TYPE);
      info.setPort(port);
      info.setAttribute("fp", fingerprint);
      info.setAttribute("v", "1");
      registrationListener = new NsdManager.RegistrationListener() {
        @Override
        public void onServiceRegistered(NsdServiceInfo registered) {
          log.onLog("nsd: registered " + registered.getServiceName() + " (" + SERVICE_TYPE + ")");
        }

        @Override
        public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
          log.onLog("nsd: registration failed, code " + errorCode);
        }

        @Override
        public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
        }

        @Override
        public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
          log.onLog("nsd: unregistration failed, code " + errorCode);
        }
      };
      nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener);
    } catch (Exception e) {
      registrationListener = null;
      log.onLog("nsd: register error: " + brief(e));
    }
  }

  void unregister() {
    if (nsd == null || registrationListener == null) return;
    try {
      nsd.unregisterService(registrationListener);
    } catch (Exception e) {
      Log.w(TAG, "unregisterService: " + e);
    }
    registrationListener = null;
  }

  @SuppressWarnings("deprecation")
  void discover(final DiscoveryListener listener) {
    if (nsd == null) {
      listener.onLog("nsd: unavailable on this device");
      return;
    }
    stopDiscovery();
    acquireMulticast();
    try {
      discoveryListener = new NsdManager.DiscoveryListener() {
        @Override
        public void onDiscoveryStarted(String regType) {
          listener.onLog("nsd: discovery started for " + regType);
        }

        @Override
        public void onServiceFound(NsdServiceInfo service) {
          if (service == null || !SERVICE_TYPE.equals(service.getServiceType())) return;
          try {
            nsd.resolveService(service, new NsdManager.ResolveListener() {
              @Override
              public void onResolveFailed(NsdServiceInfo failed, int errorCode) {
                listener.onLog("nsd: resolve failed, code " + errorCode);
              }

              @Override
              public void onServiceResolved(NsdServiceInfo resolved) {
                String host = resolved.getHost() == null ? null : resolved.getHost().getHostAddress();
                String fp = null;
                Map<String, byte[]> attrs = resolved.getAttributes();
                if (attrs != null && attrs.get("fp") != null) {
                  fp = new String(attrs.get("fp"), StandardCharsets.US_ASCII);
                }
                listener.onNode(host, resolved.getPort(), fp, resolved.getServiceName());
              }
            });
          } catch (Exception e) {
            listener.onLog("nsd: resolve error: " + brief(e));
          }
        }

        @Override
        public void onServiceLost(NsdServiceInfo service) {
        }

        @Override
        public void onDiscoveryStopped(String serviceType) {
        }

        @Override
        public void onStartDiscoveryFailed(String serviceType, int errorCode) {
          listener.onLog("nsd: start discovery failed, code " + errorCode);
          try {
            nsd.stopServiceDiscovery(this);
          } catch (Exception ignored) {
          }
        }

        @Override
        public void onStopDiscoveryFailed(String serviceType, int errorCode) {
          listener.onLog("nsd: stop discovery failed, code " + errorCode);
        }
      };
      nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
    } catch (Exception e) {
      discoveryListener = null;
      releaseMulticast();
      listener.onLog("nsd: discovery error: " + brief(e));
    }
  }

  void stopDiscovery() {
    if (nsd != null && discoveryListener != null) {
      try {
        nsd.stopServiceDiscovery(discoveryListener);
      } catch (Exception ignored) {
      }
    }
    discoveryListener = null;
    releaseMulticast();
  }

  private void acquireMulticast() {
    if (multicastLock == null) return;
    try {
      if (!multicastLock.isHeld()) multicastLock.acquire();
    } catch (Exception ignored) {
    }
  }

  private void releaseMulticast() {
    if (multicastLock == null) return;
    try {
      if (multicastLock.isHeld()) multicastLock.release();
    } catch (Exception ignored) {
    }
  }

  private static String brief(Exception e) {
    String m = e.getMessage();
    return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
  }
}
