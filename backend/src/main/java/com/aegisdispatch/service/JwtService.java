package com.aegisdispatch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
public class JwtService {

    private static final PasswordHashingService PASSWORD_HASHER = new PasswordHashingService();

    private final String secretKey;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public JwtService(@Value("${app.jwt.secret:${AEGIS_JWT_SECRET:aegis-dispatch-super-secure-production-jwt-hmac-sha256-secret-key-2026}}") String secretKey) {
        this.secretKey = secretKey;
    }

    public static String hashPassword(String rawPassword) {
        return PASSWORD_HASHER.hash(rawPassword);
    }

    public static boolean verifyPassword(String rawPassword, String hashedPassword) {
        return PASSWORD_HASHER.verify(rawPassword, hashedPassword);
    }

    public String generateToken(String username, String role, String userLabel, String vehicleId, String hospitalId) {
        return generateAccessToken(null, username, role, hospitalId, null, userLabel, vehicleId, hospitalId, 900);
    }

    public String generateAccessToken(
            UUID userId,
            String subject,
            String role,
            String orgId,
            UUID sessionId,
            String userLabel,
            String vehicleId,
            String hospitalId,
            long ttlSeconds
    ) {
        try {
            long nowSec = System.currentTimeMillis() / 1000L;
            long expSec = nowSec + ttlSeconds;

            Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("sub", subject);
            if (userId != null) claims.put("userId", userId.toString());
            claims.put("role", role);
            if (orgId != null) claims.put("org_id", orgId);
            if (sessionId != null) claims.put("session_id", sessionId.toString());
            if (userLabel != null) claims.put("userLabel", userLabel);
            if (vehicleId != null) claims.put("vehicleId", vehicleId);
            if (hospitalId != null) claims.put("hospitalId", hospitalId);
            claims.put("iat", nowSec);
            claims.put("exp", expSec);

            String encodedHeader = Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(header));
            String encodedClaims = Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(claims));

            String signature = sign(encodedHeader + "." + encodedClaims);
            return encodedHeader + "." + encodedClaims + "." + signature;
        } catch (Exception e) {
            throw new RuntimeException("Error generating token", e);
        }
    }

    public String generateScopedToken(String subject, String purpose, Map<String, Object> extraClaims, long ttlSeconds) {
        try {
            long nowSec = System.currentTimeMillis() / 1000L;
            Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("sub", subject);
            claims.put("purpose", purpose);
            if (extraClaims != null) {
                claims.putAll(extraClaims);
            }
            claims.put("iat", nowSec);
            claims.put("exp", nowSec + ttlSeconds);

            String encodedHeader = Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(header));
            String encodedClaims = Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(claims));
            String signature = sign(encodedHeader + "." + encodedClaims);
            return encodedHeader + "." + encodedClaims + "." + signature;
        } catch (Exception e) {
            throw new RuntimeException("Error generating scoped token", e);
        }
    }

    public Map<String, Object> validateAndExtractClaims(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) return null;

            String content = parts[0] + "." + parts[1];
            String expectedSig = sign(content);
            if (!MessageDigest.isEqual(expectedSig.getBytes(StandardCharsets.UTF_8), parts[2].getBytes(StandardCharsets.UTF_8))) {
                return null;
            }

            byte[] decodedClaims = Base64.getUrlDecoder().decode(parts[1]);
            @SuppressWarnings("unchecked")
            Map<String, Object> claims = objectMapper.readValue(decodedClaims, Map.class);

            long exp = ((Number) claims.get("exp")).longValue();
            if (System.currentTimeMillis() / 1000L > exp) {
                return null;
            }

            return claims;
        } catch (Exception e) {
            return null;
        }
    }

    private String sign(String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        SecretKeySpec secretKeySpec = new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        mac.init(secretKeySpec);
        byte[] hmacData = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hmacData);
    }
}
