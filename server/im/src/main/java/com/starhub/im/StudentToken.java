package com.starhub.im;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Verifies the student access token issued by Core, exactly as the marketing service does: HS256
 * signature, issuer, audience, expiry, and that the device session (starhub:v2:sid:*) still exists in
 * Core's Redis. No login, refresh or session store of its own: logout and device removal in Core
 * apply here. Identity never comes from request headers or message bodies.
 */
@Component
public class StudentToken {
    public record Student(long userId, String sid) {}

    static final String SESSION_PREFIX = "starhub:v2:sid:";
    private final byte[] key;
    private final Function<String, String> sessionOwner;

    @Autowired
    StudentToken(@Value("${STARHUB_JWT_KEY}") String secret, StringRedisTemplate redis) {
        this(secret, sid -> (String) redis.opsForHash().get(SESSION_PREFIX + sid, "uid"));
    }

    StudentToken(String secret, Function<String, String> sessionOwner) {
        key = secret.getBytes(StandardCharsets.UTF_8);
        if (key.length < 32) throw new IllegalStateException("STARHUB_JWT_KEY too short");
        this.sessionOwner = sessionOwner;
    }

    /** Returns null when the token is invalid. Redis failures propagate and become 503. */
    Student verify(String token) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(new MACVerifier(key))) return null;
            var claims = jwt.getJWTClaimsSet();
            if (!"starhub-core".equals(claims.getIssuer()) || claims.getAudience() == null
                    || !claims.getAudience().contains("student") || claims.getExpirationTime() == null
                    || !claims.getExpirationTime().after(new Date())) return null;
            String sid = claims.getStringClaim("sid");
            String subject = claims.getSubject();
            if (sid == null || subject == null || !subject.matches("[1-9][0-9]{0,18}")) return null;
            if (!subject.equals(sessionOwner.apply(sid))) return null;
            return new Student(Long.parseLong(subject), sid);
        } catch (java.text.ParseException | JOSEException | IllegalArgumentException invalid) {
            return null;
        }
    }
}
