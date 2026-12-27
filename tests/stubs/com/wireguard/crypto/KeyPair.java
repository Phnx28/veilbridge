package com.wireguard.crypto;
public class KeyPair {
    public static class Key { private final String b = java.util.UUID.randomUUID().toString(); public String toBase64() { return b; } }
    private final Key priv = new Key(), pub = new Key();
    public Key getPrivateKey() { return priv; }
    public Key getPublicKey() { return pub; }
}
