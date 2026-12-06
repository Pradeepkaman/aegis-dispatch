package com.aegisdispatch.controller;

import com.aegisdispatch.model.User;
import com.aegisdispatch.repository.UserRepository;
import com.aegisdispatch.service.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/me")
public class CitizenMeController {

    private final AuthService authService;
    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final SessionService sessionService;
    private final PasswordHashingService passwordHashingService;
    private final AuditService auditService;

    public CitizenMeController(
            AuthService authService,
            UserRepository userRepository,
            JwtService jwtService,
            SessionService sessionService,
            PasswordHashingService passwordHashingService,
            AuditService auditService
    ) {
        this.authService = authService;
        this.userRepository = userRepository;
        this.jwtService = jwtService;
        this.sessionService = sessionService;
        this.passwordHashingService = passwordHashingService;
        this.auditService = auditService;
    }

    @GetMapping
    public ResponseEntity<?> getMe(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        Map<String, Object> claims = requireActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        Optional<User> opt = userRepository.findById(userId);
        if (opt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "User not found."));
        }
        User user = opt.get();
        return ResponseEntity.ok(Map.of(
                "user", Map.of(
                        "id", user.getId().toString(),
                        "role", StaffAuthService.canonicalRole(user.getRole()),
                        "fullName", user.getFullName(),
                        "phoneE164", user.getPhoneE164() != null ? user.getPhoneE164() : "",
                        "email", user.getEmail() != null ? user.getEmail() : "",
                        "profileCompleted", user.isProfileCompleted(),
                        "orgId", user.getOrgId() != null ? user.getOrgId() : ""
                ),
                "citizenProfile", authService.buildCitizenProfileMap(user)
        ));
    }

    @PutMapping("/profile")
    public ResponseEntity<?> updateProfile(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> body,
            HttpServletRequest request
    ) {
        Map<String, Object> claims = requireActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        AuthService.CitizenSessionResult res = authService.updateCitizenProfile(userId, body, extractIp(request));
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    @PostMapping("/identifiers/add")
    public ResponseEntity<?> requestAddIdentifier(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body,
            HttpServletRequest request
    ) {
        Map<String, Object> claims = requireActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        OtpService.RequestOtpResult res = authService.requestAddIdentifier(
                userId, body.get("channel"), body.get("identifier"), extractIp(request)
        );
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

    @PostMapping("/identifiers/verify")
    public ResponseEntity<?> verifyAddIdentifier(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body,
            HttpServletRequest request
    ) {
        Map<String, Object> claims = requireActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        UUID challengeId;
        try {
            challengeId = UUID.fromString(body.getOrDefault("challengeId", ""));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid challengeId."));
        }
        AuthService.CitizenSessionResult res = authService.verifyAddIdentifier(
                userId, challengeId, body.get("code"), extractIp(request)
        );
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    @PostMapping("/pin")
    public ResponseEntity<?> updateResponderQuickPin(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body,
            HttpServletRequest request
    ) {
        Map<String, Object> claims = requireActiveClaims(authHeader);
        if (claims == null || claims.get("userId") == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required."));
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("userId")));
        String pin = body.get("pin");
        if (pin == null || !pin.trim().matches("^\\d{6}$")) {
            return ResponseEntity.badRequest().body(Map.of("error", "PIN must be exactly 6 digits."));
        }
        Optional<User> opt = userRepository.findById(userId);
        if (opt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "User not found."));
        }
        User user = opt.get();
        if (!"CITIZEN".equalsIgnoreCase(user.getRole())) {
            String currentPassword = body.get("currentPassword");
            if (currentPassword == null || !passwordHashingService.verify(currentPassword, user.getPasswordHash())) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Current password verification is required to change quick PIN."));
            }
        }
        user.setPinHash(passwordHashingService.hash(pin.trim()));
        userRepository.save(user);
        auditService.logSecurity(userId, user.getUsername(), "QUICK_PIN_UPDATED", "USER", userId, user.getUsername(), extractIp(request), null, "UPDATED", null);
        return ResponseEntity.ok(Map.of("message", "6-digit quick PIN updated."));
    }

    private Map<String, Object> requireActiveClaims(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return null;
        Map<String, Object> claims = jwtService.validateAndExtractClaims(authHeader.substring(7));
        if (claims == null) return null;
        Object sid = claims.get("session_id");
        if (sid != null && !sessionService.isSessionActive(UUID.fromString(String.valueOf(sid)))) {
            return null;
        }
        return claims;
    }

    private static String extractIp(HttpServletRequest req) {
        String f = req.getHeader("X-Forwarded-For");
        return (f != null && !f.isBlank()) ? f.split(",")[0].trim() : req.getRemoteAddr();
    }
}
