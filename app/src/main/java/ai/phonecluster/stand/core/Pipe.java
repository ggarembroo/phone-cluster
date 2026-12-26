package ai.phonecluster.stand.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Byte-transparent bidirectional relay used by the TLS tunnel and API-key proxy. */
public final class Pipe {
  private Pipe() {
  }

  /**
   * Relays bytes between two sockets until either side closes or fails, then
   * closes both sockets. Blocks the calling thread until the relay is over.
   */
  public static void relay(final Socket a, final Socket b, String name) {
    try {
      final InputStream aIn = a.getInputStream();
      final OutputStream aOut = a.getOutputStream();
      final InputStream bIn = b.getInputStream();
      final OutputStream bOut = b.getOutputStream();
      relayStreams(aIn, aOut, bIn, bOut,
          () -> closeQuietly(a), () -> closeQuietly(b), name);
    } catch (IOException e) {
      closeQuietly(a);
      closeQuietly(b);
    }
  }

  /**
   * Same as {@link #relay} for streams that are not directly socket streams
   * (for example a BufferedInputStream that already read the HTTP headers).
   */
  public static void relayStreams(final InputStream aIn, final OutputStream aOut,
      final InputStream bIn, final OutputStream bOut,
      final Runnable closeA, final Runnable closeB, String name) {
    final CountDownLatch done = new CountDownLatch(1);
    final AtomicBoolean closed = new AtomicBoolean(false);
    Runnable closeOnce = () -> {
      if (closed.compareAndSet(false, true)) {
        closeQuietly(closeA);
        closeQuietly(closeB);
        done.countDown();
      }
    };
    // aIn/aOut belong to socket A, bIn/bOut belong to socket B:
    // bytes from A go to B and bytes from B go to A.
    Thread up = new Thread(() -> copy(aIn, bOut, closeOnce), name + "-a2b");
    Thread down = new Thread(() -> copy(bIn, aOut, closeOnce), name + "-b2a");
    up.setDaemon(true);
    down.setDaemon(true);
    up.start();
    down.start();
    try {
      done.await();
      up.join(500);
      down.join(500);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      if (closed.compareAndSet(false, true)) {
        closeQuietly(closeA);
        closeQuietly(closeB);
      }
    }
    // unblock a possibly still blocked counterpart thread
    closeQuietly(closeA);
    closeQuietly(closeB);
  }

  private static void copy(InputStream in, OutputStream out, Runnable onDone) {
    byte[] buf = new byte[64 * 1024];
    try {
      int n;
      while ((n = in.read(buf)) != -1) {
        out.write(buf, 0, n);
        out.flush();
      }
    } catch (Exception ignored) {
    } finally {
      onDone.run();
    }
  }

  interface CloseAction {
    void run();
  }

  private static void closeQuietly(Runnable close) {
    if (close == null) return;
    try {
      close.run();
    } catch (Exception ignored) {
    }
  }

  public static void closeQuietly(Socket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (Exception ignored) {
    }
  }
}
