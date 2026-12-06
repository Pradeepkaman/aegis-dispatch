package com.aegisdispatch.service;

import com.aegisdispatch.model.OtpChallenge;
import com.aegisdispatch.repository.OtpChallengeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Cryptographic OTP challenge lifecycle service:
 * - E.164 phone & email normalization
 * - HMAC-SHA256 hashed 6-digit codes, 5 min TTL, max 5 verify attempts
 * - 30s resend cooldown, 5/hr identifier, 20/hr IP, daily toll-fraud caps
 * - Country allowlist (default +91) & optional Turnstile CAPTCHA check
 */
@Service
public class OtpService {

    public static final int RESEND_COOLDOWN_SECONDS = 30;
    public static final int CHALLENGE_TTL_SECONDS = 300;
    public static final int MAX_ATTEMPTS = 5;
    private static final int MAX_SENDS_PER_IDENTIFIER_HOUR = 5;
    private static final int MAX_SENDS_PER_IP_HOUR = 20;

    private final OtpChallengeRepository challengeRepo;
    private final SmsOtpProvider smsProvider;
    private final EmailOtpProvider emailProvider;
    private final MockOtpProvider mockProvider;
    private final AuditService auditService;

    private final SecureRandom secureRandom = new SecureRandom();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final String hmacSecret;
    private final List<String> allowedCountryPrefixes;
    private final int dailyPerNumberCap;
    private final int dailyGlobalCap;
    private final String smsAppHash;
    private final boolean captchaEnabled;
    private final String captchaSecret;

    public OtpService(
            OtpChallengeRepository challengeRepo,
            SmsOtpProvider smsProvider,
            EmailOtpProvider emailProvider,
            MockOtpProvider mockProvider,
            AuditService auditService,
            @Value("${app.otp.hmac-secret:aegis-otp-hmac-secret-2026}") String hmacSecret,
            @Value("${app.otp.country-allowlist:+91}") String countryAllowlist,
            @Value("${app.otp.daily-per-number-cap:15}") int dailyPerNumberCap,
            @Value("${app.otp.daily-global-cap:2000}") int dailyGlobalCap,
            @Value("${app.otp.sms-app-hash:}") String smsAppHash,
            @Value("${app.otp.captcha-enabled:false}") boolean captchaEnabled,
            @Value("${app.otp.captcha-secret:}") String captchaSecret
    ) {
        this.challengeRepo = challengeRepo;
        this.smsProvider = smsProvider;
        this.emailProvider = emailProvider;
        this.mockProvider = mockProvider;
        this.auditService = auditService;
        this.hmacSecret = hmacSecret;
        this.allowedCountryPrefixes = Arrays.stream(countryAllowlist.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        this.dailyPerNumberCap = dailyPerNumberCap;
        this.dailyGlobalCap = dailyGlobalCap;
        this.smsAppHash = smsAppHash;
        this.captchaEnabled = captchaEnabled;
        this.captchaSecret = captchaSecret;
    }

    public record RequestOtpResult(boolean success, UUID challengeId, int resendAfter, String error, int httpStatus) {}
    public record VerifyOtpResult(boolean success, String identifier, String channel, int attemptsRemaining, String error, int httpStatus) {}

    public String normalizePhoneE164(String rawPhone) {
        if (rawPhone == null) return null;
        String stripped = rawPhone.replaceAll("[\\s\\-()]", "");
        if (stripped.startsWith("00")) {
            stripped = "+" + stripped.substring(2);
        }
        if (!stripped.startsWith("+")) {
            String digits = stripped.replaceAll("[^0-9]", "");
            if (digits.length() == 10 && digits.matches("[6-9]\\d{9}")) {
                stripped = "+91" + digits;
            } else if (digits.length() == 12 && digits.startsWith("91")) {
                stripped = "+" + digits;
            } else {
                return null;
            }
        }
        if (!stripped.matches("^\\+[1-9]\\d{7,14}$")) {
            return null;
        }
        if (stripped.startsWith("+91") && !stripped.matches("^\\+91[6-9]\\d{9}$")) {
            return null;
        }
        return stripped;
    }

    public String normalizeEmail(String rawEmail) {
        if (rawEmail == null) return null;
        String clean = rawEmail.trim().toLowerCase();
        if (!clean.matches("^[a-z0-9._%+\\-]+@[a-z0-9.\\-]+\\.[a-z]{2,}$")) {
            return null;
        }
        return clean;
    }

    public String normalizeIdentifier(String channel, String rawIdentifier) {
        if ("sms".equalsIgnoreCase(channel)) {
            return normalizePhoneE164(rawIdentifier);
        }
        if ("email".equalsIgnoreCase(channel)) {
            return normalizeEmail(rawIdentifier);
        }
        return null;
    }

    @Transactional
    public RequestOtpResult requestOtp(String rawChannel, String rawIdentifier, String purpose, String clientIp, String captchaToken) {
        String channel = rawChannel == null ? "" : rawChannel.trim().toLowerCase();
        if (!"sms".equals(channel) && !"email".equals(channel)) {
            return new RequestOtpResult(false, null, 0, "Channel must be 'sms' or 'email'.", 400);
        }

        String normalized = normalizeIdentifier(channel, rawIdentifier);
        if (normalized == null) {
            return new RequestOtpResult(false, null, 0,
                    "sms".equals(channel)
                            ? "Please enter a valid mobile number (e.g., +91 9876543210)."
                            : "Please enter a valid email address.",
                    400);
        }

        if ("sms".equals(channel) && !allowedCountryPrefixes.isEmpty()) {
            boolean allowed = allowedCountryPrefixes.stream().anyMatch(normalized::startsWith);
            if (!allowed) {
                return new RequestOtpResult(false, null, 0, "SMS verification is not enabled for this country code.", 403);
            }
        }

        Instant now = Instant.now();
        String effectiveIp = (clientIp == null || clientIp.isBlank()) ? "local" : clientIp.trim();

        // 1. Check 30s resend cooldown
        List<OtpChallenge> recentForIdentifier = challengeRepo.findByIdentifierOrderByCreatedAtDesc(normalized);
        if (!recentForIdentifier.isEmpty()) {
            OtpChallenge latest = recentForIdentifier.get(0);
            long secondsSince = Duration.between(latest.getCreatedAt(), now).getSeconds();
            if (secondsSince < RESEND_COOLDOWN_SECONDS) {
                int waitSec = (int) (RESEND_COOLDOWN_SECONDS - secondsSince);
                return new RequestOtpResult(false, null, waitSec,
                        "Please wait " + waitSec + "s before requesting another code.", 429);
            }
        }

        // 2. Per-identifier hourly & daily caps
        long sentLastHour = challengeRepo.countByIdentifierAndCreatedAtAfter(normalized, now.minusSeconds(3600));
        if (sentLastHour >= MAX_SENDS_PER_IDENTIFIER_HOUR) {
            auditService.logSecurity(null, "system", "OTP_RATE_LIMITED", "OTP_CHALLENGE", null, mask(normalized), effectiveIp, null, null, "hourly_identifier_cap");
            return new RequestOtpResult(false, null, 300, "Too many OTP requests. Please try again later.", 429);
        }

        if (captchaEnabled && sentLastHour >= 3 && !verifyTurnstileCaptcha(captchaToken, effectiveIp)) {
            return new RequestOtpResult(false, null, 0, "Security verification required. Please complete the CAPTCHA.", 400);
        }

        long sentToday = challengeRepo.countByIdentifierAndCreatedAtAfter(normalized, now.minusSeconds(86400));
        if (sentToday >= dailyPerNumberCap) {
            auditService.logSecurity(null, "system", "OTP_DAILY_CAP_HIT", "OTP_CHALLENGE", null, mask(normalized), effectiveIp, null, null, "daily_identifier_cap");
            return new RequestOtpResult(false, null, 3600, "Daily verification limit reached for this identifier.", 429);
        }

        // 3. Per-IP hourly & global daily toll-fraud caps
        long ipLastHour = challengeRepo.countByIpAndCreatedAtAfter(effectiveIp, now.minusSeconds(3600));
        if (ipLastHour >= MAX_SENDS_PER_IP_HOUR) {
            auditService.logSecurity(null, "system", "OTP_IP_RATE_LIMITED", "OTP_CHALLENGE", null, mask(normalized), effectiveIp, null, null, "hourly_ip_cap");
            return new RequestOtpResult(false, null, 300, "Too many verification requests from this network.", 429);
        }

        long globalToday = challengeRepo.countByCreatedAtAfter(now.minusSeconds(86400));
        if (globalToday >= dailyGlobalCap) {
            auditService.logSecurity(null, "system", "OTP_GLOBAL_CAP_HIT", "OTP_CHALLENGE", null, null, effectiveIp, null, null, "global_daily_cap");
            return new RequestOtpResult(false, null, 3600, "Verification service is temporarily busy. Please try again later.", 503);
        }

        // 4. Invalidate previous active challenges for same identifier + purpose
        String effectivePurpose = (purpose == null || purpose.isBlank()) ? "login" : purpose.trim().toLowerCase();
        for (OtpChallenge old : recentForIdentifier) {
            if (old.getConsumedAt() == null && effectivePurpose.equalsIgnoreCase(old.getPurpose())) {
                old.setConsumedAt(now);
                challengeRepo.save(old);
            }
        }

        // 5. Generate cryptographic 6-digit OTP and store HMAC hash
        String code = String.format("%06d", secureRandom.nextInt(1_000_000));
        OtpChallenge challenge = new OtpChallenge();
        challenge.setId(UUID.randomUUID());
        challenge.setIdentifier(normalized);
        challenge.setChannel(channel);
        challenge.setCodeHash(hmacSha256(code));
        challenge.setPurpose(effectivePurpose);
        challenge.setAttempts(0);
        challenge.setExpiresAt(now.plusSeconds(CHALLENGE_TTL_SECONDS));
        challenge.setIp(effectiveIp);
        challenge.setCreatedAt(now);
        challengeRepo.save(challenge);

        // 6. Dispatch via configured provider
        String smsBody = formatSmsText(code);
        OtpProvider provider = resolveProvider(channel);
        provider.sendOtp(normalized, code, smsBody);

        auditService.logSecurity(null, mask(normalized), "OTP_SENT", "OTP_CHALLENGE", challenge.getId(),
                mask(normalized), effectiveIp, null, channel, "purpose=" + effectivePurpose + ";provider=" + provider.providerName());

        return new RequestOtpResult(true, challenge.getId(), RESEND_COOLDOWN_SECONDS, null, 200);
    }

    @Transactional
    public VerifyOtpResult verifyOtp(UUID challengeId, String code, String expectedPurpose, String clientIp) {
        if (challengeId == null || code == null || !code.trim().matches("^\\d{6}$")) {
            return new VerifyOtpResult(false, null, null, 0, "Please enter a valid 6-digit verification code.", 400);
        }

        Optional<OtpChallenge> opt = challengeRepo.findById(challengeId);
        if (opt.isEmpty()) {
            return new VerifyOtpResult(false, null, null, 0, "Verification challenge not found or expired.", 401);
        }

        OtpChallenge challenge = opt.get();
        String effectiveIp = (clientIp == null || clientIp.isBlank()) ? "local" : clientIp.trim();

        if (expectedPurpose != null && !expectedPurpose.equalsIgnoreCase(challenge.getPurpose())) {
            return new VerifyOtpResult(false, null, null, 0, "Invalid verification challenge purpose.", 401);
        }

        if (challenge.getConsumedAt() != null) {
            return new VerifyOtpResult(false, null, null, 0, "Verification code has already been used or invalidated. Please request a new code.", 401);
        }

        Instant now = Instant.now();
        if (now.isAfter(challenge.getExpiresAt())) {
            challenge.setConsumedAt(now);
            challengeRepo.save(challenge);
            return new VerifyOtpResult(false, null, null, 0, "Verification code has expired. Please request a new code.", 401);
        }

        if (challenge.getAttempts() >= MAX_ATTEMPTS) {
            challenge.setConsumedAt(now);
            challengeRepo.save(challenge);
            return new VerifyOtpResult(false, null, null, 0, "Too many failed attempts. Please request a new code.", 401);
        }

        String submittedHash = hmacSha256(code.trim());
        boolean hashMatches = MessageDigest.isEqual(
                submittedHash.getBytes(StandardCharsets.UTF_8),
                challenge.getCodeHash().getBytes(StandardCharsets.UTF_8)
        );

        // Allow fixed code 123456 ONLY when mock provider is active AND APP_ENV != production
        boolean devFixedMatches = isMockActive(challenge.getChannel())
                && !mockProvider.isProductionEnv()
                && MessageDigest.isEqual("123456".getBytes(StandardCharsets.UTF_8), code.trim().getBytes(StandardCharsets.UTF_8));

        if (!hashMatches && !devFixedMatches) {
            int nextAttempts = challenge.getAttempts() + 1;
            challenge.setAttempts(nextAttempts);
            if (nextAttempts >= MAX_ATTEMPTS) {
                challenge.setConsumedAt(now);
            }
            challengeRepo.save(challenge);

            int remaining = Math.max(0, MAX_ATTEMPTS - nextAttempts);
            auditService.logSecurity(null, mask(challenge.getIdentifier()), "OTP_VERIFY_FAILED", "OTP_CHALLENGE",
                    challenge.getId(), mask(challenge.getIdentifier()), effectiveIp, null, null, "attempts=" + nextAttempts);

            String msg = remaining == 0
                    ? "Too many incorrect attempts. Please request a new verification code."
                    : "Incorrect verification code. " + remaining + " attempt(s) remaining.";
            return new VerifyOtpResult(false, null, null, remaining, msg, 401);
        }

        challenge.setConsumedAt(now);
        challengeRepo.save(challenge);

        auditService.logSecurity(null, mask(challenge.getIdentifier()), "OTP_VERIFIED", "OTP_CHALLENGE",
                challenge.getId(), mask(challenge.getIdentifier()), effectiveIp, null, "CONSUMED", "channel=" + challenge.getChannel());

        return new VerifyOtpResult(true, challenge.getIdentifier(), challenge.getChannel(), MAX_ATTEMPTS - challenge.getAttempts(), null, 200);
    }

    private OtpProvider resolveProvider(String channel) {
        if ("sms".equals(channel)) {
            return smsProvider.isMock() ? mockProvider : smsProvider;
        }
        return emailProvider.isMock() ? mockProvider : emailProvider;
    }

    private boolean isMockActive(String channel) {
        return resolveProvider(channel).isMock();
    }

    public OtpProvider resolveTransactionalProvider(String channel) {
        return resolveProvider(channel);
    }

    private String formatSmsText(String otpCode) {
        String base = "<#> " + otpCode + " is your Aegis verification code. Valid for 5 minutes. Do not share it with anyone.";
        if (smsAppHash != null && !smsAppHash.isBlank()) {
            return base + " " + smsAppHash.trim();
        }
        return base;
    }

    public String hmacSha256(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : raw) {
                String h = Integer.toHexString(0xff & b);
                if (h.length() == 1) hex.append('0');
                hex.append(h);
            }
            return hex.toString();
        } catch (Exception e) {
            throw new RuntimeException("HMAC calculation failed", e);
        }
    }

    private boolean verifyTurnstileCaptcha(String token, String ip) {
        if (captchaSecret == null || captchaSecret.isBlank()) return true;
        if (token == null || token.isBlank()) return false;
        try {
            String form = "secret=" + captchaSecret + "&response=" + token + "&remoteip=" + ip;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://challenges.cloudflare.com/turnstile/v0/siteverify"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            Map<?, ?> parsed = objectMapper.readValue(res.body(), Map.class);
            return Boolean.TRUE.equals(parsed.get("success"));
        } catch (Exception e) {
            return false;
        }
    }

    public static String mask(String identifier) {
        if (identifier == null) return "****";
        if (identifier.contains("@")) {
            int idx = identifier.indexOf('@');
            if (idx <= 2) return "***" + identifier.substring(idx);
            return identifier.substring(0, 2) + "***" + identifier.substring(idx);
        }
        if (identifier.length() <= 4) return "****";
        return identifier.substring(0, Math.min(3, identifier.length())) + "****" + identifier.substring(identifier.length() - 4);
    }
}
