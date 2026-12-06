package com.aegisdispatch.service;

import com.aegisdispatch.model.PasswordResetToken;
import com.aegisdispatch.model.StaffInvite;
import com.aegisdispatch.model.User;
import com.aegisdispatch.repository.PasswordResetTokenRepository;
import com.aegisdispatch.repository.StaffInviteRepository;
import com.aegisdispatch.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

/**
 * Invite-only Staff (Dispatcher, Responder, Hospital Staff) and hardened Admin authentication service.
 * Features:
 * - Generic error messages & account lockout after 5 failed attempts (15m) + email notice
 * - Mandatory TOTP enrollment & verification (with SMS OTP fallback for non-admin staff)
 * - Optional ADMIN IP allowlist
 * - 48h single-use staff invites created by Admin (or scoped Hospital Admin)
 * - 15m single-use password reset invalidating all active sessions
 * - Config-flagged field responder Phone + OTP + 6-digit PIN fast unlock
 */
@Service
public class StaffAuthService {

    private static final Logger log = LoggerFactory.getLogger(StaffAuthService.class);
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final long LOCKOUT_SECONDS = 15 * 60L;
    private static final long INVITE_TTL_SECONDS = 48 * 3600L;
    private static final long RESET_TTL_SECONDS = 15 * 60L;
    private static final long MFA_TOKEN_TTL_SECONDS = 300L;
    private static final Set<String> INVITABLE_STAFF_ROLES = Set.of("DISPATCHER", "RESPONDER", "HOSPITAL_STAFF");

    private final UserRepository userRepo;
    private final StaffInviteRepository inviteRepo;
    private final PasswordResetTokenRepository resetRepo;
    private final PasswordHashingService passwordHasher;
    private final TotpService totpService;
    private final OtpService otpService;
    private final JwtService jwtService;
    private final SessionService sessionService;
    private final AuditService auditService;

    private final SecureRandom secureRandom = new SecureRandom();
    private final String frontendBaseUrl;
    private final boolean responderPhonePinEnabled;
    private final List<String> adminAllowedIps;

    public StaffAuthService(
            UserRepository userRepo,
            StaffInviteRepository inviteRepo,
            PasswordResetTokenRepository resetRepo,
            PasswordHashingService passwordHasher,
            TotpService totpService,
            OtpService otpService,
            JwtService jwtService,
            SessionService sessionService,
            AuditService auditService,
            @Value("${app.frontend-base-url:http://localhost:5173}") String frontendBaseUrl,
            @Value("${app.auth.responder-phone-pin-enabled:true}") boolean responderPhonePinEnabled,
            @Value("${app.auth.admin-allowed-ips:}") String adminAllowedIpsRaw
    ) {
        this.userRepo = userRepo;
        this.inviteRepo = inviteRepo;
        this.resetRepo = resetRepo;
        this.passwordHasher = passwordHasher;
        this.totpService = totpService;
        this.otpService = otpService;
        this.jwtService = jwtService;
        this.sessionService = sessionService;
        this.auditService = auditService;
        this.frontendBaseUrl = frontendBaseUrl.endsWith("/") ? frontendBaseUrl.substring(0, frontendBaseUrl.length() - 1) : frontendBaseUrl;
        this.responderPhonePinEnabled = responderPhonePinEnabled;
        this.adminAllowedIps = Arrays.stream((adminAllowedIpsRaw == null ? "" : adminAllowedIpsRaw).split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    public record StaffActionResult(boolean success, int httpStatus, Map<String, Object> payload, SessionService.IssuedTokens tokens, User user, String error) {
        public static StaffActionResult ok(Map<String, Object> payload) {
            return new StaffActionResult(true, 200, payload, null, null, null);
        }
        public static StaffActionResult okSession(Map<String, Object> payload, SessionService.IssuedTokens tokens, User user) {
            return new StaffActionResult(true, 200, payload, tokens, user, null);
        }
        public static StaffActionResult fail(int status, String error) {
            return new StaffActionResult(false, status, Map.of("error", error), null, null, error);
        }
    }

    @Transactional
    public StaffActionResult loginPasswordStep(String identifier, String password, boolean adminPortal, String clientIp) {
        String ip = normalizeIp(clientIp);
        if (adminPortal && !isIpAllowedForAdmin(ip)) {
            auditService.logSecurity(null, "unknown", "ADMIN_IP_BLOCKED", "AUTH", null, identifier, ip, null, "403", "not_in_allowlist");
            return StaffActionResult.fail(403, "Access denied from this network address.");
        }

        if (identifier == null || identifier.isBlank() || password == null || password.isBlank()) {
            return StaffActionResult.fail(401, "Invalid credentials.");
        }

        String trimmed = identifier.trim();
        Optional<User> opt = trimmed.contains("@")
                ? userRepo.findByEmailIgnoreCase(trimmed.toLowerCase())
                : userRepo.findByUsername(trimmed);
        if (opt.isEmpty() && !trimmed.contains("@")) {
            opt = userRepo.findByEmailIgnoreCase(trimmed.toLowerCase());
        }

        if (opt.isEmpty()) {
            auditService.logSecurity(null, OtpService.mask(trimmed), adminPortal ? "ADMIN_LOGIN_FAILED" : "STAFF_LOGIN_FAILED",
                    "USER", null, OtpService.mask(trimmed), ip, null, null, "unknown_identifier");
            return StaffActionResult.fail(401, "Invalid credentials.");
        }

        User user = opt.get();
        String role = canonicalRole(user.getRole());

        if ("CITIZEN".equals(role)) {
            return StaffActionResult.fail(401, "Invalid credentials.");
        }
        if (adminPortal && !"ADMIN".equals(role)) {
            auditService.logSecurity(user.getId(), user.getUsername(), "ADMIN_LOGIN_FAILED", "USER", user.getId(), user.getUsername(), ip, null, null, "non_admin_role");
            return StaffActionResult.fail(401, "Invalid credentials.");
        }
        if (!adminPortal && "ADMIN".equals(role)) {
            auditService.logSecurity(user.getId(), user.getUsername(), "STAFF_LOGIN_FAILED", "USER", user.getId(), user.getUsername(), ip, null, null, "admin_must_use_admin_portal");
            return StaffActionResult.fail(401, "Invalid credentials.");
        }

        if (!user.isEnabled() || "suspended".equalsIgnoreCase(user.getStatus()) || "invited".equalsIgnoreCase(user.getStatus())) {
            auditService.logSecurity(user.getId(), user.getUsername(), "LOGIN_BLOCKED_STATUS", "USER", user.getId(), user.getUsername(), ip, null, user.getStatus(), null);
            return StaffActionResult.fail(401, "Invalid credentials.");
        }

        Instant now = Instant.now();
        if (user.getLockedUntil() != null && now.isBefore(user.getLockedUntil())) {
            return StaffActionResult.fail(423, "Account temporarily locked due to failed attempts. Please try again later.");
        }

        if (!passwordHasher.verify(password, user.getPasswordHash())) {
            int attempts = user.getFailedAttempts() + 1;
            user.setFailedAttempts(attempts);
            if (attempts >= MAX_FAILED_ATTEMPTS) {
                user.setLockedUntil(now.plusSeconds(LOCKOUT_SECONDS));
                auditService.logSecurity(user.getId(), user.getUsername(), "ACCOUNT_LOCKED", "USER", user.getId(), user.getUsername(), ip, null, "LOCKED_15M", "attempts=" + attempts);
                notifyLockoutEmail(user, ip);
            } else {
                auditService.logSecurity(user.getId(), user.getUsername(), adminPortal ? "ADMIN_LOGIN_FAILED" : "STAFF_LOGIN_FAILED",
                        "USER", user.getId(), user.getUsername(), ip, null, null, "bad_password;attempts=" + attempts);
            }
            userRepo.save(user);
            return StaffActionResult.fail(401, "Invalid credentials.");
        }

        user.setFailedAttempts(0);
        user.setLockedUntil(null);
        if (passwordHasher.needsRehash(user.getPasswordHash())) {
            user.setPasswordHash(passwordHasher.hash(password));
        }
        userRepo.save(user);

        if (!user.isMfaEnabled() || user.getMfaSecretEncrypted() == null || user.getMfaSecretEncrypted().isBlank()) {
            String setupSecret = totpService.generateBase32Secret();
            String label = user.getEmail() != null ? user.getEmail() : user.getUsername();
            String otpAuthUri = totpService.buildOtpAuthUri(label, setupSecret);
            String mfaToken = jwtService.generateScopedToken(
                    user.getId().toString(),
                    "mfa_setup",
                    Map.of("secret", setupSecret, "adminPortal", adminPortal),
                    MFA_TOKEN_TTL_SECONDS
            );
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("mfaRequired", true);
            payload.put("mfaSetupRequired", true);
            payload.put("mfaToken", mfaToken);
            payload.put("setupSecret", setupSecret);
            payload.put("otpauthUri", otpAuthUri);
            payload.put("mfaMethods", List.of("totp"));
            return StaffActionResult.ok(payload);
        }

        List<String> methods = new ArrayList<>();
        methods.add("totp");
        if (!"ADMIN".equals(role) && user.getPhoneE164() != null && !user.getPhoneE164().isBlank()) {
            methods.add("sms");
        }

        String mfaToken = jwtService.generateScopedToken(
                user.getId().toString(),
                "mfa_pending",
                Map.of("adminPortal", adminPortal),
                MFA_TOKEN_TTL_SECONDS
        );

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mfaRequired", true);
        payload.put("mfaSetupRequired", false);
        payload.put("mfaToken", mfaToken);
        payload.put("mfaMethods", methods);
        payload.put("maskedPhone", user.getPhoneE164() != null ? OtpService.mask(user.getPhoneE164()) : null);
        return StaffActionResult.ok(payload);
    }

    public StaffActionResult sendStaffMfaSms(String mfaToken, String clientIp) {
        Map<String, Object> claims = jwtService.validateAndExtractClaims(mfaToken);
        if (claims == null || !"mfa_pending".equals(claims.get("purpose"))) {
            return StaffActionResult.fail(401, "MFA session expired. Please sign in again.");
        }
        UUID userId = UUID.fromString(String.valueOf(claims.get("sub")));
        Optional<User> opt = userRepo.findById(userId);
        if (opt.isEmpty()) {
            return StaffActionResult.fail(401, "Invalid MFA session.");
        }
        User user = opt.get();
        if ("ADMIN".equalsIgnoreCase(user.getRole())) {
            return StaffActionResult.fail(403, "Administrators must verify with a TOTP authenticator app.");
        }
        if (user.getPhoneE164() == null || user.getPhoneE164().isBlank()) {
            return StaffActionResult.fail(400, "No verified phone number on file for SMS fallback.");
        }

        OtpService.RequestOtpResult res = otpService.requestOtp("sms", user.getPhoneE164(), "staff_mfa", normalizeIp(clientIp), null);
        if (!res.success()) {
            return StaffActionResult.fail(res.httpStatus(), res.error());
        }
        return StaffActionResult.ok(Map.of(
                "challengeId", res.challengeId().toString(),
                "resendAfter", res.resendAfter(),
                "maskedPhone", OtpService.mask(user.getPhoneE164())
        ));
    }

    @Transactional
    public StaffActionResult verifyMfaAndIssueSession(
            String mfaToken,
            String code,
            String method,
            String challengeIdRaw,
            String clientIp,
            String userAgent,
            String deviceInfo
    ) {
        String ip = normalizeIp(clientIp);
        Map<String, Object> claims = jwtService.validateAndExtractClaims(mfaToken);
        if (claims == null) {
            return StaffActionResult.fail(401, "MFA challenge expired. Please sign in again.");
        }
        String purpose = String.valueOf(claims.get("purpose"));
        if (!"mfa_pending".equals(purpose) && !"mfa_setup".equals(purpose)) {
            return StaffActionResult.fail(401, "Invalid MFA token.");
        }

        UUID userId = UUID.fromString(String.valueOf(claims.get("sub")));
        Optional<User> opt = userRepo.findById(userId);
        if (opt.isEmpty()) {
            return StaffActionResult.fail(401, "Account unavailable.");
        }
        User user = opt.get();
        boolean isAdmin = "ADMIN".equalsIgnoreCase(user.getRole());

        if (isAdmin && !isIpAllowedForAdmin(ip)) {
            return StaffActionResult.fail(403, "Access denied from this network address.");
        }

        if ("mfa_setup".equals(purpose)) {
            String setupSecret = String.valueOf(claims.get("secret"));
            if (!totpService.verifyCode(setupSecret, code)) {
                auditService.logSecurity(user.getId(), user.getUsername(), "MFA_SETUP_FAILED", "USER", user.getId(), user.getUsername(), ip, null, null, null);
                return StaffActionResult.fail(401, "Invalid authenticator code. Please try again.");
            }
            user.setMfaSecretEncrypted(totpService.encryptSecret(setupSecret));
            user.setMfaEnabled(true);
            auditService.logSecurity(user.getId(), user.getUsername(), "MFA_ENROLLED", "USER", user.getId(), user.getUsername(), ip, null, "TOTP", null);
        } else {
            String chosenMethod = method == null ? "totp" : method.trim().toLowerCase();
            if ("sms".equals(chosenMethod)) {
                if (isAdmin) {
                    return StaffActionResult.fail(403, "Administrators require TOTP authenticator verification.");
                }
                if (challengeIdRaw == null || challengeIdRaw.isBlank()) {
                    return StaffActionResult.fail(400, "SMS challengeId is required.");
                }
                UUID challengeId;
                try {
                    challengeId = UUID.fromString(challengeIdRaw.trim());
                } catch (IllegalArgumentException e) {
                    return StaffActionResult.fail(400, "Invalid challengeId.");
                }
                OtpService.VerifyOtpResult otpRes = otpService.verifyOtp(challengeId, code, "staff_mfa", ip);
                if (!otpRes.success() || !otpRes.identifier().equals(user.getPhoneE164())) {
                    return StaffActionResult.fail(otpRes.httpStatus() > 0 ? otpRes.httpStatus() : 401,
                            otpRes.error() != null ? otpRes.error() : "Invalid SMS verification code.");
                }
            } else {
                String secret = totpService.decryptSecret(user.getMfaSecretEncrypted());
                if (!totpService.verifyCode(secret, code)) {
                    auditService.logSecurity(user.getId(), user.getUsername(), isAdmin ? "ADMIN_MFA_FAILED" : "STAFF_MFA_FAILED",
                            "USER", user.getId(), user.getUsername(), ip, null, null, "invalid_totp");
                    return StaffActionResult.fail(401, "Invalid authenticator code.");
                }
            }
        }

        user.setLastLoginAt(Instant.now());
        userRepo.save(user);

        SessionService.IssuedTokens tokens = sessionService.createSession(user, ip, userAgent, deviceInfo);
        auditService.logSecurity(user.getId(), user.getUsername(),
                isAdmin ? "ADMIN_LOGIN_SUCCESS" : "STAFF_LOGIN_SUCCESS",
                "SESSION", tokens.session().getId(), user.getUsername(), ip, null, canonicalRole(user.getRole()), "mfa=" + purpose);

        return StaffActionResult.okSession(buildSessionResponse(tokens, user), tokens, user);
    }

    @Transactional
    public StaffActionResult createInvite(Map<String, Object> callerClaims, String rawEmail, String rawRole, String orgId, String clientIp) {
        String ip = normalizeIp(clientIp);
        if (callerClaims == null) {
            return StaffActionResult.fail(401, "Authentication required.");
        }
        String callerRole = canonicalRole(String.valueOf(callerClaims.get("role")));
        String callerOrgId = callerClaims.get("org_id") != null ? String.valueOf(callerClaims.get("org_id")) : null;
        String callerSub = String.valueOf(callerClaims.get("sub"));
        UUID callerId = callerClaims.get("userId") != null ? UUID.fromString(String.valueOf(callerClaims.get("userId"))) : null;

        boolean isAdmin = "ADMIN".equals(callerRole);
        boolean isHospitalAdmin = "HOSPITAL_STAFF".equals(callerRole) && callerOrgId != null && !callerOrgId.isBlank();
        if (!isAdmin && !isHospitalAdmin) {
            return StaffActionResult.fail(403, "Only administrators or hospital administrators can invite staff.");
        }

        String normalizedEmail = otpService.normalizeEmail(rawEmail);
        if (normalizedEmail == null) {
            return StaffActionResult.fail(400, "A valid staff email address is required.");
        }

        String targetRole = canonicalRole(rawRole);
        if (!INVITABLE_STAFF_ROLES.contains(targetRole)) {
            return StaffActionResult.fail(400, "Role must be DISPATCHER, RESPONDER, or HOSPITAL_STAFF.");
        }

        String effectiveOrgId = orgId != null && !orgId.isBlank() ? orgId.trim() : null;
        if (isHospitalAdmin) {
            if (!"HOSPITAL_STAFF".equals(targetRole) && !"RESPONDER".equals(targetRole)) {
                return StaffActionResult.fail(403, "Hospital administrators can only invite hospital staff or responders.");
            }
            effectiveOrgId = callerOrgId;
        }

        if ("HOSPITAL_STAFF".equals(targetRole) && (effectiveOrgId == null || effectiveOrgId.isBlank())) {
            return StaffActionResult.fail(400, "Organization / Hospital ID is required for hospital staff invites.");
        }

        if (userRepo.findByEmailIgnoreCase(normalizedEmail).isPresent()) {
            return StaffActionResult.fail(409, "An account with this email already exists.");
        }

        String rawToken = generateUrlToken();
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(INVITE_TTL_SECONDS);

        StaffInvite invite = new StaffInvite();
        invite.setId(UUID.randomUUID());
        invite.setEmail(normalizedEmail);
        invite.setRole(targetRole);
        invite.setOrgId(effectiveOrgId);
        invite.setTokenHash(SessionService.sha256Hex(rawToken));
        invite.setExpiresAt(expiresAt);
        invite.setCreatedBy(callerId);
        invite.setCreatedAt(now);
        inviteRepo.save(invite);

        String inviteUrl = frontendBaseUrl + "/accept-invite?token=" + rawToken;
        otpService.resolveTransactionalProvider("email").sendTransactional(
                normalizedEmail,
                "Your Aegis Dispatch Staff Invitation",
                "You have been invited to join Aegis Dispatch as " + targetRole
                        + (effectiveOrgId != null ? " (" + effectiveOrgId + ")" : "")
                        + ".\nActivate your account within 48 hours:\n" + inviteUrl
        );

        auditService.logSecurity(callerId, callerSub, "STAFF_INVITE_CREATED", "INVITE", invite.getId(),
                normalizedEmail, ip, null, targetRole, "orgId=" + effectiveOrgId);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("inviteId", invite.getId().toString());
        payload.put("email", normalizedEmail);
        payload.put("role", targetRole);
        payload.put("orgId", effectiveOrgId);
        payload.put("expiresAt", expiresAt.toString());
        payload.put("inviteUrl", inviteUrl);
        return StaffActionResult.ok(payload);
    }

    public StaffActionResult inspectInvite(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return StaffActionResult.fail(400, "Invite token is required.");
        }
        Optional<StaffInvite> opt = inviteRepo.findByTokenHash(SessionService.sha256Hex(rawToken.trim()));
        if (opt.isEmpty()) {
            return StaffActionResult.fail(404, "Invite link is invalid.");
        }
        StaffInvite invite = opt.get();
        if (invite.getAcceptedAt() != null) {
            return StaffActionResult.fail(410, "This invitation has already been used.");
        }
        if (Instant.now().isAfter(invite.getExpiresAt())) {
            return StaffActionResult.fail(410, "This invitation has expired.");
        }

        String setupSecret = totpService.generateBase32Secret();
        String otpauthUri = totpService.buildOtpAuthUri(invite.getEmail(), setupSecret);
        String setupToken = jwtService.generateScopedToken(
                invite.getId().toString(),
                "invite_totp_setup",
                Map.of("secret", setupSecret),
                1800
        );

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("email", invite.getEmail());
        payload.put("role", invite.getRole());
        payload.put("orgId", invite.getOrgId());
        payload.put("expiresAt", invite.getExpiresAt().toString());
        payload.put("setupSecret", setupSecret);
        payload.put("otpauthUri", otpauthUri);
        payload.put("setupToken", setupToken);
        return StaffActionResult.ok(payload);
    }

    @Transactional
    public StaffActionResult acceptInvite(
            String rawToken,
            String fullName,
            String password,
            String phoneRaw,
            String pin,
            String setupToken,
            String totpCode,
            String clientIp,
            String userAgent,
            String deviceInfo
    ) {
        String ip = normalizeIp(clientIp);
        if (rawToken == null || rawToken.isBlank()) {
            return StaffActionResult.fail(400, "Invite token is required.");
        }
        Optional<StaffInvite> opt = inviteRepo.findByTokenHash(SessionService.sha256Hex(rawToken.trim()));
        if (opt.isEmpty()) {
            return StaffActionResult.fail(404, "Invite link is invalid.");
        }
        StaffInvite invite = opt.get();
        Instant now = Instant.now();
        if (invite.getAcceptedAt() != null) {
            return StaffActionResult.fail(410, "This invitation has already been used.");
        }
        if (now.isAfter(invite.getExpiresAt())) {
            return StaffActionResult.fail(410, "This invitation has expired.");
        }
        if (fullName == null || fullName.trim().length() < 2) {
            return StaffActionResult.fail(400, "Please enter your full name.");
        }
        if (!PasswordHashingService.isStrongStaffPassword(password)) {
            return StaffActionResult.fail(400, "Password must be at least 10 characters with uppercase, lowercase, number, and symbol.");
        }

        Map<String, Object> setupClaims = jwtService.validateAndExtractClaims(setupToken);
        if (setupClaims == null || !"invite_totp_setup".equals(setupClaims.get("purpose"))
                || !invite.getId().toString().equals(String.valueOf(setupClaims.get("sub")))) {
            return StaffActionResult.fail(400, "MFA setup session expired. Please reload the invite link.");
        }
        String setupSecret = String.valueOf(setupClaims.get("secret"));
        if (!totpService.verifyCode(setupSecret, totpCode)) {
            return StaffActionResult.fail(400, "Invalid 6-digit authenticator code. Scan the QR / secret and enter the current code.");
        }

        if (userRepo.findByEmailIgnoreCase(invite.getEmail()).isPresent()) {
            return StaffActionResult.fail(409, "Account already exists for this email.");
        }

        String phoneE164 = null;
        if (phoneRaw != null && !phoneRaw.isBlank()) {
            phoneE164 = otpService.normalizePhoneE164(phoneRaw);
            if (phoneE164 == null) {
                return StaffActionResult.fail(400, "Phone number must be valid (e.g., +91 9876543210).");
            }
            if (userRepo.findByPhoneE164(phoneE164).isPresent()) {
                return StaffActionResult.fail(409, "Phone number is already linked to another account.");
            }
        }

        UUID userId = UUID.randomUUID();
        String baseUsername = invite.getEmail();
        User user = new User(userId, baseUsername, passwordHasher.hash(password), invite.getRole(), fullName.trim(), phoneE164);
        user.setEmail(invite.getEmail());
        user.setEmailVerifiedAt(now);
        if (phoneE164 != null) {
            user.setPhoneE164(phoneE164);
            user.setPhoneVerifiedAt(now);
        }
        user.setMfaSecretEncrypted(totpService.encryptSecret(setupSecret));
        user.setMfaEnabled(true);
        user.setStatus("active");
        user.setProfileCompleted(true);
        user.setOrgId(invite.getOrgId());
        if ("HOSPITAL_STAFF".equals(invite.getRole())) {
            user.setAssignedHospitalId(invite.getOrgId());
        } else if ("RESPONDER".equals(invite.getRole()) && invite.getOrgId() != null) {
            user.setAssignedVehicleId(invite.getOrgId());
        }
        if (pin != null && !pin.isBlank()) {
            if (!pin.trim().matches("^\\d{6}$")) {
                return StaffActionResult.fail(400, "Field responder quick PIN must be 6 digits.");
            }
            user.setPinHash(passwordHasher.hash(pin.trim()));
        }
        user.setEnabled(true);
        user.setLastLoginAt(now);
        userRepo.save(user);

        invite.setAcceptedAt(now);
        inviteRepo.save(invite);

        SessionService.IssuedTokens tokens = sessionService.createSession(user, ip, userAgent, deviceInfo);
        auditService.logSecurity(userId, user.getEmail(), "STAFF_INVITE_ACCEPTED", "USER", userId,
                user.getEmail(), ip, "invited", "active", "role=" + invite.getRole());

        return StaffActionResult.okSession(buildSessionResponse(tokens, user), tokens, user);
    }

    @Transactional
    public void requestPasswordReset(String rawEmail, String clientIp) {
        String ip = normalizeIp(clientIp);
        String email = otpService.normalizeEmail(rawEmail);
        if (email == null) {
            return;
        }
        Optional<User> opt = userRepo.findByEmailIgnoreCase(email);
        if (opt.isEmpty()) {
            return;
        }
        User user = opt.get();
        if ("CITIZEN".equalsIgnoreCase(user.getRole()) || !user.isEnabled()) {
            return;
        }

        String rawToken = generateUrlToken();
        Instant now = Instant.now();
        PasswordResetToken reset = new PasswordResetToken();
        reset.setId(UUID.randomUUID());
        reset.setUserId(user.getId());
        reset.setTokenHash(SessionService.sha256Hex(rawToken));
        reset.setExpiresAt(now.plusSeconds(RESET_TTL_SECONDS));
        reset.setCreatedAt(now);
        resetRepo.save(reset);

        String resetUrl = frontendBaseUrl + "/reset-password?token=" + rawToken;
        otpService.resolveTransactionalProvider("email").sendTransactional(
                email,
                "Aegis Dispatch Password Reset",
                "Use this single-use link within 15 minutes to reset your password:\n" + resetUrl
                        + "\nAll existing sessions will be signed out once changed."
        );

        auditService.logSecurity(user.getId(), email, "PASSWORD_RESET_REQUESTED", "USER", user.getId(), email, ip, null, null, null);
    }

    @Transactional
    public StaffActionResult resetPassword(String rawToken, String newPassword, String clientIp) {
        String ip = normalizeIp(clientIp);
        if (rawToken == null || rawToken.isBlank()) {
            return StaffActionResult.fail(400, "Reset token is required.");
        }
        if (!PasswordHashingService.isStrongStaffPassword(newPassword)) {
            return StaffActionResult.fail(400, "Password must be at least 10 characters with uppercase, lowercase, number, and symbol.");
        }
        Optional<PasswordResetToken> opt = resetRepo.findByTokenHash(SessionService.sha256Hex(rawToken.trim()));
        if (opt.isEmpty()) {
            return StaffActionResult.fail(400, "Password reset link is invalid or expired.");
        }
        PasswordResetToken token = opt.get();
        Instant now = Instant.now();
        if (token.getUsedAt() != null || now.isAfter(token.getExpiresAt())) {
            return StaffActionResult.fail(400, "Password reset link is invalid or expired.");
        }

        Optional<User> userOpt = userRepo.findById(token.getUserId());
        if (userOpt.isEmpty()) {
            return StaffActionResult.fail(400, "Account not found.");
        }
        User user = userOpt.get();
        user.setPasswordHash(passwordHasher.hash(newPassword));
        user.setFailedAttempts(0);
        user.setLockedUntil(null);
        user.setForcePasswordChange(false);
        userRepo.save(user);

        token.setUsedAt(now);
        resetRepo.save(token);

        sessionService.revokeAllForUser(user.getId(), ip, "password_reset");
        auditService.logSecurity(user.getId(), user.getUsername(), "PASSWORD_RESET_COMPLETED", "USER", user.getId(), user.getUsername(), ip, null, "REVOKED_ALL_SESSIONS", null);

        return StaffActionResult.ok(Map.of("message", "Password updated. All active sessions have been signed out."));
    }

    @Transactional
    public StaffActionResult responderPhonePinLogin(
            String challengeIdRaw,
            String otpCode,
            String pin,
            String clientIp,
            String userAgent,
            String deviceInfo
    ) {
        String ip = normalizeIp(clientIp);
        if (!responderPhonePinEnabled) {
            return StaffActionResult.fail(403, "Field responder Phone + PIN quick sign-in is disabled by configuration.");
        }
        if (pin == null || !pin.trim().matches("^\\d{6}$")) {
            return StaffActionResult.fail(400, "A valid 6-digit responder PIN is required.");
        }
        UUID challengeId;
        try {
            challengeId = UUID.fromString(challengeIdRaw.trim());
        } catch (Exception e) {
            return StaffActionResult.fail(400, "Invalid verification challenge.");
        }

        OtpService.VerifyOtpResult otpRes = otpService.verifyOtp(challengeId, otpCode, "responder_login", ip);
        if (!otpRes.success()) {
            return StaffActionResult.fail(otpRes.httpStatus(), otpRes.error());
        }

        Optional<User> opt = userRepo.findByPhoneE164(otpRes.identifier());
        if (opt.isEmpty()) {
            return StaffActionResult.fail(401, "Invalid credentials.");
        }
        User user = opt.get();
        String role = canonicalRole(user.getRole());
        if (!"RESPONDER".equals(role) && !"PARAMEDIC".equals(role)) {
            return StaffActionResult.fail(401, "Invalid credentials.");
        }
        if (!user.isEnabled() || !"active".equalsIgnoreCase(user.getStatus()) || user.getPinHash() == null) {
            return StaffActionResult.fail(401, "Responder quick PIN is not configured for this account.");
        }
        if (!passwordHasher.verify(pin.trim(), user.getPinHash())) {
            auditService.logSecurity(user.getId(), user.getUsername(), "RESPONDER_PIN_FAILED", "USER", user.getId(), OtpService.mask(user.getPhoneE164()), ip, null, null, null);
            return StaffActionResult.fail(401, "Invalid credentials.");
        }

        user.setLastLoginAt(Instant.now());
        userRepo.save(user);
        SessionService.IssuedTokens tokens = sessionService.createSession(user, ip, userAgent, deviceInfo);
        auditService.logSecurity(user.getId(), user.getUsername(), "RESPONDER_PHONE_PIN_LOGIN", "SESSION", tokens.session().getId(), OtpService.mask(user.getPhoneE164()), ip, null, role, null);
        return StaffActionResult.okSession(buildSessionResponse(tokens, user), tokens, user);
    }

    public List<Map<String, Object>> listInvites(Map<String, Object> callerClaims) {
        String callerRole = canonicalRole(String.valueOf(callerClaims.get("role")));
        String callerOrgId = callerClaims.get("org_id") != null ? String.valueOf(callerClaims.get("org_id")) : null;
        List<StaffInvite> list = "ADMIN".equals(callerRole)
                ? inviteRepo.findAllByOrderByCreatedAtDesc()
                : (callerOrgId != null ? inviteRepo.findByOrgIdOrderByCreatedAtDesc(callerOrgId) : List.of());
        Instant now = Instant.now();
        return list.stream().map(i -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i.getId().toString());
            m.put("email", i.getEmail());
            m.put("role", i.getRole());
            m.put("orgId", i.getOrgId());
            m.put("expiresAt", i.getExpiresAt().toString());
            m.put("acceptedAt", i.getAcceptedAt() != null ? i.getAcceptedAt().toString() : null);
            m.put("status", i.getAcceptedAt() != null ? "ACCEPTED" : (now.isAfter(i.getExpiresAt()) ? "EXPIRED" : "PENDING"));
            m.put("createdAt", i.getCreatedAt().toString());
            return m;
        }).toList();
    }

    public boolean isResponderPhonePinEnabled() {
        return responderPhonePinEnabled;
    }

    public Map<String, Object> buildSessionResponse(SessionService.IssuedTokens tokens, User user) {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("id", user.getId().toString());
        u.put("username", user.getUsername());
        u.put("role", canonicalRole(user.getRole()));
        u.put("fullName", user.getFullName());
        u.put("userLabel", user.getFullName());
        u.put("phoneE164", user.getPhoneE164());
        u.put("email", user.getEmail());
        u.put("orgId", user.getOrgId() != null ? user.getOrgId() : user.getAssignedHospitalId());
        u.put("assignedVehicleId", user.getAssignedVehicleId());
        u.put("assignedHospitalId", user.getAssignedHospitalId());
        u.put("profileCompleted", user.isProfileCompleted());
        u.put("mfaEnabled", user.isMfaEnabled());
        u.put("forcePasswordChange", user.isForcePasswordChange());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("accessToken", tokens.accessToken());
        res.put("token", tokens.accessToken()); // backwards compat field
        res.put("sessionId", tokens.session().getId().toString());
        res.put("role", canonicalRole(user.getRole()));
        res.put("userLabel", user.getFullName());
        res.put("assignedVehicleId", user.getAssignedVehicleId());
        res.put("assignedHospitalId", user.getAssignedHospitalId());
        res.put("forcePasswordChange", user.isForcePasswordChange());
        res.put("user", u);
        return res;
    }

    private boolean isIpAllowedForAdmin(String ip) {
        if (adminAllowedIps.isEmpty()) return true;
        return adminAllowedIps.contains(ip);
    }

    private void notifyLockoutEmail(User user, String ip) {
        if (user.getEmail() == null || user.getEmail().isBlank()) return;
        try {
            otpService.resolveTransactionalProvider("email").sendTransactional(
                    user.getEmail(),
                    "Aegis Security Alert: Temporary Account Lockout",
                    "Your Aegis staff account was locked for 15 minutes after 5 failed sign-in attempts from IP " + ip + "."
            );
        } catch (Exception e) {
            log.warn("Failed to deliver lockout alert email: {}", e.getMessage());
        }
    }

    private String generateUrlToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String canonicalRole(String raw) {
        if (raw == null) return "CITIZEN";
        String up = raw.trim().toUpperCase();
        return switch (up) {
            case "PARAMEDIC" -> "RESPONDER";
            case "HOSPITAL" -> "HOSPITAL_STAFF";
            default -> up;
        };
    }

    private static String normalizeIp(String ip) {
        return (ip == null || ip.isBlank()) ? "local" : ip.trim();
    }
}
