package com.aegisdispatch.service;

import com.aegisdispatch.model.EmergencyContact;
import com.aegisdispatch.model.MedicalProfile;
import com.aegisdispatch.model.User;
import com.aegisdispatch.repository.EmergencyContactRepository;
import com.aegisdispatch.repository.MedicalProfileRepository;
import com.aegisdispatch.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final OtpService otpService;
    private final SessionService sessionService;
    private final MedicalProfileRepository medicalProfileRepository;
    private final EmergencyContactRepository emergencyContactRepository;
    private final AuditService auditService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // In-memory rate limiter: IP -> List of attempt timestamps
    private final Map<String, List<Long>> loginRateLimiter = new ConcurrentHashMap<>();
    private final Map<String, List<Long>> sosRateLimiter = new ConcurrentHashMap<>();

    // In-memory Citizen 2FA OTP store: normalized phone/username -> OtpChallenge
    private static final long OTP_TTL_MS = 5 * 60 * 1000L;
    private static final int OTP_MAX_ATTEMPTS = 5;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, OtpChallenge> otpChallenges = new ConcurrentHashMap<>();

    private record OtpChallenge(String otpCode, long expiresAtMs, int attemptsRemaining, String canonicalUsername) {}

    public record OtpRequestResult(
            boolean success,
            String error,
            String maskedPhone,
            int expiresInSeconds,
            String devOtp
    ) {}

    public record AuthResult(
            boolean success,
            String error,
            String token,
            String role,
            String userLabel,
            String subLabel,
            String badgeNumber,
            String unitId,
            String vehicleId,
            String hospitalId,
            boolean forcePasswordChange,
            Map<String, Object> citizenProfile
    ) {
        public AuthResult(boolean success, String error, String token, String role,
                          String userLabel, String subLabel, String badgeNumber,
                          String unitId, String vehicleId, String hospitalId,
                          Map<String, Object> citizenProfile) {
            this(success, error, token, role, userLabel, subLabel, badgeNumber, unitId, vehicleId, hospitalId, false, citizenProfile);
        }
    }

    @Autowired
    public AuthService(
            UserRepository userRepository,
            JwtService jwtService,
            Environment environment,
            OtpService otpService,
            SessionService sessionService,
            MedicalProfileRepository medicalProfileRepository,
            EmergencyContactRepository emergencyContactRepository,
            AuditService auditService
    ) {
        this.userRepository = userRepository;
        this.jwtService = jwtService;
        this.otpService = otpService;
        this.sessionService = sessionService;
        this.medicalProfileRepository = medicalProfileRepository;
        this.emergencyContactRepository = emergencyContactRepository;
        this.auditService = auditService;
        initSeedUsersIfEmpty(environment != null && (Arrays.asList(environment.getActiveProfiles()).contains("dev-seed") || userRepository.count() == 0));
        backfillSeedEmailsAndProfiles();
    }

    public AuthService(UserRepository userRepository, JwtService jwtService, Environment environment) {
        this(userRepository, jwtService, environment, null, null, null, null, null);
    }

    // Constructor for isolated unit testing
    public AuthService() {
        this.userRepository = new InMemoryUserRepository();
        this.jwtService = new JwtService("aegis-dispatch-test-jwt-hmac-sha256-secret-key-2026-very-secure");
        this.otpService = null;
        this.sessionService = null;
        this.medicalProfileRepository = null;
        this.emergencyContactRepository = null;
        this.auditService = null;
        initSeedUsersIfEmpty(true);
    }

    public synchronized void initSeedUsersIfEmpty(boolean seed) {
        if (!seed) return;

        // Dispatchers
        saveOrUpdateSeedUser("CAD-042", "1120", "DISPATCHER", "A. Sharma", "+919800000001", null, null, Map.of("badge", "CAD-042", "title", "Lead CAD Dispatcher"));
        saveOrUpdateSeedUser("DISPATCH-01", "Dispatch@2026", "DISPATCHER", "Aditya Sharma", "+919800000002", null, null, Map.of("badge", "DISPATCH-01", "title", "Lead CAD Dispatcher"));
        saveOrUpdateSeedUser("CAD-001", "Dispatch@2026", "DISPATCHER", "Arjun Sharma", "+919800000003", null, null, Map.of("badge", "CAD-001"));
        saveOrUpdateSeedUser("DISPATCHER", "Dispatch@2026", "DISPATCHER", "Lead Dispatcher", "+919800000004", null, null, Map.of("badge", "DISPATCHER"));

        // Paramedics
        saveOrUpdateSeedUser("MED-702", "1001", "PARAMEDIC", "Arun Kumar", "+919800000011", "KA-01-AE-1001", null, Map.of("badge", "MED-702", "unitId", "amb-1"));
        saveOrUpdateSeedUser("MED-703", "1002", "PARAMEDIC", "Ravi S", "+919800000012", "KA-01-AE-1002", null, Map.of("badge", "MED-703", "unitId", "amb-2"));
        saveOrUpdateSeedUser("MED-704", "1003", "PARAMEDIC", "Vijay P", "+919800000013", "KA-01-AE-1003", null, Map.of("badge", "MED-704", "unitId", "amb-3"));

        // Hospital Staff
        saveOrUpdateSeedUser("HOSP-101", "2001", "HOSPITAL_STAFF", "Dr. V. Rao", "+919800000021", null, "10000000-0000-0000-0000-000000000001",
                Map.of("badge", "HOSP-101", "hospitalId", "10000000-0000-0000-0000-000000000001", "hospitalName", "Aegis City General"));
        saveOrUpdateSeedUser("HOSP-201", "2002", "HOSPITAL_STAFF", "Dr. S. Nair", "+919800000022", null, "10000000-0000-0000-0000-000000000002",
                Map.of("badge", "HOSP-201", "hospitalId", "10000000-0000-0000-0000-000000000002", "hospitalName", "Metro Trauma Centre"));
        saveOrUpdateSeedUser("HOSP-301", "2003", "HOSPITAL_STAFF", "Dr. A. Desai", "+919800000023", null, "10000000-0000-0000-0000-000000000003",
                Map.of("badge", "HOSP-301", "hospitalId", "10000000-0000-0000-0000-000000000003", "hospitalName", "Southside Community Hospital"));

        // Citizens
        Map<String, Object> priyaProfile = new LinkedHashMap<>();
        priyaProfile.put("name", "Priya Sharma");
        priyaProfile.put("phone", "9845012345");
        priyaProfile.put("age", 29);
        priyaProfile.put("gender", "FEMALE");
        priyaProfile.put("bloodGroup", "O+");
        priyaProfile.put("diseases", List.of("Severe asthma"));
        priyaProfile.put("allergies", List.of("Penicillin / amoxicillin"));
        priyaProfile.put("emergencyContactName", "Amit Patel (Spouse)");
        priyaProfile.put("emergencyContactPhone", "+91 98450 99887");

        saveOrUpdateSeedUser("9845012345", "1120", "CITIZEN", "Priya Sharma", "9845012345", null, null, priyaProfile);
    }

    private void saveOrUpdateSeedUser(String username, String rawPassword, String role, String fullName, String phone,
                                     String vehicleId, String hospitalId, Map<String, Object> meta) {
        if (userRepository.findByUsername(username).isPresent()) return;
        try {
            User u = new User(UUID.randomUUID(), username, JwtService.hashPassword(rawPassword), role, fullName, phone);
            u.setAssignedVehicleId(vehicleId);
            u.setAssignedHospitalId(hospitalId);
            u.setOrgId(hospitalId);
            u.setStatus("active");
            u.setProfileCompleted(true);
            String cleanEmail = username.toLowerCase().replaceAll("[^a-z0-9]", "") + "@aegis.local";
            u.setEmail(cleanEmail);
            u.setEmailVerifiedAt(Instant.now());
            if (phone != null && !phone.isBlank()) {
                String digits = phone.replaceAll("[^0-9]", "");
                if (digits.length() == 10) {
                    u.setPhoneE164("+91" + digits);
                    u.setPhoneVerifiedAt(Instant.now());
                } else if (phone.startsWith("+")) {
                    u.setPhoneE164(phone);
                    u.setPhoneVerifiedAt(Instant.now());
                }
            }
            if (meta != null) {
                u.setMetadata(objectMapper.writeValueAsString(meta));
            }
            userRepository.save(u);
        } catch (Exception ignored) {}
    }

    private void backfillSeedEmailsAndProfiles() {
        if (medicalProfileRepository == null) return;
        Instant now = Instant.now();
        for (User u : userRepository.findAll()) {
            boolean dirty = false;
            if (u.getStatus() == null || u.getStatus().isBlank()) {
                u.setStatus("active");
                dirty = true;
            }
            if ((u.getEmail() == null || u.getEmail().isBlank()) && !"CITIZEN".equalsIgnoreCase(u.getRole())) {
                String clean = u.getUsername().toLowerCase().replaceAll("[^a-z0-9]", "");
                if (!clean.isBlank()) {
                    u.setEmail(clean + "@aegis.local");
                    u.setEmailVerifiedAt(now);
                    dirty = true;
                }
            }
            if (u.getOrgId() == null && u.getAssignedHospitalId() != null) {
                u.setOrgId(u.getAssignedHospitalId());
                dirty = true;
            }
            if ((u.getPhoneE164() == null || u.getPhoneE164().isBlank()) && u.getPhone() != null && !u.getPhone().isBlank()) {
                String d = u.getPhone().replaceAll("[^0-9]", "");
                String e164 = d.length() == 10 ? "+91" + d : (u.getPhone().startsWith("+") ? u.getPhone() : null);
                if (e164 != null && userRepository.findByPhoneE164(e164).isEmpty()) {
                    u.setPhoneE164(e164);
                    u.setPhoneVerifiedAt(now);
                    dirty = true;
                }
            }
            if ("9845012345".equals(u.getUsername()) && !u.isProfileCompleted()) {
                u.setProfileCompleted(true);
                dirty = true;
            }
            if (dirty) {
                userRepository.save(u);
            }
            if ("9845012345".equals(u.getUsername()) && medicalProfileRepository.findByUserId(u.getId()).isEmpty()) {
                try {
                    MedicalProfile mp = new MedicalProfile();
                    mp.setId(UUID.randomUUID());
                    mp.setUserId(u.getId());
                    mp.setFullName(u.getFullName());
                    mp.setDateOfBirth("1997-04-12");
                    mp.setBloodGroup("O+");
                    mp.setConditionsJson(objectMapper.writeValueAsString(List.of("Severe asthma")));
                    mp.setAllergiesJson(objectMapper.writeValueAsString(List.of("Penicillin / amoxicillin")));
                    mp.setDpdpConsentAt(now);
                    mp.setConsentVersion("DPDP-2023-v1");
                    mp.setUpdatedAt(now);
                    medicalProfileRepository.save(mp);

                    if (emergencyContactRepository != null && emergencyContactRepository.findByUserIdOrderByCreatedAtAsc(u.getId()).isEmpty()) {
                        EmergencyContact ec = new EmergencyContact();
                        ec.setId(UUID.randomUUID());
                        ec.setUserId(u.getId());
                        ec.setName("Amit Patel");
                        ec.setRelationship("Spouse");
                        ec.setPhoneE164("+919845099887");
                        ec.setCreatedAt(now);
                        emergencyContactRepository.save(ec);
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    // ==================== UNIFIED PASSWORDLESS CITIZEN AUTH ====================

    public record CitizenSessionResult(boolean success, int httpStatus, Map<String, Object> payload, SessionService.IssuedTokens tokens, User user, String error) {}

    public OtpService.RequestOtpResult requestCitizenOtpUnified(String channel, String identifier, String purpose, String ip, String captchaToken) {
        String effectivePurpose = (purpose == null || purpose.isBlank()) ? "citizen_login" : purpose.trim().toLowerCase();
        return otpService.requestOtp(channel, identifier, effectivePurpose, ip, captchaToken);
    }

    @Transactional
    public CitizenSessionResult verifyCitizenOtpUnified(UUID challengeId, String code, String ip, String userAgent, String deviceInfo) {
        OtpService.VerifyOtpResult res = otpService.verifyOtp(challengeId, code, "citizen_login", ip);
        if (!res.success()) {
            return new CitizenSessionResult(false, res.httpStatus(), Map.of(
                    "error", res.error(),
                    "attemptsRemaining", res.attemptsRemaining()
            ), null, null, res.error());
        }

        String channel = res.channel();
        String identifier = res.identifier();
        Instant now = Instant.now();

        Optional<User> opt = "sms".equals(channel)
                ? findCitizenByPhone(identifier)
                : userRepository.findByEmailIgnoreCase(identifier);

        boolean isNewUser = false;
        User user;
        if (opt.isEmpty()) {
            isNewUser = true;
            user = new User();
            user.setId(UUID.randomUUID());
            user.setUsername(identifier);
            user.setPasswordHash(null);
            user.setRole("CITIZEN");
            user.setFullName("Citizen");
            if ("sms".equals(channel)) {
                user.setPhone(identifier);
                user.setPhoneE164(identifier);
                user.setPhoneVerifiedAt(now);
            } else {
                user.setEmail(identifier);
                user.setEmailVerifiedAt(now);
            }
            user.setStatus("active");
            user.setProfileCompleted(false);
            user.setEnabled(true);
            user.setLastLoginAt(now);
            user.setCreatedAt(now);
            userRepository.save(user);

            if (auditService != null) {
                auditService.logSecurity(user.getId(), OtpService.mask(identifier), "CITIZEN_OTP_REGISTER", "USER", user.getId(),
                        OtpService.mask(identifier), ip, null, "CITIZEN", "channel=" + channel);
            }
        } else {
            user = opt.get();
            if (!"CITIZEN".equalsIgnoreCase(user.getRole())) {
                return new CitizenSessionResult(false, 403, Map.of(
                        "error", "This contact belongs to an authorized staff account. Please use Staff Sign In."
                ), null, null, "Staff must use staff portal");
            }
            if (!user.isEnabled() || "suspended".equalsIgnoreCase(user.getStatus())) {
                return new CitizenSessionResult(false, 403, Map.of("error", "Account is suspended."), null, null, "Suspended");
            }
            if ("sms".equals(channel) && user.getPhoneE164() == null) {
                user.setPhoneE164(identifier);
                user.setPhoneVerifiedAt(now);
            } else if ("email".equals(channel) && user.getEmailVerifiedAt() == null) {
                user.setEmailVerifiedAt(now);
            }
            user.setLastLoginAt(now);
            userRepository.save(user);

            if (auditService != null) {
                auditService.logSecurity(user.getId(), OtpService.mask(identifier), "CITIZEN_OTP_LOGIN", "USER", user.getId(),
                        OtpService.mask(identifier), ip, null, "ACTIVE", "channel=" + channel);
            }
        }

        SessionService.IssuedTokens tokens = sessionService.createSession(user, ip, userAgent, deviceInfo);
        Map<String, Object> profile = buildCitizenProfileMap(user);
        Map<String, Object> userDto = new LinkedHashMap<>();
        userDto.put("id", user.getId().toString());
        userDto.put("role", "CITIZEN");
        userDto.put("isNewUser", isNewUser);
        userDto.put("profileCompleted", user.isProfileCompleted());
        userDto.put("fullName", user.getFullName());
        userDto.put("phoneE164", user.getPhoneE164());
        userDto.put("email", user.getEmail());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("accessToken", tokens.accessToken());
        payload.put("token", tokens.accessToken());
        payload.put("sessionId", tokens.session().getId().toString());
        payload.put("role", "CITIZEN");
        payload.put("userLabel", user.getFullName());
        payload.put("profileCompleted", user.isProfileCompleted());
        payload.put("isNewUser", isNewUser);
        payload.put("user", userDto);
        payload.put("citizenProfile", profile);

        return new CitizenSessionResult(true, 200, payload, tokens, user, null);
    }

    private Optional<User> findCitizenByPhone(String phoneE164) {
        Optional<User> exact = userRepository.findByPhoneE164(phoneE164);
        if (exact.isPresent()) return exact;
        if (phoneE164 != null && phoneE164.startsWith("+91") && phoneE164.length() == 13) {
            String local10 = phoneE164.substring(3);
            Optional<User> legacy = userRepository.findByPhone(local10);
            if (legacy.isPresent()) return legacy;
            return userRepository.findByUsername(local10);
        }
        return Optional.empty();
    }

    public Map<String, Object> buildCitizenProfileMap(User user) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", user.getId().toString());
        map.put("name", user.getFullName());
        map.put("fullName", user.getFullName());
        map.put("phone", user.getPhoneE164() != null ? user.getPhoneE164() : user.getPhone());
        map.put("phoneE164", user.getPhoneE164());
        map.put("phoneVerified", user.getPhoneVerifiedAt() != null);
        map.put("email", user.getEmail());
        map.put("emailVerified", user.getEmailVerifiedAt() != null);
        map.put("profileCompleted", user.isProfileCompleted());

        Optional<MedicalProfile> mpOpt = medicalProfileRepository != null
                ? medicalProfileRepository.findByUserId(user.getId())
                : Optional.empty();
        List<String> incompleteOptionalFields = new ArrayList<>();

        if (mpOpt.isPresent()) {
            MedicalProfile mp = mpOpt.get();
            map.put("dateOfBirth", mp.getDateOfBirth());
            map.put("bloodGroup", mp.getBloodGroup() != null ? mp.getBloodGroup() : "");
            map.put("dpdpConsentAt", mp.getDpdpConsentAt() != null ? mp.getDpdpConsentAt().toString() : null);
            map.put("consentVersion", mp.getConsentVersion());
            List<String> diseases = parseJsonList(mp.getConditionsJson());
            List<String> allergies = parseJsonList(mp.getAllergiesJson());
            map.put("diseases", diseases);
            map.put("allergies", allergies);
            if (mp.getDateOfBirth() == null || mp.getDateOfBirth().isBlank()) incompleteOptionalFields.add("dateOfBirth");
            if (mp.getBloodGroup() == null || mp.getBloodGroup().isBlank()) incompleteOptionalFields.add("bloodGroup");
        } else {
            map.put("dateOfBirth", "");
            map.put("bloodGroup", "");
            map.put("diseases", List.of());
            map.put("allergies", List.of());
            incompleteOptionalFields.add("dateOfBirth");
            incompleteOptionalFields.add("bloodGroup");
        }

        List<EmergencyContact> contacts = emergencyContactRepository != null
                ? emergencyContactRepository.findByUserIdOrderByCreatedAtAsc(user.getId())
                : List.of();
        List<Map<String, Object>> contactDtos = contacts.stream().map(c -> {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("id", c.getId().toString());
            cm.put("name", c.getName());
            cm.put("relationship", c.getRelationship());
            cm.put("phoneE164", c.getPhoneE164());
            return cm;
        }).toList();
        map.put("emergencyContacts", contactDtos);
        if (!contacts.isEmpty()) {
            map.put("emergencyContactName", contacts.get(0).getName());
            map.put("emergencyContactPhone", contacts.get(0).getPhoneE164());
        } else {
            incompleteOptionalFields.add("emergencyContacts");
        }
        map.put("incompleteOptionalFields", incompleteOptionalFields);
        return map;
    }

    @Transactional
    public CitizenSessionResult updateCitizenProfile(UUID userId, Map<String, Object> body, String ip) {
        Optional<User> opt = userRepository.findById(userId);
        if (opt.isEmpty()) {
            return new CitizenSessionResult(false, 404, Map.of("error", "User not found."), null, null, "Not found");
        }
        User user = opt.get();
        String fullName = body.get("fullName") != null ? String.valueOf(body.get("fullName")).trim() : user.getFullName();
        if (fullName == null || fullName.length() < 2 || "Citizen".equalsIgnoreCase(fullName)) {
            return new CitizenSessionResult(false, 400, Map.of("error", "Please enter your full name."), null, null, "Full name required");
        }
        boolean consentAccepted = Boolean.TRUE.equals(body.get("consentAccepted"))
                || Boolean.TRUE.equals(body.get("dpdpConsent"));

        Instant now = Instant.now();
        MedicalProfile mp = medicalProfileRepository.findByUserId(userId).orElseGet(() -> {
            MedicalProfile created = new MedicalProfile();
            created.setId(UUID.randomUUID());
            created.setUserId(userId);
            return created;
        });

        if (!consentAccepted && mp.getDpdpConsentAt() == null) {
            return new CitizenSessionResult(false, 400, Map.of(
                    "error", "Consent for medical profile processing and emergency location sharing is required."
            ), null, null, "Consent required");
        }

        user.setFullName(fullName);
        user.setProfileCompleted(true);

        mp.setFullName(fullName);
        if (body.containsKey("dateOfBirth")) {
            Object dob = body.get("dateOfBirth");
            mp.setDateOfBirth(dob != null ? String.valueOf(dob).trim() : null);
        }
        if (body.containsKey("bloodGroup")) {
            Object bg = body.get("bloodGroup");
            mp.setBloodGroup(bg != null ? String.valueOf(bg).trim() : null);
        }
        try {
            if (body.containsKey("diseases") || body.containsKey("conditions")) {
                Object cond = body.containsKey("conditions") ? body.get("conditions") : body.get("diseases");
                mp.setConditionsJson(objectMapper.writeValueAsString(toStringList(cond)));
            }
            if (body.containsKey("allergies")) {
                mp.setAllergiesJson(objectMapper.writeValueAsString(toStringList(body.get("allergies"))));
            }
        } catch (Exception ignored) {}

        if (consentAccepted && mp.getDpdpConsentAt() == null) {
            mp.setDpdpConsentAt(now);
            mp.setConsentVersion("DPDP-2023-v1");
        }
        mp.setUpdatedAt(now);
        medicalProfileRepository.save(mp);

        if (body.containsKey("emergencyContacts") && body.get("emergencyContacts") instanceof List<?> list) {
            if (list.size() > 3) {
                return new CitizenSessionResult(false, 400, Map.of("error", "Maximum 3 emergency contacts allowed."), null, null, "Too many contacts");
            }
            emergencyContactRepository.deleteByUserId(userId);
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) continue;
                String cname = m.get("name") != null ? String.valueOf(m.get("name")).trim() : "";
                String crel = m.get("relationship") != null ? String.valueOf(m.get("relationship")).trim() : "";
                String cphone = m.get("phoneE164") != null ? String.valueOf(m.get("phoneE164")).trim()
                        : (m.get("phone") != null ? String.valueOf(m.get("phone")).trim() : "");
                if (cname.isBlank() || cphone.isBlank()) continue;
                String normalizedPhone = otpService != null ? otpService.normalizePhoneE164(cphone) : cphone;
                if (normalizedPhone == null) {
                    return new CitizenSessionResult(false, 400, Map.of("error", "Invalid emergency contact phone: " + cphone), null, null, "Invalid contact phone");
                }
                EmergencyContact ec = new EmergencyContact();
                ec.setId(UUID.randomUUID());
                ec.setUserId(userId);
                ec.setName(cname);
                ec.setRelationship(crel);
                ec.setPhoneE164(normalizedPhone);
                ec.setCreatedAt(now);
                emergencyContactRepository.save(ec);
            }
        }

        Map<String, Object> profileMap = buildCitizenProfileMap(user);
        try {
            user.setMetadata(objectMapper.writeValueAsString(profileMap));
        } catch (Exception ignored) {}
        userRepository.save(user);

        if (auditService != null) {
            auditService.logSecurity(userId, user.getFullName(), "PROFILE_UPDATED", "MEDICAL_PROFILE", mp.getId(),
                    userId.toString(), ip, null, "UPDATED", "profileCompleted=true");
        }
        return new CitizenSessionResult(true, 200, Map.of(
                "message", "Profile updated.",
                "profileCompleted", true,
                "citizenProfile", buildCitizenProfileMap(user)
        ), null, user, null);
    }

    public OtpService.RequestOtpResult requestAddIdentifier(UUID userId, String channel, String rawIdentifier, String ip) {
        if (otpService == null) {
            return new OtpService.RequestOtpResult(false, null, 0, "OTP service unavailable.", 503);
        }
        String cleanChannel = channel == null ? "" : channel.trim().toLowerCase();
        String normalized = otpService.normalizeIdentifier(cleanChannel, rawIdentifier);
        if (normalized == null) {
            return new OtpService.RequestOtpResult(false, null, 0,
                    "sms".equals(cleanChannel) ? "Enter a valid mobile number (e.g., +91 9876543210)." : "Enter a valid email address.",
                    400);
        }

        Optional<User> existing = "sms".equals(cleanChannel)
                ? userRepository.findByPhoneE164(normalized)
                : userRepository.findByEmailIgnoreCase(normalized);
        if (existing.isPresent() && !existing.get().getId().equals(userId)) {
            return new OtpService.RequestOtpResult(false, null, 0,
                    "This " + ("sms".equals(cleanChannel) ? "phone number" : "email") + " is already linked to another account.",
                    409);
        }
        return otpService.requestOtp(cleanChannel, normalized, "link_identifier", ip, null);
    }

    @Transactional
    public CitizenSessionResult verifyAddIdentifier(UUID userId, UUID challengeId, String code, String ip) {
        OtpService.VerifyOtpResult res = otpService.verifyOtp(challengeId, code, "link_identifier", ip);
        if (!res.success()) {
            return new CitizenSessionResult(false, res.httpStatus(), Map.of("error", res.error()), null, null, res.error());
        }
        Optional<User> opt = userRepository.findById(userId);
        if (opt.isEmpty()) {
            return new CitizenSessionResult(false, 404, Map.of("error", "User not found."), null, null, "Not found");
        }
        User user = opt.get();
        String channel = res.channel();
        String identifier = res.identifier();

        Optional<User> owner = "sms".equals(channel)
                ? userRepository.findByPhoneE164(identifier)
                : userRepository.findByEmailIgnoreCase(identifier);
        if (owner.isPresent() && !owner.get().getId().equals(userId)) {
            return new CitizenSessionResult(false, 409, Map.of("error", "Identifier is already linked to another account."), null, null, "Duplicate");
        }

        Instant now = Instant.now();
        if ("sms".equals(channel)) {
            user.setPhone(identifier);
            user.setPhoneE164(identifier);
            user.setPhoneVerifiedAt(now);
        } else {
            user.setEmail(identifier);
            user.setEmailVerifiedAt(now);
        }
        userRepository.save(user);

        if (auditService != null) {
            auditService.logSecurity(userId, user.getFullName(), "IDENTIFIER_LINKED", "USER", userId,
                    OtpService.mask(identifier), ip, null, channel, null);
        }
        return new CitizenSessionResult(true, 200, Map.of(
                "message", "Identifier verified and linked.",
                "citizenProfile", buildCitizenProfileMap(user)
        ), null, user, null);
    }

    private List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> toStringList(Object val) {
        if (val instanceof List<?> l) {
            return l.stream().filter(Objects::nonNull).map(Object::toString).map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
        if (val instanceof String s && !s.isBlank()) {
            return Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        }
        return List.of();
    }

    public boolean checkLoginRateLimit(String clientIp) {
        long now = System.currentTimeMillis();
        long windowStart = now - 60_000;
        List<Long> attempts = loginRateLimiter.computeIfAbsent(clientIp != null ? clientIp : "local", k -> new ArrayList<>());
        synchronized (attempts) {
            attempts.removeIf(t -> t < windowStart);
            if (attempts.size() >= 20) {
                return false;
            }
            attempts.add(now);
            return true;
        }
    }

    public boolean checkSosRateLimit(String clientIp) {
        long now = System.currentTimeMillis();
        long windowStart = now - 60_000;
        List<Long> attempts = sosRateLimiter.computeIfAbsent(clientIp != null ? clientIp : "local", k -> new ArrayList<>());
        synchronized (attempts) {
            attempts.removeIf(t -> t < windowStart);
            if (attempts.size() >= 15) {
                return false;
            }
            attempts.add(now);
            return true;
        }
    }

    public AuthResult authenticate(String role, String badge, String pin, String vehicleId, String hospitalId, String clientIp) {
        if (!checkLoginRateLimit(clientIp)) {
            return new AuthResult(false, "Rate limit exceeded. Too many login attempts. Please wait 1 minute.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        if (badge == null || badge.trim().isEmpty()) {
            return new AuthResult(false, "Badge, phone number, or login ID is required.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        if (pin == null || pin.trim().isEmpty()) {
            return new AuthResult(false, "Security PIN or password is required.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        String search = badge.trim();
        Optional<User> userOpt = userRepository.findByUsername(search);
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByUsername(search.toUpperCase());
        }
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByPhone(search);
        }
        if (userOpt.isEmpty()) {
            String digits = search.replaceAll("[^0-9]", "");
            if (digits.length() >= 10) {
                userOpt = userRepository.findByPhone(digits.substring(digits.length() - 10));
                if (userOpt.isEmpty()) {
                    userOpt = userRepository.findByUsername(digits.substring(digits.length() - 10));
                }
            }
        }

        if (userOpt.isEmpty()) {
            return new AuthResult(false, "Invalid badge number or login ID. Access denied.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        User user = userOpt.get();

        if (!JwtService.verifyPassword(pin.trim(), user.getPasswordHash())) {
            return new AuthResult(false, "Invalid security PIN or password. Access denied.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        // Role check
        String expectedRole = role != null ? role.trim().toUpperCase() : "";
        if ("DRIVER".equals(expectedRole)) expectedRole = "PARAMEDIC";
        if ("HOSPITAL".equals(expectedRole)) expectedRole = "HOSPITAL_STAFF";

        if (!expectedRole.isEmpty() && !user.getRole().equalsIgnoreCase(expectedRole)) {
            return new AuthResult(false, "Role mismatch. Account is not authorized for this portal.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        // Paramedic vehicle assignment check
        if ("PARAMEDIC".equals(user.getRole())) {
            String assignedVehicle = user.getAssignedVehicleId();
            if (assignedVehicle != null && vehicleId != null && !vehicleId.trim().isEmpty()) {
                boolean matches = vehicleId.equalsIgnoreCase(assignedVehicle)
                        || "ANY".equalsIgnoreCase(assignedVehicle)
                        || (assignedVehicle.contains("1001") && (vehicleId.contains("1001") || vehicleId.contains("amb-1") || vehicleId.contains("0001")))
                        || (assignedVehicle.contains("1002") && (vehicleId.contains("1002") || vehicleId.contains("amb-2") || vehicleId.contains("0002")))
                        || (assignedVehicle.contains("1003") && (vehicleId.contains("1003") || vehicleId.contains("amb-3") || vehicleId.contains("0003")))
                        || (assignedVehicle.contains("1004") && (vehicleId.contains("1004") || vehicleId.contains("amb-4") || vehicleId.contains("0004")));
                if (!matches) {
                    return new AuthResult(false, "Paramedic is bound to vehicle " + assignedVehicle + ". Access to " + vehicleId + " denied.",
                            null, null, null, null, null, null, null, null, false, null);
                }
            }
        }

        String effectiveVehicle = vehicleId != null && !vehicleId.trim().isEmpty() ? vehicleId : user.getAssignedVehicleId();
        String effectiveHospital = hospitalId != null && !hospitalId.trim().isEmpty() ? hospitalId : user.getAssignedHospitalId();

        String token = jwtService.generateToken(user.getUsername(), user.getRole(), user.getFullName(), effectiveVehicle, effectiveHospital);

        Map<String, Object> metaMap = new HashMap<>();
        if (user.getMetadata() != null && !user.getMetadata().isBlank()) {
            try {
                metaMap = objectMapper.readValue(user.getMetadata(), Map.class);
            } catch (Exception ignored) {}
        }

        String subLabel = switch (user.getRole()) {
            case "DISPATCHER" -> "Central CAD Console · " + user.getUsername();
            case "PARAMEDIC" -> "Unit " + metaMap.getOrDefault("unitId", "Unit") + " · " + (effectiveVehicle != null ? effectiveVehicle : "");
            case "HOSPITAL_STAFF" -> (String) metaMap.getOrDefault("hospitalName", "Emergency Department");
            case "CITIZEN" -> "Citizen Medical Profile";
            case "ADMIN" -> "System Administrator Console";
            default -> user.getRole();
        };

        String unitId = (String) metaMap.get("unitId");

        return new AuthResult(
                true,
                null,
                token,
                user.getRole(),
                user.getFullName(),
                subLabel,
                user.getUsername(),
                unitId,
                effectiveVehicle,
                effectiveHospital,
                user.isForcePasswordChange(),
                "CITIZEN".equals(user.getRole()) ? metaMap : null
        );
    }

    public AuthResult registerCitizen(String phone, String password, String fullName, Map<String, Object> medicalProfile) {
        if (phone == null || phone.trim().length() < 7) {
            return new AuthResult(false, "Valid phone number is required.", null, null, null, null, null, null, null, null, false, null);
        }
        if (password == null || password.trim().length() < 4) {
            return new AuthResult(false, "Password must be at least 4 characters.", null, null, null, null, null, null, null, null, false, null);
        }

        String cleanPhone = phone.trim();
        if (userRepository.findByPhone(cleanPhone).isPresent() || userRepository.findByUsername(cleanPhone).isPresent()) {
            return new AuthResult(false, "An account with this phone number already exists.", null, null, null, null, null, null, null, null, false, null);
        }

        String cleanName = fullName != null && !fullName.isBlank() ? fullName.trim() : "Citizen User";
        User user = new User(UUID.randomUUID(), cleanPhone, JwtService.hashPassword(password), "CITIZEN", cleanName, cleanPhone);
        if (medicalProfile != null) {
            try {
                user.setMetadata(objectMapper.writeValueAsString(medicalProfile));
            } catch (Exception ignored) {}
        }

        userRepository.save(user);

        String token = jwtService.generateToken(user.getUsername(), user.getRole(), user.getFullName(), null, null);
        return new AuthResult(
                true,
                null,
                token,
                user.getRole(),
                user.getFullName(),
                "Citizen Medical Profile",
                user.getUsername(),
                null,
                null,
                null,
                false,
                medicalProfile
        );
    }

    public boolean changePassword(String username, String oldPassword, String newPassword) {
        if (username == null || oldPassword == null || newPassword == null) return false;
        if (newPassword.trim().length() < 6 || newPassword.equals(oldPassword)) return false;

        Optional<User> userOpt = userRepository.findByUsername(username);
        if (userOpt.isEmpty()) return false;

        User user = userOpt.get();
        if (!JwtService.verifyPassword(oldPassword, user.getPasswordHash())) {
            return false;
        }

        user.setPasswordHash(JwtService.hashPassword(newPassword));
        user.setForcePasswordChange(false);
        userRepository.save(user);
        return true;
    }

    public OtpRequestResult requestCitizenOtp(String phone, String password, String clientIp) {
        if (!checkLoginRateLimit(clientIp)) {
            return new OtpRequestResult(false, "Rate limit exceeded. Too many attempts. Please wait 1 minute.", null, 0, null);
        }
        if (phone == null || phone.trim().isEmpty() || password == null || password.trim().isEmpty()) {
            return new OtpRequestResult(false, "Mobile phone number and password are required.", null, 0, null);
        }

        Optional<User> userOpt = findUserByIdentifier(phone.trim());
        if (userOpt.isEmpty()) {
            return new OtpRequestResult(false, "Invalid phone number or password. Access denied.", null, 0, null);
        }

        User user = userOpt.get();
        if (!"CITIZEN".equalsIgnoreCase(user.getRole())) {
            return new OtpRequestResult(false, "Role mismatch. Account is not authorized for Citizen OTP login.", null, 0, null);
        }
        if (!JwtService.verifyPassword(password.trim(), user.getPasswordHash())) {
            return new OtpRequestResult(false, "Invalid phone number or password. Access denied.", null, 0, null);
        }

        String otp = String.format("%06d", secureRandom.nextInt(1_000_000));
        String key = normalizeOtpKey(phone.trim());
        otpChallenges.put(key, new OtpChallenge(otp, System.currentTimeMillis() + OTP_TTL_MS, OTP_MAX_ATTEMPTS, user.getUsername()));

        String masked = maskPhone(user.getPhone() != null ? user.getPhone() : phone.trim());
        return new OtpRequestResult(true, null, masked, (int) (OTP_TTL_MS / 1000), otp);
    }

    public AuthResult verifyCitizenOtp(String phone, String otp, String clientIp) {
        if (!checkLoginRateLimit(clientIp)) {
            return new AuthResult(false, "Rate limit exceeded. Too many verification attempts. Please wait 1 minute.",
                    null, null, null, null, null, null, null, null, false, null);
        }
        if (phone == null || phone.trim().isEmpty() || otp == null || otp.trim().isEmpty()) {
            return new AuthResult(false, "Phone number and 6-digit OTP are required.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        String key = normalizeOtpKey(phone.trim());
        OtpChallenge challenge = otpChallenges.get(key);
        if (challenge == null) {
            return new AuthResult(false, "No active OTP request found. Please request a new OTP.",
                    null, null, null, null, null, null, null, null, false, null);
        }
        if (System.currentTimeMillis() > challenge.expiresAtMs()) {
            otpChallenges.remove(key);
            return new AuthResult(false, "OTP has expired. Please request a new OTP.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        String cleanOtp = otp.trim();
        boolean matches = MessageDigest.isEqual(
                cleanOtp.getBytes(StandardCharsets.UTF_8),
                challenge.otpCode().getBytes(StandardCharsets.UTF_8)
        );
        if (!matches) {
            int remaining = challenge.attemptsRemaining() - 1;
            if (remaining <= 0) {
                otpChallenges.remove(key);
                return new AuthResult(false, "Too many invalid OTP attempts. Please request a new OTP.",
                        null, null, null, null, null, null, null, null, false, null);
            }
            otpChallenges.put(key, new OtpChallenge(challenge.otpCode(), challenge.expiresAtMs(), remaining, challenge.canonicalUsername()));
            return new AuthResult(false, "Invalid OTP code. " + remaining + " attempt(s) remaining.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        otpChallenges.remove(key);
        Optional<User> userOpt = userRepository.findByUsername(challenge.canonicalUsername());
        if (userOpt.isEmpty()) {
            return new AuthResult(false, "Citizen account not found.",
                    null, null, null, null, null, null, null, null, false, null);
        }

        User user = userOpt.get();
        String token = jwtService.generateToken(user.getUsername(), user.getRole(), user.getFullName(), null, null);
        Map<String, Object> metaMap = new HashMap<>();
        if (user.getMetadata() != null && !user.getMetadata().isBlank()) {
            try {
                metaMap = objectMapper.readValue(user.getMetadata(), Map.class);
            } catch (Exception ignored) {}
        }

        return new AuthResult(
                true,
                null,
                token,
                user.getRole(),
                user.getFullName(),
                "Citizen Medical Profile",
                user.getUsername(),
                null,
                null,
                null,
                user.isForcePasswordChange(),
                metaMap
        );
    }

    private Optional<User> findUserByIdentifier(String search) {
        Optional<User> userOpt = userRepository.findByUsername(search);
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByUsername(search.toUpperCase());
        }
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByPhone(search);
        }
        if (userOpt.isEmpty()) {
            String digits = search.replaceAll("[^0-9]", "");
            if (digits.length() >= 10) {
                userOpt = userRepository.findByPhone(digits.substring(digits.length() - 10));
                if (userOpt.isEmpty()) {
                    userOpt = userRepository.findByUsername(digits.substring(digits.length() - 10));
                }
            }
        }
        return userOpt;
    }

    private static String normalizeOtpKey(String phone) {
        String digits = phone.replaceAll("[^0-9]", "");
        return digits.length() >= 10 ? digits.substring(digits.length() - 10) : phone.trim();
    }

    private static String maskPhone(String phone) {
        String clean = phone.trim();
        if (clean.length() <= 4) return "****";
        return "******" + clean.substring(clean.length() - 4);
    }

    // Fallback in-memory implementation for isolated unit testing
    private static class InMemoryUserRepository implements UserRepository {
        private final Map<UUID, User> store = new ConcurrentHashMap<>();

        @Override
        public Optional<User> findByUsername(String username) {
            return store.values().stream().filter(u -> u.getUsername().equalsIgnoreCase(username)).findFirst();
        }

        @Override
        public Optional<User> findByPhone(String phone) {
            return store.values().stream().filter(u -> phone.equals(u.getPhone())).findFirst();
        }

        @Override
        public Optional<User> findByPhoneE164(String phoneE164) {
            return store.values().stream().filter(u -> phoneE164 != null && phoneE164.equals(u.getPhoneE164())).findFirst();
        }

        @Override
        public Optional<User> findByEmailIgnoreCase(String email) {
            return store.values().stream().filter(u -> email != null && u.getEmail() != null && u.getEmail().equalsIgnoreCase(email)).findFirst();
        }

        @Override
        public List<User> findByRole(String role) {
            return store.values().stream().filter(u -> u.getRole().equalsIgnoreCase(role)).toList();
        }

        @Override
        public boolean existsByRole(String role) {
            return store.values().stream().anyMatch(u -> u.getRole().equalsIgnoreCase(role));
        }

        @Override
        public <S extends User> S save(S entity) {
            if (entity.getId() == null) entity.setId(UUID.randomUUID());
            store.put(entity.getId(), entity);
            return entity;
        }

        @Override public Optional<User> findById(UUID uuid) { return Optional.ofNullable(store.get(uuid)); }
        @Override public boolean existsById(UUID uuid) { return store.containsKey(uuid); }
        @Override public long count() { return store.size(); }
        @Override public void deleteById(UUID uuid) { store.remove(uuid); }
        @Override public void delete(User entity) { store.remove(entity.getId()); }
        @Override public List<User> findAll() { return new ArrayList<>(store.values()); }
        @Override public void deleteAll() { store.clear(); }
        @Override public <S extends User> List<S> saveAll(Iterable<S> entities) { List<S> res = new ArrayList<>(); entities.forEach(e -> res.add(save(e))); return res; }
        @Override public List<User> findAllById(Iterable<UUID> uuids) { return List.of(); }
        @Override public void deleteAllById(Iterable<? extends UUID> uuids) {}
        @Override public void deleteAll(Iterable<? extends User> entities) {}
        @Override public void flush() {}
        @Override public <S extends User> S saveAndFlush(S entity) { return save(entity); }
        @Override public <S extends User> List<S> saveAllAndFlush(Iterable<S> entities) { return saveAll(entities); }
        @Override public void deleteAllInBatch(Iterable<User> entities) {}
        @Override public void deleteAllByIdInBatch(Iterable<UUID> uuids) {}
        @Override public void deleteAllInBatch() {}
        @Override public User getOne(UUID uuid) { return store.get(uuid); }
        @Override public User getById(UUID uuid) { return store.get(uuid); }
        @Override public User getReferenceById(UUID uuid) { return store.get(uuid); }
        @Override public <S extends User> Optional<S> findOne(org.springframework.data.domain.Example<S> example) { return Optional.empty(); }
        @Override public <S extends User> List<S> findAll(org.springframework.data.domain.Example<S> example) { return List.of(); }
        @Override public <S extends User> List<S> findAll(org.springframework.data.domain.Example<S> example, org.springframework.data.domain.Sort sort) { return List.of(); }
        @Override public <S extends User> org.springframework.data.domain.Page<S> findAll(org.springframework.data.domain.Example<S> example, org.springframework.data.domain.Pageable pageable) { return null; }
        @Override public <S extends User> long count(org.springframework.data.domain.Example<S> example) { return 0; }
        @Override public <S extends User> boolean exists(org.springframework.data.domain.Example<S> example) { return false; }
        @Override public <S extends User, R> R findBy(org.springframework.data.domain.Example<S> example, java.util.function.Function<org.springframework.data.repository.query.FluentQuery.FetchableFluentQuery<S>, R> queryFunction) { return null; }
        @Override public List<User> findAll(org.springframework.data.domain.Sort sort) { return findAll(); }
        @Override public org.springframework.data.domain.Page<User> findAll(org.springframework.data.domain.Pageable pageable) { return null; }
    }
}
