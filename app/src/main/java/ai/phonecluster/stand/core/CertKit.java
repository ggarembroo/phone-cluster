package ai.phonecluster.stand.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Self-signed ECDSA P-256 TLS identity for the compute node and fingerprint
 * pinning for the model phone. Pure java.security / javax.net.ssl, no Android
 * imports, no third-party dependencies: the same code runs on Android
 * (Conscrypt) and on a desktop JVM (SunJSSE) for the PC smoke tests.
 */
public final class CertKit {
  private static final String ALIAS = "node";
  private static final String CN = "phone-cluster-node";
  private static final String SIG_OID = "1.2.840.10045.4.3.2"; // ecdsa-with-SHA256
  private static final String CN_OID = "2.5.4.3";
  private static final String BC_OID = "2.5.29.19";
  private static final String KU_OID = "2.5.29.15";
  private static final String EKU_OID = "2.5.29.37";
  private static final String SERVER_AUTH_OID = "1.3.6.1.5.5.7.3.1";
  private static final String[] PREFERRED_PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

  private CertKit() {
  }

  public static final class Identity {
    public final X509Certificate certificate;
    public final byte[] der;
    public final String fingerprint;
    public final SSLContext serverContext;

    Identity(X509Certificate certificate, byte[] der, String fingerprint,
        KeyStore keyStore, char[] password) throws Exception {
      this.certificate = certificate;
      this.der = der;
      this.fingerprint = fingerprint;
      KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(keyStore, password);
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
      this.serverContext = ctx;
    }
  }

  /**
   * Loads a PKCS12 identity from {@code file} or creates a fresh self-signed
   * ECDSA P-256 identity and stores it in that file.
   */
  public static Identity loadOrCreateIdentity(File file, char[] password) throws Exception {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    boolean created = false;
    PrivateKey key = null;
    X509Certificate cert;
    byte[] der;
    if (file.isFile() && file.length() > 0) {
      try (InputStream in = new FileInputStream(file)) {
        ks.load(in, password);
      }
      key = (PrivateKey) ks.getKey(ALIAS, password);
      java.security.cert.Certificate[] chain = ks.getCertificateChain(ALIAS);
      if (key == null || chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)) {
        throw new IllegalStateException("node identity keystore is incomplete");
      }
      cert = (X509Certificate) chain[0];
      der = cert.getEncoded();
    } else {
      KeyPair kp = generateEcKeyPair();
      long now = System.currentTimeMillis();
      long tenYears = 10L * 365L * 24L * 60L * 60L * 1000L;
      der = buildSelfSignedDer(kp, CN, now - 24L * 60L * 60L * 1000L, now + tenYears);
      cert = parseCertificate(der);
      ks.load(null, password);
      ks.setKeyEntry(ALIAS, kp.getPrivate(), password, new java.security.cert.Certificate[]{cert});
      File dir = file.getParentFile();
      if (dir != null && !dir.isDirectory()) dir.mkdirs();
      File tmp = new File(file.getAbsolutePath() + ".tmp");
      try (OutputStream out = new FileOutputStream(tmp)) {
        ks.store(out, password);
      }
      if (file.exists() && !file.delete()) {
        // fall through: renameTo below will fail on most platforms if the target exists
      }
      if (!tmp.renameTo(file)) {
        try (InputStream in = new FileInputStream(tmp); OutputStream out = new FileOutputStream(file)) {
          byte[] buf = new byte[8192];
          int n;
          while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
      }
      try {
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(true, true);
      } catch (Exception ignored) {
      }
      created = true;
    }
    String fp = fingerprint(der);
    Identity id = new Identity(cert, der, fp, ks, password);
    if (created) {
      // make sure the identity is actually usable for TLS before returning it
      restrictProtocols(id.serverContext);
    }
    return id;
  }

  public static KeyPair generateEcKeyPair() throws Exception {
    KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
    kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
    return kpg.generateKeyPair();
  }

  public static String fingerprint(byte[] der) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest(der));
  }

  public static X509Certificate parseCertificate(byte[] der) throws Exception {
    CertificateFactory cf = CertificateFactory.getInstance("X.509");
    return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
  }

  /**
   * Client SSLContext that accepts exactly one self-signed node certificate,
   * identified by its SHA-256 fingerprint from the pairing code (TOFU pin).
   */
  public static SSLContext pinnedClientContext(final String expectedFingerprint) throws Exception {
    final byte[] expected = PairCode.decode(expectedFingerprint);
    if (expected.length != PairCode.FINGERPRINT_BYTES) {
      throw new IllegalArgumentException("fingerprint must be 32 bytes");
    }
    X509TrustManager pin = new X509TrustManager() {
      @Override
      public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("client certificates are not accepted");
      }

      @Override
      public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        if (chain == null || chain.length == 0) {
          throw new CertificateException("node presented no certificate");
        }
        try {
          MessageDigest md = MessageDigest.getInstance("SHA-256");
          byte[] actual = md.digest(chain[0].getEncoded());
          if (!MessageDigest.isEqual(expected, actual)) {
            throw new CertificateException("node certificate does not match the pairing code fingerprint");
          }
          chain[0].checkValidity();
        } catch (CertificateException e) {
          throw e;
        } catch (Exception e) {
          throw new CertificateException("cannot verify node certificate", e);
        }
      }

      @Override
      public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
      }
    };
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(null, new TrustManager[]{pin}, new SecureRandom());
    restrictProtocols(ctx);
    return ctx;
  }

  /**
   * Keeps only TLS 1.3 / TLS 1.2 and returns the protocols this platform
   * actually supports (Android 8/9 has TLS 1.2 only, Android 10+ and JDK 17
   * support TLS 1.3 as well).
   */
  public static String[] restrictProtocols(SSLContext ctx) {
    SSLParameters supported = ctx.getSupportedSSLParameters();
    List<String> ok = new ArrayList<>();
    if (supported.getProtocols() != null) {
      for (String preferred : PREFERRED_PROTOCOLS) {
        for (String have : supported.getProtocols()) {
          if (preferred.equals(have)) {
            ok.add(preferred);
            break;
          }
        }
      }
    }
    if (ok.isEmpty()) {
      throw new IllegalStateException("platform has neither TLSv1.3 nor TLSv1.2");
    }
    return ok.toArray(new String[0]);
  }

  // ---------------------------------------------------------------------
  // Minimal DER / X.509 v3 builder (ECDSA P-256, SHA256withECDSA).
  // ---------------------------------------------------------------------

  /** Builds a DER-encoded self-signed X.509 v3 certificate for a P-256 key. */
  public static byte[] buildSelfSignedDer(KeyPair keyPair, String commonName, long notBeforeMs, long notAfterMs)
      throws Exception {
    byte[] sigAlg = der(0x30, oid(SIG_OID));
    byte[] name = der(0x30, der(0x31, der(0x30, oid(CN_OID), der(0x0C, commonName.getBytes(StandardCharsets.UTF_8)))));
    byte[] validity = der(0x30, generalizedTime(notBeforeMs), generalizedTime(notAfterMs));
    byte[] spki = keyPair.getPublic().getEncoded();

    byte[] serial = new byte[16];
    new SecureRandom().nextBytes(serial);
    serial[0] = (byte) ((serial[0] & 0x7F) | 0x01);

    byte[] basicConstraints = der(0x30, oid(BC_OID), der(0x01, new byte[]{(byte) 0xFF}), octetString(der(0x30)));
    // keyUsage digitalSignature (bit 0), critical
    byte[] keyUsage = der(0x30, oid(KU_OID), der(0x01, new byte[]{(byte) 0xFF}),
        octetString(der(0x03, new byte[]{0x07, (byte) 0x80})));
    byte[] extKeyUsage = der(0x30, oid(EKU_OID), octetString(der(0x30, oid(SERVER_AUTH_OID))));
    byte[] extensions = der(0xA3, der(0x30, basicConstraints, keyUsage, extKeyUsage));

    byte[] tbs = der(0x30,
        der(0xA0, integer(new byte[]{0x02})),
        integer(serial),
        sigAlg,
        name,
        validity,
        name,
        spki,
        extensions);

    Signature signer = Signature.getInstance("SHA256withECDSA");
    signer.initSign(keyPair.getPrivate());
    signer.update(tbs);
    byte[] signature = signer.sign();
    return der(0x30, tbs, sigAlg, der(0x03, concat(new byte[]{0x00}, signature)));
  }

  private static byte[] generalizedTime(long millis) {
    SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    return tlv(0x18, fmt.format(new Date(millis)).getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] integer(byte[] unsignedBigEndian) {
    return tlv(0x02, unsignedBigEndian);
  }

  private static byte[] octetString(byte[] content) {
    return tlv(0x04, content);
  }

  private static byte[] oid(String dotted) {
    String[] parts = dotted.split("\\.");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    long first = Long.parseLong(parts[0]) * 40L + Long.parseLong(parts[1]);
    writeBase128(out, first);
    for (int i = 2; i < parts.length; i++) {
      writeBase128(out, Long.parseLong(parts[i]));
    }
    return tlv(0x06, out.toByteArray());
  }

  private static void writeBase128(ByteArrayOutputStream out, long value) {
    int groups = 1;
    for (long v = value >>> 7; v > 0; v >>>= 7) groups++;
    for (int i = groups - 1; i >= 0; i--) {
      int b = (int) ((value >>> (7 * i)) & 0x7F);
      if (i > 0) b |= 0x80;
      out.write(b);
    }
  }

  private static byte[] der(int tag, byte[]... parts) {
    return tlv(tag, concat(parts));
  }

  private static byte[] concat(byte[]... parts) {
    int len = 0;
    for (byte[] p : parts) len += p.length;
    byte[] out = new byte[len];
    int off = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, off, p.length);
      off += p.length;
    }
    return out;
  }

  private static byte[] tlv(int tag, byte[] content) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
    out.write(tag & 0xFF);
    int len = content.length;
    if (len < 128) {
      out.write(len);
    } else {
      int bytes = 0;
      for (int v = len; v > 0; v >>>= 8) bytes++;
      out.write(0x80 | bytes);
      for (int i = bytes - 1; i >= 0; i--) {
        out.write((len >>> (8 * i)) & 0xFF);
      }
    }
    out.write(content, 0, content.length);
    return out.toByteArray();
  }
}
