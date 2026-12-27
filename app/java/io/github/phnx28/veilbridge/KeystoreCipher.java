package io.github.phnx28.veilbridge;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Android Keystore AES-256-GCM encryption for secrets stored in SharedPreferences. */
final class KeystoreCipher implements Prefs.Cipher {
    private static final String ALIAS = "veilbridge_prefs_key";
    private static final String PROVIDER = "AndroidKeyStore";
    private volatile SecretKey cachedKey;

    private SecretKey key() throws Exception {
        SecretKey k = cachedKey;
        if (k != null) return k;
        synchronized (this) {
            k = cachedKey;
            if (k != null) return k;
            KeyStore ks = KeyStore.getInstance(PROVIDER);
            ks.load(null);
            KeyStore.Entry e = ks.getEntry(ALIAS, null);
            if (e instanceof KeyStore.SecretKeyEntry) {
                k = ((KeyStore.SecretKeyEntry) e).getSecretKey();
            } else {
                KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
                kg.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build());
                k = kg.generateKey();
            }
            cachedKey = k;
            return k;
        }
    }

    @Override
    public String encrypt(String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + "." + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    @Override
    public String decrypt(String encoded) throws Exception {
        int dot = encoded.indexOf('.');
        if (dot <= 0 || dot >= encoded.length() - 1) throw new IllegalArgumentException("bad ciphertext format");
        byte[] iv = Base64.decode(encoded.substring(0, dot), Base64.NO_WRAP);
        if (iv.length != 12) throw new IllegalArgumentException("bad GCM IV length");
        byte[] ct = Base64.decode(encoded.substring(dot + 1), Base64.NO_WRAP);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }
}
