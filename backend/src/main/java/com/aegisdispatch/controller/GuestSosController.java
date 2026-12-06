package com.aegisdispatch.controller;

import com.aegisdispatch.model.Emergency;
import com.aegisdispatch.repository.EmergencyRepository;
import com.aegisdispatch.service.AuditService;
import com.aegisdispatch.service.JwtService;
import com.aegisdispatch.service.OtpService;
import com.aegisdispatch.websocket.LiveSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unauthenticated emergency SOS path ("Request emergency help without signing in").
 * Collects ONLY phone + location so login is never a barrier in life-threatening situations.
 * Strictly rate-limited and flagged as unauthenticated guest incident for CAD triage.
 */
@RestController
@RequestMapping("/api/sos")
public class GuestSosController {

    private final EmergencyRepository emergencies;
    private final OtpService otpService;
    private final JwtService jwtService;
    private final LiveSocketHandler ws;
    private final AuditService auditService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final Map<String, List<Long>> guestIpLimiter = new ConcurrentHashMap<>();
    private final Map<String, List<Long>> guestPhoneLimiter = new ConcurrentHashMap<>();

    public GuestSosController(
            EmergencyRepository emergencies,
            OtpService otpService,
            JwtService jwtService,
            LiveSocketHandler ws,
            AuditService auditService
    ) {
        this.emergencies = emergencies;
        this.otpService = otpService;
        this.jwtService = jwtService;
        this.ws = ws;
        this.auditService = auditService;
    }

    @PostMapping("/guest")
    public ResponseEntity<?> createGuestSos(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String ip = extractIp(request);
        if (!allowRate(guestIpLimiter, ip, 10, 10 * 60_000L)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Too many guest SOS alerts from this device. Please call 112 immediately."));
        }

        String rawPhone = body.get("phone") != null ? String.valueOf(body.get("phone")) : "";
        String phoneE164 = otpService.normalizePhoneE164(rawPhone);
        if (phoneE164 == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Please enter a valid callback mobile number (e.g., +91 9876543210)."));
        }

        if (!allowRate(guestPhoneLimiter, phoneE164, 2, 10 * 60_000L)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "An emergency alert for this callback number was already received. Dispatchers are reviewing it."));
        }

        Double lat = toDouble(body.get("latitude"));
        Double lon = toDouble(body.get("longitude"));
        if (lat == null || lon == null || lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) {
            return ResponseEntity.badRequest().body(Map.of("error", "Valid GPS coordinates are required for emergency dispatch."));
        }

        String type = body.get("type") != null ? String.valueOf(body.get("type")).trim() : "MEDICAL";
        String address = body.get("address") != null ? String.valueOf(body.get("address")).trim() : "Guest GPS Coordinates";
        String userNote = body.get("description") != null ? String.valueOf(body.get("description")).trim() : "Urgent assistance requested without login";

        Instant now = Instant.now();
        Emergency emergency = new Emergency();
        emergency.setId(UUID.randomUUID());
        emergency.setCallerName("Guest SOS (Unverified)");
        emergency.setPhone(phoneE164);
        emergency.setType(type.isBlank() ? "MEDICAL" : type);
        emergency.setDescription("[GUEST_UNAUTHENTICATED_SOS] " + userNote);
        emergency.setAddress(address.isBlank() ? "Guest GPS Location" : address);
        emergency.setStatus("PENDING_DISPATCH");
        emergency.setPatientCount(1);
        emergency.setPriority("CRITICAL");
        emergency.setLatitude(lat);
        emergency.setLongitude(lon);
        emergency.setCreatedAt(now);
        emergency.setUpdatedAt(now);

        Emergency saved = emergencies.save(emergency);

        try {
            ws.broadcast(objectMapper.writeValueAsString(Map.of(
                    "event", "NEW_EMERGENCY",
                    "id", saved.getId(),
                    "status", saved.getStatus(),
                    "guestSos", true
            )));
        } catch (Exception ignored) {}

        auditService.logSecurity(null, OtpService.mask(phoneE164), "GUEST_SOS_CREATED", "EMERGENCY",
                saved.getId(), OtpService.mask(phoneE164), ip, null, "PENDING_DISPATCH", "guest_unverified");

        String trackingToken = jwtService.generateScopedToken(
                saved.getId().toString(),
                "guest_sos_track",
                Map.of("phone", OtpService.mask(phoneE164)),
                3600
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "emergencyId", saved.getId().toString(),
                "status", saved.getStatus(),
                "trackingToken", trackingToken,
                "message", "Emergency SOS received and prioritized for dispatchers. Keep your phone line open; call 112 if immediate voice support is needed."
        ));
    }

    @GetMapping("/guest/{id}")
    public ResponseEntity<?> trackGuestSos(@PathVariable UUID id, @RequestParam("token") String trackingToken) {
        Map<String, Object> claims = jwtService.validateAndExtractClaims(trackingToken);
        if (claims == null || !"guest_sos_track".equals(claims.get("purpose"))
                || !id.toString().equals(String.valueOf(claims.get("sub")))) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Invalid or expired tracking token."));
        }
        Optional<Emergency> opt = emergencies.findById(id);
        if (opt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Incident not found."));
        }
        Emergency e = opt.get();
        return ResponseEntity.ok(Map.of(
                "id", e.getId().toString(),
                "status", e.getStatus(),
                "priority", e.getPriority(),
                "address", e.getAddress(),
                "updatedAt", e.getUpdatedAt() != null ? e.getUpdatedAt().toString() : Instant.now().toString()
        ));
    }

    private boolean allowRate(Map<String, List<Long>> map, String key, int max, long windowMs) {
        long now = System.currentTimeMillis();
        long cutoff = now - windowMs;
        List<Long> list = map.computeIfAbsent(key, k -> new ArrayList<>());
        synchronized (list) {
            list.removeIf(t -> t < cutoff);
            if (list.size() >= max) return false;
            list.add(now);
            return true;
        }
    }

    private static Double toDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static String extractIp(HttpServletRequest req) {
        String f = req.getHeader("X-Forwarded-For");
        return (f != null && !f.isBlank()) ? f.split(",")[0].trim() : req.getRemoteAddr();
    }
}
