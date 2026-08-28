package com.zl.ai.gladosclaw.web;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class PasswordHashing {
    private static final int ITERATIONS = 210_000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;
    private PasswordHashing() {}
    public static String hash(String password) {
        try {
            byte[] salt = new byte[SALT_BYTES]; new SecureRandom().nextBytes(salt);
            return "pbkdf2$" + ITERATIONS + "$" + b64(salt) + "$" + b64(derive(password, salt, ITERATIONS));
        } catch (Exception e) { throw new IllegalStateException("Unable to hash password", e); }
    }
    public static boolean verify(String password, String encoded) {
        if (password == null || encoded == null || !encoded.startsWith("pbkdf2$")) return false;
        try {
            String[] p = encoded.split("\\$", -1); if (p.length != 4) return false;
            byte[] actual = derive(password, Base64.getUrlDecoder().decode(p[2]), Integer.parseInt(p[1]));
            return MessageDigest.isEqual(actual, Base64.getUrlDecoder().decode(p[3]));
        } catch (Exception e) { return false; }
    }
    private static byte[] derive(String password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
    }
    private static String b64(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
}
