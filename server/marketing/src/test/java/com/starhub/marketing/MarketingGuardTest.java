package com.starhub.marketing;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MarketingGuardTest {
    private static final String KEY = "0123456789abcdef0123456789abcdef";

    private static String token(String key, String subject, String sid, String audience, Instant expires) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(subject).issuer("starhub-core").audience(audience)
            .claim("sid", sid).issueTime(new Date()).expirationTime(Date.from(expires)).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(key.getBytes()));
        return jwt.serialize();
    }

    @Test void onlyHealthIsPublic() {
        assertEquals(MarketingGuard.Access.PUBLIC, MarketingGuard.classify("GET", "/api/v1/marketing/health"));
        assertEquals(MarketingGuard.Access.PROTECTED, MarketingGuard.classify("POST", "/api/v1/marketing/health"));
        assertEquals(MarketingGuard.Access.PROTECTED, MarketingGuard.classify("GET", "/api/v1/marketing/campaigns"));
        assertEquals(MarketingGuard.Access.PROTECTED, MarketingGuard.classify("GET", "/api/v1/marketing/health/x"));
        assertEquals(MarketingGuard.Access.NOT_FOUND, MarketingGuard.classify("GET", "/actuator/env"));
        assertEquals(MarketingGuard.Access.NOT_FOUND, MarketingGuard.classify("GET", "/api/v1/listings"));
        assertEquals(MarketingGuard.Access.INTERNAL, MarketingGuard.classify("POST", "/internal/marketing/campaigns/1/warmup"));
        assertEquals(MarketingGuard.Access.NOT_FOUND, MarketingGuard.classify("GET", "/internal/admin/listings"));
        assertEquals(MarketingGuard.Access.PROTECTED, MarketingGuard.classify("POST", "/api/v1/merchant/vouchers/redeem"));
        assertEquals(MarketingGuard.Access.PROTECTED, MarketingGuard.classify("GET", "/api/v1/merchant/me"));
        assertEquals(MarketingGuard.Access.NOT_FOUND, MarketingGuard.classify("GET", "/api/v1/merchantx"));
    }

    @Test void internalCommandsNeedKeyAndOperator() {
        byte[] key = KEY.getBytes();
        assertTrue(MarketingGuard.internal(key, KEY, "1"));
        assertFalse(MarketingGuard.internal(key, KEY, null), "operator is required");
        assertFalse(MarketingGuard.internal(key, KEY, "0"));
        assertFalse(MarketingGuard.internal(key, KEY, "1 OR 1"));
        assertFalse(MarketingGuard.internal(key, "ffffffffffffffffffffffffffffffff", "1"));
        assertFalse(MarketingGuard.internal(key, null, "1"));
        assertFalse(MarketingGuard.internal(null, KEY, "1"), "no configured key keeps the API closed");
    }

    @Test void acceptsOnlyLiveCoreSessions() throws Exception {
        var sessions = Map.of("sid-1", "1");
        var verifier = new StudentToken(KEY, sessions::get);
        Instant later = Instant.now().plusSeconds(60);
        assertEquals(new StudentToken.Student(1, "sid-1"), verifier.verify(token(KEY, "1", "sid-1", "student", later)));
        assertNull(verifier.verify(token(KEY, "1", "sid-2", "student", later)), "logged out or removed device");
        assertNull(verifier.verify(token(KEY, "2", "sid-1", "student", later)), "session belongs to someone else");
        assertNull(verifier.verify(token(KEY, "1", "sid-1", "admin", later)), "wrong audience");
        assertNull(verifier.verify(token(KEY, "1", "sid-1", "student", Instant.now().minusSeconds(1))), "expired");
        assertNull(verifier.verify(token("ffffffffffffffffffffffffffffffff", "1", "sid-1", "student", later)), "forged");
        assertNull(verifier.verify("not-a-token"));
        String unsigned = new PlainJWT(new JWTClaimsSet.Builder().subject("1").issuer("starhub-core")
            .audience("student").claim("sid", "sid-1").expirationTime(Date.from(later)).build()).serialize();
        assertNull(verifier.verify(unsigned), "alg none");
        assertThrows(IllegalStateException.class, () -> new StudentToken("short", sid -> null));
    }
}
