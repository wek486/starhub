package com.starhub.common;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** A different six-digit code for each operation and assignment. Callers enforce state and attempt limits. */
public final class HandoffCodes {
    private HandoffCodes() {}

    public static String issue(String secret,String purpose,String id,int epoch) {
        if (secret.length()<32) throw new IllegalStateException("Missing handoff secret");
        try {
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            byte[] bytes=mac.doFinal(("starhub-handoff-v1|"+purpose+"|"+id+"|"+epoch).getBytes(StandardCharsets.UTF_8));
            return String.format(Locale.ROOT,"%06d",Integer.toUnsignedLong(ByteBuffer.wrap(bytes).getInt())%1000000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean matches(String expected,String provided) {
        return provided!=null && provided.matches("[0-9]{6}") &&
                MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),provided.getBytes(StandardCharsets.US_ASCII));
    }
}
