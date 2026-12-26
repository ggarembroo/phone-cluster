package ai.phonecluster.stand;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Small at-rest wrapper for app secrets (pairing token, PKCS12 password).
 * Values are sealed with a non-exportable AES-256-GCM key that lives in
 * AndroidKeyStore and only the ciphertext is written to SharedPreferences.
 */
final class SecretVault {
  private static final String KEYSTORE = "AndroidKeyStore";
  private static final String ALIAS = "phonecluster.vault.v1";
  private static final String PREFS = "phonecluster_vault";
  private static final String PREFIX = "v1.";
  private static final int IV_BYTES = 12;
  private static final int TAG_BITS = 128;
  private static final int GCM_TAG_BYTES = TAG_BITS / 8;

  private final SharedPreferences prefs;
  private final SecretKey key;

  SecretVault(Context context) throws Exception {
    Context app = context.getApplicationContext();
    prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    KeyStore ks = KeyStore.getInstance(KEYSTORE);
    ks.load(null);
    if (!ks.containsAlias(ALIAS)) {
      KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
      kg.init(new KeyGenParameterSpec.Builder(ALIAS,
          KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
          .setKeySize(256)
          .setRandomizedEncryptionRequired(true)
          .build());
      kg.generateKey();
    }
    key = (SecretKey) ks.getKey(ALIAS, null);
    if (key == null) throw new IllegalStateException("AndroidKeyStore key is unavailable");
  }

  /**
   * Returns a persistent secret as unpadded base64url (canonical form used by
   * {@link ai.phonecluster.stand.core.PairCode}), creating it on first use.
   */
  String getOrCreate(String name, int bytes) throws Exception {
    String stored = prefs.getString(name, null);
    if (stored != null) {
      try {
        byte[] plain = unseal(stored);
        if (plain.length == bytes) {
          return Base64.encodeToString(plain, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
        }
      } catch (Exception ignored) {
        // corrupted or key rotated: fall through and regenerate
      }
    }
    byte[] fresh = new byte[bytes];
    new SecureRandom().nextBytes(fresh);
    prefs.edit().putString(name, seal(fresh)).apply();
    return Base64.encodeToString(fresh, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
  }

  private String seal(byte[] plain) throws Exception {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, key);
    byte[] iv = cipher.getIV();
    if (iv == null || iv.length != IV_BYTES) throw new IllegalStateException("unexpected GCM IV");
    byte[] ct = cipher.doFinal(plain);
    byte[] out = new byte[iv.length + ct.length];
    System.arraycopy(iv, 0, out, 0, iv.length);
    System.arraycopy(ct, 0, out, iv.length, ct.length);
    return PREFIX + Base64.encodeToString(out, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
  }

  private byte[] unseal(String stored) throws Exception {
    if (!stored.startsWith(PREFIX)) throw new IllegalArgumentException("unknown vault format");
    byte[] all = Base64.decode(stored.substring(PREFIX.length()), Base64.URL_SAFE);
    if (all.length < IV_BYTES + GCM_TAG_BYTES) throw new IllegalArgumentException("vault value is too short");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES));
    return cipher.doFinal(all, IV_BYTES, all.length - IV_BYTES);
  }
}
