package ai.phonecluster.stand.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Mutual token handshake that runs inside the pinned TLS channel before any
 * ggml-rpc byte is relayed.
 *
 * <pre>
 * client -> server: "PC1" | ver=1 | kind | cnonce[16]
 * server -> client: snonce[16] | HMAC-SHA256(token, "pc1-server" | cnonce | snonce)
 * client -> server: HMAC-SHA256(token, "pc1-client" | cnonce | snonce)
 * kind 0: raw ggml-rpc bytes are piped both ways until close
 * kind 1: server answers "PONG" and closes (health probe, does not touch RPC)
 * </pre>
 *
 * The token itself never goes on the wire. TLS authenticates the node via the
 * certificate fingerprint in {@link PairCode}; the HMAC proves both sides hold
 * the token and the nonces make captured handshakes useless for replay.
 */
public final class TunnelAuth {
  public static final int KIND_RPC = 0;
  public static final int KIND_PING = 1;
  public static final int NONCE_BYTES = 16;
  public static final int MAC_BYTES = 32;

  private static final byte[] MAGIC = {'P', 'C', '1'};
  private static final int VERSION = 1;
  private static final byte[] PONG = {'P', 'O', 'N', 'G'};
  private static final byte[] LABEL_SERVER = "pc1-server".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
  private static final byte[] LABEL_CLIENT = "pc1-client".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
  private static final SecureRandom RNG = new SecureRandom();

  private TunnelAuth() {
  }

  static byte[] nonce() {
    byte[] n = new byte[NONCE_BYTES];
    RNG.nextBytes(n);
    return n;
  }

  static byte[] mac(byte[] token, byte[] label, byte[] cnonce, byte[] snonce) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(token, "HmacSHA256"));
      mac.update(label);
      mac.update(cnonce);
      mac.update(snonce);
      return mac.doFinal();
    } catch (Exception e) {
      throw new IllegalStateException("HmacSHA256 unavailable", e);
    }
  }

  /**
   * Server side of the handshake. Returns the requested kind (RPC or PING).
   * Throws IOException if the peer is not authenticated or speaks another
   * protocol version.
   */
  public static int serverAuth(InputStream in, OutputStream out, byte[] token) throws IOException {
    byte[] hello = readExact(in, MAGIC.length + 1 + 1 + NONCE_BYTES);
    for (int i = 0; i < MAGIC.length; i++) {
      if (hello[i] != MAGIC[i]) throw new IOException("not a pc1 tunnel client");
    }
    int ver = hello[MAGIC.length] & 0xFF;
    if (ver != VERSION) throw new IOException("unsupported tunnel version " + ver);
    int kind = hello[MAGIC.length + 1] & 0xFF;
    if (kind != KIND_RPC && kind != KIND_PING) throw new IOException("unknown tunnel kind " + kind);
    byte[] cnonce = Arrays.copyOfRange(hello, MAGIC.length + 2, hello.length);
    byte[] snonce = nonce();
    byte[] serverProof = mac(token, LABEL_SERVER, cnonce, snonce);
    out.write(snonce);
    out.write(serverProof);
    out.flush();

    byte[] clientProof = readExact(in, MAC_BYTES);
    byte[] expected = mac(token, LABEL_CLIENT, cnonce, snonce);
    if (!MessageDigest.isEqual(clientProof, expected)) {
      throw new IOException("pairing token rejected");
    }
    return kind;
  }

  /**
   * Client side of the handshake: verifies that the node knows the token,
   * then proves that the client knows it as well.
   */
  public static void clientAuth(InputStream in, OutputStream out, byte[] token, int kind) throws IOException {
    if (kind != KIND_RPC && kind != KIND_PING) throw new IllegalArgumentException("bad kind");
    byte[] cnonce = nonce();
    byte[] hello = new byte[MAGIC.length + 2 + NONCE_BYTES];
    System.arraycopy(MAGIC, 0, hello, 0, MAGIC.length);
    hello[MAGIC.length] = (byte) VERSION;
    hello[MAGIC.length + 1] = (byte) kind;
    System.arraycopy(cnonce, 0, hello, MAGIC.length + 2, NONCE_BYTES);
    out.write(hello);
    out.flush();

    byte[] reply = readExact(in, NONCE_BYTES + MAC_BYTES);
    byte[] snonce = Arrays.copyOfRange(reply, 0, NONCE_BYTES);
    byte[] serverProof = Arrays.copyOfRange(reply, NONCE_BYTES, reply.length);
    byte[] expectedServer = mac(token, LABEL_SERVER, cnonce, snonce);
    if (!MessageDigest.isEqual(serverProof, expectedServer)) {
      throw new IOException("node failed token proof");
    }
    out.write(mac(token, LABEL_CLIENT, cnonce, snonce));
    out.flush();
  }

  public static void writePong(OutputStream out) throws IOException {
    out.write(PONG);
    out.flush();
  }

  public static void readPong(InputStream in) throws IOException {
    byte[] pong = readExact(in, PONG.length);
    if (!Arrays.equals(pong, PONG)) throw new IOException("bad PONG");
  }

  static byte[] readExact(InputStream in, int len) throws IOException {
    byte[] buf = new byte[len];
    int off = 0;
    while (off < len) {
      int n = in.read(buf, off, len - off);
      if (n < 0) throw new EOFException("tunnel closed during handshake");
      off += n;
    }
    return buf;
  }
}
