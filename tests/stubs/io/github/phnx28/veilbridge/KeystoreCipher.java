package io.github.phnx28.veilbridge;
/** Test stub: unit tests inject Prefs.Cipher so production KeystoreCipher is never constructed. */
final class KeystoreCipher implements Prefs.Cipher {
    public String encrypt(String plain) throws Exception { throw new AssertionError("production KeystoreCipher must not be used in tests"); }
    public String decrypt(String encoded) throws Exception { throw new AssertionError("production KeystoreCipher must not be used in tests"); }
}
