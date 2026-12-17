package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

final class Auth {
    private static final byte[] DEMO_SECRET = "lab4-only-local-jwt-key".getBytes(StandardCharsets.UTF_8);

    static String issue(String role, String subject) {
        String content = encode(Http.bytes(Map.of("alg", "HS256", "typ", "JWT"))) + "." +
                encode(Http.bytes(Map.of("iss", "lab4-demo", "role", role, "sub", subject,
                        "exp", Instant.now().plusSeconds(3600).getEpochSecond())));
        return content + "." + encode(mac(DEMO_SECRET, content.getBytes(StandardCharsets.UTF_8)));
    }

    static String require(HttpExchange exchange, String role) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) throw unauthorized();
        String[] parts = authorization.substring(7).split("\\.", -1);
        if (parts.length != 3) throw unauthorized();
        Map<String, Object> claims;
        try {
            byte[] calculated = mac(DEMO_SECRET, (parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
            if (!MessageDigest.isEqual(calculated, Base64.getUrlDecoder().decode(parts[2]))) throw unauthorized();
            claims = Http.parse(Base64.getUrlDecoder().decode(parts[1]));
        } catch (RuntimeException e) { throw unauthorized(); }
        if (!"lab4-demo".equals(claims.get("iss")) || !(claims.get("sub") instanceof String subject)
                || !(claims.get("exp") instanceof Number expires) || expires.longValue() <= Instant.now().getEpochSecond()) {
            throw unauthorized();
        }
        if (!role.equals(claims.get("role"))) throw new Http.Error(403, "ACCESS_DENIED", "Недостаточно прав.");
        return subject;
    }

    private static Http.Error unauthorized() {
        return new Http.Error(401, "INVALID_TOKEN", "Укажите действующий учебный Bearer-токен.");
    }

    private static String encode(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    static byte[] mac(byte[] secret, byte[] bytes) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(bytes);
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
