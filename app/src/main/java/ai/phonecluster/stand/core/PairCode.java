package ai.phonecluster.stand.core;

import java.net.URI;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Strict parser/formatter for the v0.2 pairing code:
 *
 *   pc1://<ipv4>:<port>?fp=<base64url(sha256(cert DER))>&t=<base64url(16-byte token)>
 *
 * The code is a bearer credential: it contains both the pinned TLS identity of
 * the node and the pre-shared token used for the mutual HMAC handshake inside
 * the TLS channel. Never log {@link #format()}; {@link #toString()} is redacted.
 */
public final class PairCode {
  public static final String SCHEME = "pc1";
  public static final String SERVICE_TYPE = "_kruko-cluster._tcp.";
  public static final int TOKEN_BYTES = 16;
  public static final int FINGERPRINT_BYTES = 32;
  public static final int MAX_ENDPOINTS = 4;

  private static final Pattern IPV4 = Pattern.compile(
      "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");
  private static final SecureRandom RNG = new SecureRandom();

  public final String host;
  public final int port;
  public final String fp;
  public final String token;

  private PairCode(String host, int port, String fp, String token) {
    this.host = host;
    this.port = port;
    this.fp = fp;
    this.token = token;
  }

  public static PairCode create(String host, int port, String fp, String token) {
    if (host == null || !IPV4.matcher(host).matches()) {
      throw new IllegalArgumentException("pair code host must be an IPv4 address");
    }
    if (port < 1 || port > 65535) {
      throw new IllegalArgumentException("pair code port is out of range");
    }
    checkB64("fp", fp, FINGERPRINT_BYTES);
    checkB64("token", token, TOKEN_BYTES);
    return new PairCode(host, port, fp, token);
  }

  public static String newToken() {
    byte[] raw = new byte[TOKEN_BYTES];
    RNG.nextBytes(raw);
    return encode(raw);
  }

  public static String encode(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  public static byte[] decode(String value) {
    try {
      return Base64.getUrlDecoder().decode(value);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("pair code is not valid base64url");
    }
  }

  private static void checkB64(String name, String value, int bytes) {
    if (value == null) throw new IllegalArgumentException("pair code is missing " + name);
    byte[] raw = decode(value);
    if (raw.length != bytes) {
      throw new IllegalArgumentException("pair code " + name + " must be " + bytes + " bytes");
    }
    if (!encode(raw).equals(value)) {
      throw new IllegalArgumentException("pair code " + name + " is not canonical base64url");
    }
  }

  public byte[] tokenBytes() {
    return decode(token);
  }

  public byte[] fpBytes() {
    return decode(fp);
  }

  /**
   * Human-oriented host:port without any secret. Safe for logs.
   */
  public String endpoint() {
    return host + ":" + port;
  }

  /**
   * Redacted single-line form. Safe for logs and UI listings.
   */
  public String redacted() {
    return SCHEME + "://" + host + ":" + port + "?fp=" + fp.substring(0, 8) + "..&t=***";
  }

  @Override
  public String toString() {
    return redacted();
  }

  public String format() {
    return SCHEME + "://" + host + ":" + port + "?fp=" + fp + "&t=" + token;
  }

  public static PairCode parse(String raw) {
    if (raw == null) throw new IllegalArgumentException("pair code is empty");
    String s = raw.trim();
    if (s.isEmpty()) throw new IllegalArgumentException("pair code is empty");
    if (!s.toLowerCase(Locale.US).startsWith(SCHEME + "://")) {
      throw new IllegalArgumentException("pair code must start with pc1://");
    }
    URI uri;
    try {
      uri = URI.create(s);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("pair code is not a valid URI");
    }
    if (!SCHEME.equalsIgnoreCase(uri.getScheme())) {
      throw new IllegalArgumentException("pair code must use the pc1 scheme");
    }
    if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
      throw new IllegalArgumentException("pair code must not contain userinfo or a fragment");
    }
    String path = uri.getRawPath();
    if (path != null && !path.isEmpty() && !"/".equals(path)) {
      throw new IllegalArgumentException("pair code must not contain a path");
    }
    String authority = uri.getRawAuthority();
    if (authority == null) throw new IllegalArgumentException("pair code has no host");
    int colon = authority.lastIndexOf(':');
    if (colon <= 0 || colon != authority.indexOf(':')) {
      throw new IllegalArgumentException("pair code must be pc1://<ipv4>:<port>?...");
    }
    String host = authority.substring(0, colon);
    String portText = authority.substring(colon + 1);
    int port;
    try {
      port = Integer.parseInt(portText);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("pair code port is not a number");
    }
    if (!IPV4.matcher(host).matches()) {
      throw new IllegalArgumentException("pair code host must be an IPv4 address");
    }
    String query = uri.getRawQuery();
    if (query == null || query.isEmpty()) throw new IllegalArgumentException("pair code has no fp/token");
    Map<String, String> params = new LinkedHashMap<>();
    for (String pair : query.split("&")) {
      int eq = pair.indexOf('=');
      if (eq <= 0 || eq != pair.lastIndexOf('=')) {
        throw new IllegalArgumentException("pair code query is malformed");
      }
      String key = pair.substring(0, eq);
      String value = pair.substring(eq + 1);
      if (!"fp".equals(key) && !"t".equals(key)) {
        throw new IllegalArgumentException("pair code has an unknown parameter: " + key);
      }
      if (params.put(key, value) != null) {
        throw new IllegalArgumentException("pair code repeats a parameter: " + key);
      }
    }
    if (!params.containsKey("fp") || !params.containsKey("t")) {
      throw new IllegalArgumentException("pair code must contain both fp and t");
    }
    return create(host, port, params.get("fp"), params.get("t"));
  }

  /**
   * Parses one or more codes separated by whitespace, commas or semicolons.
   * Order is preserved and later used for failover (first code is primary).
   */
  public static List<PairCode> parseList(String raw) {
    if (raw == null) throw new IllegalArgumentException("pair code is empty");
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) throw new IllegalArgumentException("pair code is empty");
    String[] parts = trimmed.split("[\\s,;]+");
    List<PairCode> out = new ArrayList<>();
    for (String part : parts) {
      if (part.isEmpty()) continue;
      if (out.size() >= MAX_ENDPOINTS) {
        throw new IllegalArgumentException("too many pair codes (max " + MAX_ENDPOINTS + ")");
      }
      out.add(parse(part));
    }
    if (out.isEmpty()) throw new IllegalArgumentException("pair code is empty");
    return out;
  }
}
