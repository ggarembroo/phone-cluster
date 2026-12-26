package ai.phonecluster.stand;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service of type connectedDevice that keeps the phone alive while
 * it hosts a node or runs a model session: PARTIAL_WAKE_LOCK + Wi-Fi lock +
 * an ongoing notification with a Stop action. Started only from a visible
 * Activity (Android 12+ forbids background FGS starts).
 */
public final class ClusterService extends Service {
  private static final String CHANNEL_ID = "phonecluster.role";
  private static final int NOTIFICATION_ID = 4101;
  private static final String ACTION_STOP = "ai.phonecluster.stand.action.STOP_ROLE";
  private static final String EXTRA_TEXT = "text";

  private PowerManager.WakeLock wakeLock;
  private WifiManager.WifiLock wifiLock;

  static void start(Context context, String text) {
    Intent intent = new Intent(context, ClusterService.class)
        .putExtra(EXTRA_TEXT, text);
    try {
      context.startForegroundService(intent);
    } catch (RuntimeException e) {
      // Android 12+ can refuse a foreground-service start if the app went to
      // the background; never crash the session because of the notification.
      android.util.Log.w("ClusterService", "startForegroundService refused: " + e);
    }
  }

  static void stop(Context context) {
    context.stopService(new Intent(context, ClusterService.class));
  }

  @Override
  public void onCreate() {
    super.onCreate();
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (nm != null) {
      nm.createNotificationChannel(new NotificationChannel(
          CHANNEL_ID, "Cluster role", NotificationManager.IMPORTANCE_LOW));
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && ACTION_STOP.equals(intent.getAction())) {
      stopForeground(STOP_FOREGROUND_REMOVE);
      stopSelf();
      return START_NOT_STICKY;
    }
    String text = intent == null ? null : intent.getStringExtra(EXTRA_TEXT);
    if (text == null || text.isEmpty()) text = "Role running";
    acquireLocks();
    Notification notification = buildNotification(text);
    if (Build.VERSION.SDK_INT >= 29) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
    } else {
      startForeground(NOTIFICATION_ID, notification);
    }
    return START_NOT_STICKY;
  }

  @Override
  public void onDestroy() {
    releaseLocks();
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  private void acquireLocks() {
    try {
      if (wakeLock == null) {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
          wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonecluster:role");
          wakeLock.setReferenceCounted(false);
        }
      }
      if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();

      if (wifiLock == null) {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
          int mode = Build.VERSION.SDK_INT >= 29
              ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
              : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
          wifiLock = wm.createWifiLock(mode, "phonecluster:wifi");
          wifiLock.setReferenceCounted(false);
        }
      }
      if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
    } catch (Exception ignored) {
      // Foreground service still keeps the process alive even if a vendor ROM
      // refuses one of the locks.
    }
  }

  private void releaseLocks() {
    try {
      if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    } catch (Exception ignored) {
    }
    try {
      if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    } catch (Exception ignored) {
    }
    wakeLock = null;
    wifiLock = null;
  }

  private Notification buildNotification(String text) {
    Intent open = new Intent(this, MainActivity.class)
        .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    PendingIntent stopIntent = PendingIntent.getService(this, 1,
        new Intent(this, ClusterService.class).setAction(ACTION_STOP),
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Icon stopIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel);
    return new Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_launcher)
        .setContentTitle("Phone Cluster")
        .setContentText(text)
        .setContentIntent(contentIntent)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .addAction(new Notification.Action.Builder(stopIcon, "Stop", stopIntent).build())
        .build();
  }
}
