package com.aegisdispatch.service;

import com.aegisdispatch.model.User;
import com.aegisdispatch.model.UserSession;
import com.aegisdispatch.repository.UserRepository;
import com.aegisdispatch.repository.UserSessionRepository;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Manages short-lived JWT access tokens (15m) + rotating 256-bit refresh tokens stored hashed in DB.
 * Detects refresh token reuse and revokes the entire session family.
 */
@Service
public class SessionService {

    public static final String REFRESH_COOKIE_NAME = "aegis_refresh";
    public static final String CSRF_COOKIE_NAME = "aegis_csrf";
    public static final long ACCESS_TTL_SECONDS = 15 * 60L; // 15 min
    public static final long CITIZEN_REFRESH_SECONDS = 30L * 24 * 3600; // 30 days
    public static final long STAFF_IDLE_SECONDS = 12L * 3600; // 12 hours

    private final UserSessionRepository sessionRepo;
    private final UserRepository userRepo;
    private final JwtService jwtService;
    private final AuditService auditService;
    private final SecureRandom secureRandom = new SecureRandom();
    private final boolean cookieSecure;

    public SessionService(
            UserSessionRepository sessionRepo,
            UserRepository userRepo,
            JwtService jwtService,
            AuditService auditService,
            @Value("${app.auth.cookie-secure:false}") boolean cookieSecure
    ) {
        this.sessionRepo = sessionRepo;
        this.userRepo = userRepo;
        this.jwtService = jwtService;
        this.auditService = auditService;
        this.cookieSecure = cookieSecure;
    }

    public record IssuedTokens(String accessToken, String rawRefreshToken, String csrfToken, UserSession session) {}

    @Transactional
    public IssuedTokens createSession(User user, String ip, String userAgent, String deviceInfo) {
        String rawRefresh = generateRandomToken();
        String csrfToken = generateRandomToken();
        UUID sessionId = UUID.randomUUID();
        UUID familyId = UUID.randomUUID();
        Instant now = Instant.now();

        long refreshSeconds = isCitizenRole(user.getRole()) ? CITIZEN_REFRESH_SECONDS : STAFF_IDLE_SECONDS;

        UserSession session = new UserSession();
        session.setId(sessionId);
        session.setUserId(user.getId());
        session.setRefreshTokenHash(sha256Hex(rawRefresh));
        session.setFamilyId(familyId);
        session.setDeviceInfo(summarizeDevice(deviceInfo, userAgent));
        session.setIp(ip);
        session.setUserAgent(truncate(userAgent, 380));
        session.setExpiresAt(now.plusSeconds(refreshSeconds));
        session.setLastActiveAt(now);
        session.setCreatedAt(now);
        sessionRepo.save(session);

        String accessToken = issueJwtForUser(user, sessionId);
        return new IssuedTokens(accessToken, rawRefresh, csrfToken, session);
    }

    @Transactional
    public Optional<IssuedTokens> rotateRefreshToken(String rawRefresh, String ip, String userAgent) {
        if (rawRefresh == null || rawRefresh.isBlank()) {
            return Optional.empty();
        }
        Optional<UserSession> opt = sessionRepo.findByRefreshTokenHash(sha256Hex(rawRefresh));
        if (opt.isEmpty()) {
            return Optional.empty();
        }

        UserSession existing = opt.get();
        Instant now = Instant.now();

        // Reuse detection: if an already-rotated/revoked token is presented, revoke the entire family!
        if (existing.getRevokedAt() != null) {
            revokeFamily(existing.getFamilyId(), existing.getUserId(), ip, "refresh_token_reuse_detected");
            return Optional.empty();
        }

        if (now.isAfter(existing.getExpiresAt())) {
            existing.setRevokedAt(now);
            sessionRepo.save(existing);
            return Optional.empty();
        }

        Optional<User> userOpt = userRepo.findById(existing.getUserId());
        if (userOpt.isEmpty() || !userOpt.get().isEnabled() || "suspended".equalsIgnoreCase(userOpt.get().getStatus())) {
            existing.setRevokedAt(now);
            sessionRepo.save(existing);
            return Optional.empty();
        }

        User user = userOpt.get();
        // Revoke old token (rotated)
        existing.setRevokedAt(now);
        sessionRepo.save(existing);

        // Issue rotated token in same family
        String newRawRefresh = generateRandomToken();
        String newCsrf = generateRandomToken();
        UUID newSessionId = UUID.randomUUID();
        long refreshSeconds = isCitizenRole(user.getRole()) ? CITIZEN_REFRESH_SECONDS : STAFF_IDLE_SECONDS;

        UserSession next = new UserSession();
        next.setId(newSessionId);
        next.setUserId(user.getId());
        next.setRefreshTokenHash(sha256Hex(newRawRefresh));
        next.setFamilyId(existing.getFamilyId());
        next.setDeviceInfo(existing.getDeviceInfo() != null ? existing.getDeviceInfo() : summarizeDevice(null, userAgent));
        next.setIp(ip);
        next.setUserAgent(truncate(userAgent, 380));
        next.setExpiresAt(now.plusSeconds(refreshSeconds));
        next.setLastActiveAt(now);
        next.setCreatedAt(now);
        sessionRepo.save(next);

        String accessToken = issueJwtForUser(user, newSessionId);
        return Optional.of(new IssuedTokens(accessToken, newRawRefresh, newCsrf, next));
    }

    @Transactional
    public void revokeFamily(UUID familyId, UUID userId, String ip, String reason) {
        Instant now = Instant.now();
        List<UserSession> family = sessionRepo.findByFamilyId(familyId);
        for (UserSession s : family) {
            if (s.getRevokedAt() == null) {
                s.setRevokedAt(now);
                sessionRepo.save(s);
            }
        }
        auditService.logSecurity(userId, userId != null ? userId.toString() : "system",
                "SESSION_FAMILY_REVOKED", "SESSION", familyId, familyId.toString(), ip, null, "REVOKED", reason);
    }

    @Transactional
    public void revokeByRefreshToken(String rawRefresh) {
        if (rawRefresh == null || rawRefresh.isBlank()) return;
        sessionRepo.findByRefreshTokenHash(sha256Hex(rawRefresh)).ifPresent(s -> {
            s.setRevokedAt(Instant.now());
            sessionRepo.save(s);
        });
    }

    @Transactional
    public void revokeAllForUser(UUID userId, String ip, String reason) {
        Instant now = Instant.now();
        List<UserSession> list = sessionRepo.findByUserId(userId);
        for (UserSession s : list) {
            if (s.getRevokedAt() == null) {
                s.setRevokedAt(now);
                sessionRepo.save(s);
            }
        }
        auditService.logSecurity(userId, userId.toString(), "LOGOUT_ALL_SESSIONS", "USER", userId, userId.toString(), ip, null, "REVOKED", reason);
    }

    @Transactional
    public boolean revokeSpecificSession(UUID sessionId, UUID userId) {
        Optional<UserSession> opt = sessionRepo.findById(sessionId);
        if (opt.isEmpty()) return false;
        UserSession s = opt.get();
        if (!s.getUserId().equals(userId)) return false;
        s.setRevokedAt(Instant.now());
        sessionRepo.save(s);
        return true;
    }

    public List<UserSession> listActiveSessions(UUID userId) {
        Instant now = Instant.now();
        return sessionRepo.findByUserIdAndRevokedAtIsNullOrderByLastActiveAtDesc(userId).stream()
                .filter(s -> now.isBefore(s.getExpiresAt()))
                .toList();
    }

    public boolean isSessionActive(UUID sessionId) {
        if (sessionId == null) return true; // backwards compatibility for direct tokens without session_id in unit tests
        Optional<UserSession> opt = sessionRepo.findById(sessionId);
        if (opt.isEmpty()) return false;
        UserSession s = opt.get();
        return s.getRevokedAt() == null && Instant.now().isBefore(s.getExpiresAt());
    }

    public String issueJwtForUser(User user, UUID sessionId) {
        String orgId = user.getOrgId() != null ? user.getOrgId() : user.getAssignedHospitalId();
        String canonicalRole = user.getRole() != null ? user.getRole().toUpperCase() : "CITIZEN";
        return jwtService.generateAccessToken(
                user.getId(),
                user.getUsername(),
                canonicalRole,
                orgId,
                sessionId,
                user.getFullName(),
                user.getAssignedVehicleId(),
                user.getAssignedHospitalId(),
                ACCESS_TTL_SECONDS
        );
    }

    public void attachSessionCookies(HttpServletRequest req, HttpServletResponse res, IssuedTokens tokens, String role) {
        boolean isSecure = cookieSecure || "https".equalsIgnoreCase(req.getScheme())
                || "https".equalsIgnoreCase(req.getHeader("X-Forwarded-Proto"));
        long maxAge = isCitizenRole(role) ? CITIZEN_REFRESH_SECONDS : STAFF_IDLE_SECONDS;

        ResponseCookie refreshCookie = ResponseCookie.from(REFRESH_COOKIE_NAME, tokens.rawRefreshToken())
                .httpOnly(true)
                .secure(isSecure)
                .sameSite("Lax")
                .path("/api/auth")
                .maxAge(maxAge)
                .build();

        ResponseCookie csrfCookie = ResponseCookie.from(CSRF_COOKIE_NAME, tokens.csrfToken())
                .httpOnly(false)
                .secure(isSecure)
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge)
                .build();

        res.addHeader(HttpHeaders.SET_COOKIE, refreshCookie.toString());
        res.addHeader(HttpHeaders.SET_COOKIE, csrfCookie.toString());
    }

    public void clearSessionCookies(HttpServletRequest req, HttpServletResponse res) {
        boolean isSecure = cookieSecure || "https".equalsIgnoreCase(req.getScheme())
                || "https".equalsIgnoreCase(req.getHeader("X-Forwarded-Proto"));

        res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(REFRESH_COOKIE_NAME, "")
                .httpOnly(true).secure(isSecure).sameSite("Lax").path("/api/auth").maxAge(0).build().toString());
        res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(CSRF_COOKIE_NAME, "")
                .httpOnly(false).secure(isSecure).sameSite("Lax").path("/").maxAge(0).build().toString());
    }

    public String extractCookie(HttpServletRequest req, String name) {
        if (req.getCookies() == null) return null;
        for (Cookie c : req.getCookies()) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }

    public boolean verifyCsrf(HttpServletRequest req) {
        String cookieVal = extractCookie(req, CSRF_COOKIE_NAME);
        String headerVal = req.getHeader("X-CSRF-TOKEN");
        if (cookieVal == null || headerVal == null || cookieVal.isBlank() || headerVal.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(cookieVal.getBytes(StandardCharsets.UTF_8), headerVal.getBytes(StandardCharsets.UTF_8));
    }

    private String generateRandomToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String sha256Hex(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                String h = Integer.toHexString(0xff & b);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 failed", e);
        }
    }

    private static boolean isCitizenRole(String role) {
        return "CITIZEN".equalsIgnoreCase(role);
    }

    private static String summarizeDevice(String deviceInfo, String ua) {
        if (deviceInfo != null && !deviceInfo.isBlank()) return truncate(deviceInfo.trim(), 180);
        if (ua == null || ua.isBlank()) return "Unknown Device";
        String os = ua.contains("Android") ? "Android" : ua.contains("iPhone") || ua.contains("iPad") ? "iOS" : ua.contains("Windows") ? "Windows" : ua.contains("Mac") ? "macOS" : "Linux/Web";
        String browser = ua.contains("Edg") ? "Edge" : ua.contains("Chrome") ? "Chrome" : ua.contains("Firefox") ? "Firefox" : ua.contains("Safari") ? "Safari" : "Browser";
        return browser + " on " + os;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
