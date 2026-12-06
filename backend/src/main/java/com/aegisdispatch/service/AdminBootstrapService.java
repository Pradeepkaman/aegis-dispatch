package com.aegisdispatch.service;

import com.aegisdispatch.model.User;
import com.aegisdispatch.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Service
public class AdminBootstrapService implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapService.class);

    private final UserRepository userRepository;
    private final String adminUsername;
    private final String adminPassword;
    private final String adminEmail;
    private final String adminTotpSecret;
    private final String appEnv;
    private final TotpService totpService;
    private final AuditService auditService;

    public AdminBootstrapService(
            UserRepository userRepository,
            String adminUsername,
            String adminPassword
    ) {
        this(userRepository, null, null, adminUsername, adminPassword, "admin@aegis.local", "", "development");
    }

    @Autowired
    public AdminBootstrapService(
            UserRepository userRepository,
            TotpService totpService,
            AuditService auditService,
            @Value("${app.admin.username:${AEGIS_ADMIN_USERNAME:admin}}") String adminUsername,
            @Value("${app.admin.password:${AEGIS_ADMIN_PASSWORD:Admin@Aegis2026}}") String adminPassword,
            @Value("${app.admin.email:${AEGIS_ADMIN_EMAIL:admin@aegis.local}}") String adminEmail,
            @Value("${app.admin.totp-secret:${AEGIS_ADMIN_TOTP_SECRET:}}") String adminTotpSecret,
            @Value("${app.env:development}") String appEnv
    ) {
        this.userRepository = userRepository;
        this.totpService = totpService;
        this.auditService = auditService;
        this.adminUsername = adminUsername;
        this.adminPassword = adminPassword;
        this.adminEmail = adminEmail != null ? adminEmail.trim().toLowerCase() : "admin@aegis.local";
        this.adminTotpSecret = adminTotpSecret == null ? "" : adminTotpSecret.trim();
        this.appEnv = appEnv == null ? "development" : appEnv.trim().toLowerCase();
    }

    @Override
    public void run(String... args) {
        List<String> argList = args != null ? Arrays.asList(args) : List.of();
        boolean cliSeed = argList.contains("--seed-admin") || argList.contains("--seed-admin-only");
        boolean cliSeedOnly = argList.contains("--seed-admin-only");

        if (userRepository.existsByRole("ADMIN")) {
            if (totpService != null) {
                normalizeExistingAdmins(cliSeed);
            } else {
                log.info("System administrator account exists. Skipping bootstrap.");
            }
            if (cliSeedOnly) {
                log.info("CLI admin seed completed (--seed-admin-only).");
            }
            return;
        }

        UUID adminId = UUID.randomUUID();
        String hashedPassword = JwtService.hashPassword(adminPassword);
        User admin = new User(adminId, adminUsername, hashedPassword, "ADMIN", "System Administrator", "+919800000000");
        admin.setEmail(adminEmail);
        admin.setEmailVerifiedAt(Instant.now());
        admin.setStatus("active");
        admin.setProfileCompleted(true);
        admin.setForcePasswordChange(true);
        admin.setEnabled(true);

        if (totpService != null) {
            if (!adminTotpSecret.isBlank()) {
                admin.setMfaSecretEncrypted(totpService.encryptSecret(adminTotpSecret));
                admin.setMfaEnabled(true);
            } else if (cliSeed) {
                String generatedSecret = totpService.generateBase32Secret();
                admin.setMfaSecretEncrypted(totpService.encryptSecret(generatedSecret));
                admin.setMfaEnabled(true);
                String uri = totpService.buildOtpAuthUri(adminEmail, generatedSecret);
                log.info("[CLI_ADMIN_SEED] Mandatory TOTP Secret enrolled for '{}'. URI: {}", adminEmail, uri);
            }
        }

        userRepository.save(admin);

        if (auditService != null) {
            auditService.logSecurity(adminId, "bootstrap", "ADMIN_BOOTSTRAPPED", "USER", adminId,
                    adminEmail, "local", null, "ADMIN", "cliSeed=" + cliSeed);
        }

        // NEVER log the password
        log.info("Bootstrapped administrator account '{}' ({}) with Argon2id hash.", adminUsername, adminEmail);
    }

    private void normalizeExistingAdmins(boolean cliSeed) {
        List<User> admins = userRepository.findByRole("ADMIN");
        for (User admin : admins) {
            boolean dirty = false;
            if (admin.getEmail() == null || admin.getEmail().isBlank()) {
                admin.setEmail(adminEmail);
                admin.setEmailVerifiedAt(Instant.now());
                dirty = true;
            }
            if (admin.getStatus() == null || admin.getStatus().isBlank()) {
                admin.setStatus("active");
                dirty = true;
            }
            if (!admin.isProfileCompleted()) {
                admin.setProfileCompleted(true);
                dirty = true;
            }
            if (!adminTotpSecret.isBlank() && (admin.getMfaSecretEncrypted() == null || !admin.isMfaEnabled())) {
                admin.setMfaSecretEncrypted(totpService.encryptSecret(adminTotpSecret));
                admin.setMfaEnabled(true);
                dirty = true;
            } else if (cliSeed && !admin.isMfaEnabled()) {
                String generatedSecret = totpService.generateBase32Secret();
                admin.setMfaSecretEncrypted(totpService.encryptSecret(generatedSecret));
                admin.setMfaEnabled(true);
                dirty = true;
                String uri = totpService.buildOtpAuthUri(admin.getEmail(), generatedSecret);
                log.info("[CLI_ADMIN_SEED] Enrolled TOTP for existing admin '{}'. URI: {}", admin.getEmail(), uri);
            }
            if (dirty) {
                userRepository.save(admin);
            }
        }
        if ("production".equals(appEnv)) {
            log.info("Verified administrator account state in production mode.");
        }
    }
}
