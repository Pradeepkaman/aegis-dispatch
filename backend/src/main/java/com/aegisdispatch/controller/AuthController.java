package com.aegisdispatch.controller;

import com.aegisdispatch.model.User;
import com.aegisdispatch.model.UserSession;
import com.aegisdispatch.service.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final StaffAuthService staffAuthService;
    private final SessionService sessionService;
    private final JwtService jwtService;
    private final OtpService otpService;
    private final AuditService auditService;

    public AuthController(
            AuthService authService,
            StaffAuthService staffAuthService,
            SessionService sessionService,
            JwtService jwtService,
            OtpService otpService,
            AuditService auditService
    ) {
        this.authService = authService;
        this.staffAuthService = staffAuthService;
        this.sessionService = sessionService;
        this.jwtService = jwtService;
        this.otpService = otpService;
        this.auditService = auditService;
    }

    @GetMapping("/config")
    public ResponseEntity<?> getAuthConfig() {
        return ResponseEntity.ok(Map.of(
                "responderPhonePinEnabled", staffAuthService.isResponderPhonePinEnabled(),
                "defaultCountryCode", "+91"
        ));
    }

    // ==================== CITIZEN PASSWORDLESS OTP ====================

    @PostMapping("/otp/request")
    public ResponseEntity<?> requestOtp(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String ip = extractClientIp(request);
        String channel = body.getOrDefault("channel", "sms");
        String identifier = body.getOrDefault("identifier", body.getOrDefault("phone", body.getOrDefault("email", "")));
        String purpose = body.getOrDefault("purpose", "citizen_login");
        String captchaToken = body.get("captchaToken");

        OtpService.RequestOtpResult res = authService.requestCitizenOtpUnified(channel, identifier, purpose, ip, captchaToken);
        if (!res.success()) {
            return ResponseEntity.status(res.httpStatus()).body(Map.of(
                    "error", res.error(),
                    "resendAfter", res.resendAfter()
            ));
        }

        return ResponseEntity.ok(Map.of(
                "challengeId", res.challengeId().toString(),
                "resendAfter", res.resendAfter()
        ));
    }

    @PostMapping("/otp/verify")
    public ResponseEntity<?> verifyOtp(
            @RequestBody Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String ip = extractClientIp(request);
        String challengeRaw = body.get("challengeId");
        String code = body.getOrDefault("code", body.getOrDefault("otp", ""));
        String deviceInfo = body.get("deviceInfo");

        if (challengeRaw == null || challengeRaw.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "challengeId is required."));
        }
        UUID challengeId;
        try {
            challengeId = UUID.fromString(challengeRaw.trim());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid challengeId."));
        }

        AuthService.CitizenSessionResult res = authService.verifyCitizenOtpUnified(
                challengeId, code, ip, request.getHeader("User-Agent"), deviceInfo
        );
        if (!res.success()) {
            return ResponseEntity.status(res.httpStatus()).body(res.payload());
        }

        sessionService.attachSessionCookies(request, response, res.tokens(), res.user().getRole());
        return ResponseEntity.ok(res.payload());
    }

    // ==================== SESSION LIFECYCLE & CSRF ====================

    @PostMapping("/refresh")
    public ResponseEntity<?> refresh(HttpServletRequest request, HttpServletResponse response) {
        String rawRefresh = sessionService.extractCookie(request, SessionService.REFRESH_COOKIE_NAME);
        if (rawRefresh == null || rawRefresh.isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "No active refresh session."));
        }
        if (!sessionService.verifyCsrf(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "CSRF verification failed."));
        }

        String ip = extractClientIp(request);
        Optional<SessionService.IssuedTokens> rotated = sessionService.rotateRefreshToken(
                rawRefresh, ip, request.getHeader("User-Agent")
        );
        if (rotated.isEmpty()) {
            sessionService.clearSessionCookies(request, response);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Session expired or revoked. Please sign in again."));
        }

        SessionService.IssuedTokens tokens = rotated.get();
        Map<String, Object> claims = jwtService.validateAndExtractClaims(tokens.accessToken());
        String role = claims != null ? String.valueOf(claims.get("role")) : "CITIZEN";
        sessionService.attachSessionCookies(request, response, tokens, role);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("accessToken", tokens.accessToken());
        res.put("token", tokens.accessToken());
        res.put("sessionId", tokens.session().getId().toString());
        res.put("role", role);
        res.put("userLabel", claims != null ? claims.get("userLabel") : "User");
        res.put("orgId", claims != null ? claims.get("org_id") : null);
        res.put("assignedVehicleId", claims != null ? claims.get("vehicleId") : null);
        res.put("assignedHospitalId", claims != null ? claims.get("hospitalId") : null);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request, HttpServletResponse response) {
        String rawRefresh = sessionService.extractCookie(request, SessionService.REFRESH_COOKIE_NAME);
        if (rawRefresh != null && !rawRefresh.isBlank()) {
            if (!sessionService.verifyCsrf(request)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "CSRF verification failed."));
            }
            sessionService.revokeByRefreshToken(rawRefresh);
        }
        sessionService.clearSessionCookies(request, response);
        return ResponseEntity.ok(Map.of("message", "Signed out."));
    }

    @PostMapping("/logout-all")
    public ResponseEntity<?> logoutAll(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        Map<String, Object> claims = extractActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        sessionService.revokeAllForUser(userId, extractClientIp(request), "user_logout_all");
        sessionService.clearSessionCookies(request, response);
        return ResponseEntity.ok(Map.of("message", "All active sessions signed out."));
    }

    @GetMapping("/sessions")
    public ResponseEntity<?> listSessions(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        Map<String, Object> claims = extractActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        String currentSessionId = claims.get("session_id") != null ? String.valueOf(claims.get("session_id")) : "";

        List<UserSession> active = sessionService.listActiveSessions(userId);
        List<Map<String, Object>> dto = active.stream().map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId().toString());
            m.put("deviceInfo", s.getDeviceInfo());
            m.put("ip", s.getIp());
            m.put("userAgent", s.getUserAgent());
            m.put("lastActiveAt", s.getLastActiveAt().toString());
            m.put("expiresAt", s.getExpiresAt().toString());
            m.put("current", s.getId().toString().equals(currentSessionId));
            return m;
        }).toList();
        return ResponseEntity.ok(Map.of("sessions", dto));
    }

    @DeleteMapping("/sessions/{id}")
    public ResponseEntity<?> revokeSession(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @PathVariable UUID id
    ) {
        Map<String, Object> claims = extractActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        boolean ok = sessionService.revokeSpecificSession(id, userId);
        if (!ok) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Session not found."));
        }
        return ResponseEntity.ok(Map.of("message", "Session revoked."));
    }

    // ==================== STAFF LOGIN, MFA & INVITE FLOWS ====================

    @PostMapping("/staff/login")
    public ResponseEntity<?> staffLogin(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String emailOrUsername = body.getOrDefault("email", body.getOrDefault("username", ""));
        String password = body.getOrDefault("password", "");
        StaffAuthService.StaffActionResult res = staffAuthService.loginPasswordStep(
                emailOrUsername, password, false, extractClientIp(request)
        );
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    @PostMapping("/staff/mfa/send-sms")
    public ResponseEntity<?> sendStaffMfaSms(@RequestBody Map<String, String> body, HttpServletRequest request) {
        StaffAuthService.StaffActionResult res = staffAuthService.sendStaffMfaSms(
                body.get("mfaToken"), extractClientIp(request)
        );
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    @PostMapping("/staff/mfa/verify")
    public ResponseEntity<?> verifyStaffMfa(
            @RequestBody Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        StaffAuthService.StaffActionResult res = staffAuthService.verifyMfaAndIssueSession(
                body.get("mfaToken"),
                body.get("code"),
                body.getOrDefault("method", "totp"),
                body.get("challengeId"),
                extractClientIp(request),
                request.getHeader("User-Agent"),
                body.get("deviceInfo")
        );
        if (!res.success()) {
            return ResponseEntity.status(res.httpStatus()).body(res.payload());
        }
        sessionService.attachSessionCookies(request, response, res.tokens(), res.user().getRole());
        return ResponseEntity.ok(res.payload());
    }

    @GetMapping("/staff/invite-info")
    public ResponseEntity<?> inviteInfo(@RequestParam("token") String token) {
        StaffAuthService.StaffActionResult res = staffAuthService.inspectInvite(token);
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    @PostMapping("/staff/accept-invite")
    public ResponseEntity<?> acceptInvite(
            @RequestBody Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        StaffAuthService.StaffActionResult res = staffAuthService.acceptInvite(
                body.get("token"),
                body.get("fullName"),
                body.get("password"),
                body.get("phone"),
                body.get("pin"),
                body.get("setupToken"),
                body.get("totpCode"),
                extractClientIp(request),
                request.getHeader("User-Agent"),
                body.get("deviceInfo")
        );
        if (!res.success()) {
            return ResponseEntity.status(res.httpStatus()).body(res.payload());
        }
        sessionService.attachSessionCookies(request, response, res.tokens(), res.user().getRole());
        return ResponseEntity.ok(res.payload());
    }

    @PostMapping("/staff/responder-pin-login")
    public ResponseEntity<?> responderPinLogin(
            @RequestBody Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        StaffAuthService.StaffActionResult res = staffAuthService.responderPhonePinLogin(
                body.get("challengeId"),
                body.get("code"),
                body.get("pin"),
                extractClientIp(request),
                request.getHeader("User-Agent"),
                body.get("deviceInfo")
        );
        if (!res.success()) {
            return ResponseEntity.status(res.httpStatus()).body(res.payload());
        }
        sessionService.attachSessionCookies(request, response, res.tokens(), res.user().getRole());
        return ResponseEntity.ok(res.payload());
    }

    @PostMapping("/password/forgot")
    public ResponseEntity<?> forgotPassword(@RequestBody Map<String, String> body, HttpServletRequest request) {
        staffAuthService.requestPasswordReset(body.get("email"), extractClientIp(request));
        return ResponseEntity.ok(Map.of(
                "message", "If an active staff account matches that email, password reset instructions have been sent."
        ));
    }

    @PostMapping("/password/reset")
    public ResponseEntity<?> resetPassword(@RequestBody Map<String, String> body, HttpServletRequest request) {
        StaffAuthService.StaffActionResult res = staffAuthService.resetPassword(
                body.get("token"), body.get("newPassword"), extractClientIp(request)
        );
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    // Legacy self-registration removed intentionally: Citizen onboarding happens ONLY after OTP verify; staff are invite-only.
    @PostMapping("/register")
    public ResponseEntity<?> registerDeprecated() {
        return ResponseEntity.status(HttpStatus.GONE).body(Map.of(
                "error", "Public self-registration has been retired. Citizens verify via passwordless OTP (/api/auth/otp/request). Staff accounts require an administrator invitation."
        ));
    }

    // ==================== HELPERS ====================

    private Map<String, Object> extractActiveClaims(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return null;
        Map<String, Object> claims = jwtService.validateAndExtractClaims(authHeader.substring(7));
        if (claims == null) return null;
        Object sidObj = claims.get("session_id");
        if (sidObj != null && !sessionService.isSessionActive(UUID.fromString(String.valueOf(sidObj)))) {
            return null;
        }
        return claims;
    }

    private static String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
