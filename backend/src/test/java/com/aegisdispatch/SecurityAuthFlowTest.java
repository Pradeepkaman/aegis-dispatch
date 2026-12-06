package com.aegisdispatch;

import com.aegisdispatch.model.*;
import com.aegisdispatch.repository.*;
import com.aegisdispatch.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aegis_sec_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "app.env=development"
})
class SecurityAuthFlowTest {

    @Autowired private OtpService otpService;
    @Autowired private AuthService authService;
    @Autowired private StaffAuthService staffAuthService;
    @Autowired private SessionService sessionService;
    @Autowired private TotpService totpService;
    @Autowired private UserRepository userRepository;
    @Autowired private OtpChallengeRepository otpChallengeRepository;
    @Autowired private UserSessionRepository sessionRepository;
    @Autowired private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void testOtpSecurityCountryAllowlistLockoutAndSingleUse() {
        // 1. E.164 normalization & country allowlist (+91 only by default)
        assertEquals("+919876543210", otpService.normalizePhoneE164("98765 43210"));
        OtpService.RequestOtpResult foreign = otpService.requestOtp("sms", "+14155552671", "citizen_login", "10.0.0.1", null);
        assertFalse(foreign.success());
        assertEquals(403, foreign.httpStatus());

        // 2. Valid request creates challenge with 5 max attempts and 30s cooldown
        String uniquePhone = "+919" + String.format("%09d", Math.abs(UUID.randomUUID().hashCode()) % 1_000_000_000);
        OtpService.RequestOtpResult req = otpService.requestOtp("sms", uniquePhone, "citizen_login", "10.0.0.2", null);
        assertTrue(req.success());
        assertNotNull(req.challengeId());
        assertEquals(30, req.resendAfter());

        // Resend cooldown enforced immediately
        OtpService.RequestOtpResult tooSoon = otpService.requestOtp("sms", uniquePhone, "citizen_login", "10.0.0.2", null);
        assertFalse(tooSoon.success());
        assertEquals(429, tooSoon.httpStatus());

        // 3. Stored code must be HMAC-hashed (never plaintext "123456")
        OtpChallenge stored = otpChallengeRepository.findById(req.challengeId()).orElseThrow();
        assertNotEquals("123456", stored.getCodeHash());
        assertEquals(64, stored.getCodeHash().length());

        // 4. 5 wrong attempts invalidate challenge
        for (int i = 0; i < 5; i++) {
            OtpService.VerifyOtpResult bad = otpService.verifyOtp(req.challengeId(), "000000", "citizen_login", "10.0.0.2");
            assertFalse(bad.success());
            assertEquals(4 - i, bad.attemptsRemaining());
        }
        OtpService.VerifyOtpResult afterLockout = otpService.verifyOtp(req.challengeId(), "123456", "citizen_login", "10.0.0.2");
        assertFalse(afterLockout.success());
    }

    @Test
    void testMockOtpStartupGuardFailsInProduction() {
        OtpProviderStartupGuard guard = new OtpProviderStartupGuard("production", "mock", "resend");
        assertThrows(IllegalStateException.class, guard::validate);
    }

    @Test
    void testCitizenCreatedOnlyAfterVerifyAndRefreshReuseRevokesFamily() {
        String phone = "+919" + String.format("%09d", Math.abs(UUID.randomUUID().hashCode()) % 1_000_000_000);
        assertTrue(userRepository.findByPhoneE164(phone).isEmpty());

        OtpService.RequestOtpResult req = otpService.requestOtp("sms", phone, "citizen_login", "10.0.0.9", null);
        assertTrue(req.success());

        // Before OTP verify, user MUST NOT exist
        assertTrue(userRepository.findByPhoneE164(phone).isEmpty());

        AuthService.CitizenSessionResult ver = authService.verifyCitizenOtpUnified(
                req.challengeId(), "123456", "10.0.0.9", "JUnit-Agent", "Test Phone"
        );
        assertTrue(ver.success());
        assertEquals("CITIZEN", ver.user().getRole());
        assertFalse(ver.user().isProfileCompleted());
        assertTrue(userRepository.findByPhoneE164(phone).isPresent());

        // Refresh rotation + reuse detection
        String rawRefresh1 = ver.tokens().rawRefreshToken();
        Optional<SessionService.IssuedTokens> rotated = sessionService.rotateRefreshToken(rawRefresh1, "10.0.0.9", "JUnit-Agent");
        assertTrue(rotated.isPresent());
        String rawRefresh2 = rotated.get().rawRefreshToken();
        assertNotEquals(rawRefresh1, rawRefresh2);
        UUID session2Id = rotated.get().session().getId();
        assertTrue(sessionService.isSessionActive(session2Id));

        // Reuse of old refresh token #1 revokes ENTIRE family including #2!
        Optional<SessionService.IssuedTokens> reuseAttempt = sessionService.rotateRefreshToken(rawRefresh1, "10.0.0.9", "Evil-Agent");
        assertTrue(reuseAttempt.isEmpty());
        assertFalse(sessionService.isSessionActive(session2Id));
        assertTrue(sessionService.rotateRefreshToken(rawRefresh2, "10.0.0.9", "JUnit-Agent").isEmpty());
    }

    @Test
    void testStaffInviteToTotpMfaLoginAndLockoutAndRbac() throws Exception {
        // 1. Lookup admin and ensure TOTP secret
        User admin = userRepository.findByRole("ADMIN").get(0);
        String adminSecret = totpService.generateBase32Secret();
        admin.setMfaSecretEncrypted(totpService.encryptSecret(adminSecret));
        admin.setMfaEnabled(true);
        admin.setFailedAttempts(0);
        admin.setLockedUntil(null);
        userRepository.save(admin);

        // 2. Admin MFA login
        StaffAuthService.StaffActionResult adminStep1 = staffAuthService.loginPasswordStep(
                admin.getEmail(), "Admin@Aegis2026", true, "127.0.0.1"
        );
        assertTrue(adminStep1.success());
        String adminMfaToken = String.valueOf(adminStep1.payload().get("mfaToken"));
        String adminTotp = totpService.generateCurrentCode(adminSecret);
        StaffAuthService.StaffActionResult adminStep2 = staffAuthService.verifyMfaAndIssueSession(
                adminMfaToken, adminTotp, "totp", null, "127.0.0.1", "JUnit", "Admin Browser"
        );
        assertTrue(adminStep2.success());
        String adminJwt = adminStep2.tokens().accessToken();

        // 3. Admin creates DISPATCHER invite (48h single-use)
        String staffEmail = "dispatcher." + UUID.randomUUID().toString().substring(0, 6) + "@aegis.local";
        Map<String, Object> adminClaims = Map.of("role", "ADMIN", "sub", admin.getUsername(), "userId", admin.getId().toString());
        StaffAuthService.StaffActionResult inviteRes = staffAuthService.createInvite(
                adminClaims, staffEmail, "DISPATCHER", "HQ-BLR", "127.0.0.1"
        );
        assertTrue(inviteRes.success());
        String inviteUrl = String.valueOf(inviteRes.payload().get("inviteUrl"));
        String rawInviteToken = inviteUrl.substring(inviteUrl.indexOf("token=") + 6);

        // 4. Staff inspects invite and activates with strong password + TOTP
        StaffAuthService.StaffActionResult infoRes = staffAuthService.inspectInvite(rawInviteToken);
        assertTrue(infoRes.success());
        String setupSecret = String.valueOf(infoRes.payload().get("setupSecret"));
        String setupToken = String.valueOf(infoRes.payload().get("setupToken"));
        String staffTotp = totpService.generateCurrentCode(setupSecret);

        StaffAuthService.StaffActionResult acceptRes = staffAuthService.acceptInvite(
                rawInviteToken, "Inspector Vikram", "StrongPass!2026", "+919811112222", "654321",
                setupToken, staffTotp, "127.0.0.1", "JUnit", "Dispatch Workstation"
        );
        assertTrue(acceptRes.success());
        assertEquals("DISPATCHER", acceptRes.user().getRole());

        // Single-use invite cannot be reused
        assertFalse(staffAuthService.inspectInvite(rawInviteToken).success());

        // 5. Lockout after 5 failed password attempts
        for (int i = 0; i < 5; i++) {
            StaffAuthService.StaffActionResult bad = staffAuthService.loginPasswordStep(staffEmail, "WrongPass123!", false, "127.0.0.1");
            assertFalse(bad.success());
        }
        StaffAuthService.StaffActionResult locked = staffAuthService.loginPasswordStep(staffEmail, "StrongPass!2026", false, "127.0.0.1");
        assertFalse(locked.success());
        assertEquals(423, locked.httpStatus());

        // 6. RBAC HTTP verification via MockMvc
        mockMvc.perform(get("/api/dashboard"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + acceptRes.tokens().accessToken()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk());

        // Guest SOS succeeds without login and returns flagged tracking token
        MvcResult sosResult = mockMvc.perform(post("/api/sos/guest")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"+919822223333\",\"latitude\":12.9716,\"longitude\":77.5946,\"address\":\"MG Road\",\"type\":\"CARDIAC\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.emergencyId").isNotEmpty())
                .andExpect(jsonPath("$.trackingToken").isNotEmpty())
                .andReturn();

        Map<?, ?> sosBody = mapper.readValue(sosResult.getResponse().getContentAsString(), Map.class);
        mockMvc.perform(get("/api/sos/guest/" + sosBody.get("emergencyId"))
                .param("token", String.valueOf(sosBody.get("trackingToken"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priority").value("CRITICAL"));
    }
}
