package com.aegisdispatch.controller;

import com.aegisdispatch.model.*;
import com.aegisdispatch.repository.*;
import com.aegisdispatch.service.AuditService;
import com.aegisdispatch.service.DispatchEngine;
import com.aegisdispatch.service.SimulationService;
import com.aegisdispatch.service.RoutingService;
import com.aegisdispatch.websocket.LiveSocketHandler;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api")
public class DispatchController {

    private final EmergencyRepository emergencies;
    private final AmbulanceRepository ambulances;
    private final HospitalRepository hospitals;
    private final DispatchRepository dispatches;
    private final DispatchEngine engine;
    private final LiveSocketHandler ws;
    private final AuditService audit;
    private final AuditLogRepository auditRepo;
    private final AmbulanceLocationRepository locationRepo;
    private final IncidentEventRepository incidentEventRepository;
    private final SimulationService simulationService;
    private final RoutingService routingService;
    private final com.aegisdispatch.service.CadFileService cadFileService;
    private final com.aegisdispatch.service.SmsService smsService;
    private final com.aegisdispatch.service.HospitalCapacityService hospitalCapacityService;
    private final com.aegisdispatch.service.PredictiveStagingService predictiveStagingService;
    private final org.springframework.core.env.Environment environment;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aegisdispatch.service.JwtService jwtService;

    public DispatchController(
            EmergencyRepository emergencies,
            AmbulanceRepository ambulances,
            HospitalRepository hospitals,
            DispatchRepository dispatches,
            DispatchEngine engine,
            LiveSocketHandler ws,
            AuditService audit,
            AuditLogRepository auditRepo,
            AmbulanceLocationRepository locationRepo,
            IncidentEventRepository incidentEventRepository,
            SimulationService simulationService,
            RoutingService routingService,
            com.aegisdispatch.service.CadFileService cadFileService,
            com.aegisdispatch.service.SmsService smsService,
            com.aegisdispatch.service.HospitalCapacityService hospitalCapacityService,
            com.aegisdispatch.service.PredictiveStagingService predictiveStagingService,
            org.springframework.core.env.Environment environment
    ) {
        this.emergencies = emergencies;
        this.ambulances = ambulances;
        this.hospitals = hospitals;
        this.dispatches = dispatches;
        this.engine = engine;
        this.ws = ws;
        this.audit = audit;
        this.auditRepo = auditRepo;
        this.locationRepo = locationRepo;
        this.incidentEventRepository = incidentEventRepository;
        this.simulationService = simulationService;
        this.routingService = routingService;
        this.cadFileService = cadFileService;
        this.smsService = smsService;
        this.hospitalCapacityService = hospitalCapacityService;
        this.predictiveStagingService = predictiveStagingService;
        this.environment = environment;
    }

    private void triggerAutoSave(String reason) {
        // Disk snapshots removed per feature audit
    }

    private boolean isAuthenticated(String authHeader) {
        if (jwtService == null) return true;
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return false;
        return jwtService.validateAndExtractClaims(authHeader.substring(7)) != null;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "timestamp", Instant.now().toString());
    }

    @GetMapping("/dashboard")
    public ResponseEntity<?> dashboard(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!isAuthenticated(authHeader)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required"));
        }
        return ResponseEntity.ok(Map.of(
                "emergencies", emergencies.findAllByOrderByCreatedAtDesc(),
                "ambulances", ambulances.findAll(),
                "hospitals", hospitals.findAll(),
                "dispatches", dispatches.findAllByOrderByAssignedAtDesc(),
                "activeSimulations", simulationService.getActiveSimulations()
        ));
    }

    @GetMapping("/emergencies/{id}/candidates")
    public ResponseEntity<?> candidates(@PathVariable UUID id) {
        Optional<Emergency> opt = emergencies.findById(id);
        if (opt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Emergency not found"));
        }
        return ResponseEntity.ok(engine.candidates(opt.get()));
    }

    @PostMapping("/emergencies")
    public Emergency createEmergency(@RequestBody Emergency e) {
        if (e.getId() == null) e.setId(UUID.randomUUID());
        if (e.getStatus() == null || e.getStatus().isBlank()) e.setStatus("PENDING_DISPATCH");
        if (e.getPatientCount() <= 0) e.setPatientCount(1);
        if (e.getPatientCount() > 100) e.setPatientCount(100);
        if (e.getPriority() == null) e.setPriority("HIGH");

        // Validate coordinate boundaries
        if (e.getLatitude() < -90.0 || e.getLatitude() > 90.0) {
            throw new IllegalArgumentException("Invalid incident latitude: must be between -90 and 90");
        }
        if (e.getLongitude() < -180.0 || e.getLongitude() > 180.0) {
            throw new IllegalArgumentException("Invalid incident longitude: must be between -180 and 180");
        }

        // Bound string fields to prevent memory abuse
        if (e.getCallerName() != null && e.getCallerName().length() > 255) {
            e.setCallerName(e.getCallerName().substring(0, 255));
        }
        if (e.getDescription() != null && e.getDescription().length() > 2000) {
            e.setDescription(e.getDescription().substring(0, 2000));
        }
        if (e.getAddress() != null && e.getAddress().length() > 500) {
            e.setAddress(e.getAddress().substring(0, 500));
        }

        e.setCreatedAt(Instant.now());
        e.setUpdatedAt(Instant.now());
        Emergency saved = emergencies.save(e);

        if (incidentEventRepository != null) {
            incidentEventRepository.save(new IncidentEvent(
                    saved.getId(),
                    null,
                    "EMERGENCY_REPORTED",
                    e.getCallerName() != null ? e.getCallerName() : "Caller",
                    null,
                    saved.getStatus(),
                    "Type: " + saved.getType() + " Priority: " + saved.getPriority()
            ));
        }

        audit.log(
                e.getCallerName() != null ? e.getCallerName() : "Operator",
                "EMERGENCY_CREATED",
                "EMERGENCY",
                saved.getId(),
                null,
                saved.getStatus(),
                "priority=" + saved.getPriority() + ";type=" + saved.getType()
        );

        ws.broadcast(String.format("{\"event\":\"NEW_EMERGENCY\",\"id\":\"%s\",\"priority\":\"%s\",\"type\":\"%s\"}",
                saved.getId(), saved.getPriority(), saved.getType()));
        triggerAutoSave("EMERGENCY_CREATED");
        return saved;
    }

    @RequestMapping(value = {"/emergencies/{id}", "/emergencies/{id}/status"}, method = {RequestMethod.PATCH, RequestMethod.POST})
    @Transactional
    public ResponseEntity<?> updateEmergencyStatus(@PathVariable UUID id, @RequestBody Map<String, String> body) {
        Emergency e = emergencies.findById(id).orElse(null);
        if (e == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Emergency not found"));
        }
        String newStatus = body.getOrDefault("status", "CANCELLED");
        String prevStatus = e.getStatus();
        e.setStatus(newStatus);
        e.setUpdatedAt(Instant.now());
        emergencies.save(e);

        dispatches.findByEmergencyId(id).ifPresent(d -> {
            d.setStatus("CANCELLED");
            dispatches.save(d);
            ambulances.findById(d.getAmbulanceId()).ifPresent(a -> {
                a.setStatus("AVAILABLE");
                a.setSpeed(0);
                ambulances.save(a);
            });
            simulationService.stopSimulation(d.getId());
        });

        audit.log(body.getOrDefault("actor", "User"), "STATUS_CHANGED", "EMERGENCY", id, prevStatus, newStatus, "Status updated to " + newStatus);
        ws.broadcast(String.format("{\"event\":\"EMERGENCY_UPDATED\",\"id\":\"%s\",\"status\":\"%s\"}", id, newStatus));
        triggerAutoSave("EMERGENCY_STATUS_UPDATED");
        return ResponseEntity.ok(e);
    }

    @PostMapping("/dispatches")
    @Transactional
    public ResponseEntity<?> assign(@RequestBody Map<String, String> body) {
        String eidStr = body.get("emergencyId");
        String aidStr = body.get("ambulanceId");
        if (eidStr == null || aidStr == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "emergencyId and ambulanceId are required"));
        }

        UUID eid = UUID.fromString(eidStr);
        UUID aid = UUID.fromString(aidStr);

        Emergency e = emergencies.findById(eid).orElse(null);
        Ambulance a = ambulances.findById(aid).orElse(null);

        if (e == null || a == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Emergency or Ambulance not found"));
        }

        if (!"PENDING_DISPATCH".equals(e.getStatus()) && !"CREATED".equals(e.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Emergency is already in status: " + e.getStatus()));
        }
        if (!"AVAILABLE".equals(a.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Ambulance is not available: " + a.getStatus()));
        }

        List<Map<String, Object>> candidates = engine.candidates(e);
        Map<String, Object> candidate = candidates.stream()
                .filter(x -> ((Ambulance) x.get("ambulance")).getId().equals(aid))
                .findFirst()
                .orElse(null);

        double dist = candidate != null ? (Double) candidate.get("distanceKm") : 5.0;
        double eta = candidate != null ? (Double) candidate.get("etaMinutes") : 8.0;
        double score = candidate != null ? (Double) candidate.get("score") : 0.85;

        Hospital assignedHosp = null;
        String hidStr = body.get("hospitalId");
        if (hidStr != null && !hidStr.isBlank()) {
            try {
                assignedHosp = hospitals.findById(UUID.fromString(hidStr)).orElse(null);
            } catch (Exception ignored) {}
        }
        if (assignedHosp == null) {
            assignedHosp = selectBestHospital(e);
        }

        Dispatch d = new Dispatch();
        d.setId(UUID.randomUUID());
        d.setEmergencyId(eid);
        d.setAmbulanceId(aid);
        d.setDispatcherName(body.getOrDefault("dispatcher", "CAD Dispatcher"));
        d.setStatus("DISPATCHED");
        d.setDistanceKm(dist);
        d.setEtaMinutes(eta);
        d.setScore(score);
        if (assignedHosp != null) {
            d.setHospitalId(assignedHosp.getId());
        }
        d.setAssignedAt(Instant.now());
        dispatches.save(d);

        a.setStatus("DISPATCHED");
        ambulances.save(a);

        e.setStatus("DISPATCHED");
        e.setUpdatedAt(Instant.now());
        emergencies.save(e);

        audit.log(d.getDispatcherName(), "AMBULANCE_ASSIGNED", "DISPATCH", d.getId(),
                "PENDING_DISPATCH", "DISPATCHED", "ambulance=" + aid + ";emergency=" + eid);

        if (incidentEventRepository != null) {
            incidentEventRepository.save(new IncidentEvent(
                    eid,
                    d.getId(),
                    "UNIT_ASSIGNED",
                    d.getDispatcherName(),
                    "PENDING_DISPATCH",
                    "DISPATCHED",
                    "Unit " + a.getRegistrationNumber() + " assigned"
            ));
        }

        ws.broadcast(String.format("{\"event\":\"AMBULANCE_ASSIGNED\",\"dispatchId\":\"%s\",\"emergencyId\":\"%s\",\"ambulanceId\":\"%s\"}",
                d.getId(), eid, aid));

        if (assignedHosp != null) {
            ws.broadcast(String.format("{\"event\":\"HOSPITAL_SELECTED\",\"dispatchId\":\"%s\",\"hospitalId\":\"%s\",\"hospitalName\":\"%s\"}",
                    d.getId(), assignedHosp.getId(), assignedHosp.getName()));
        }

        triggerAutoSave("AMBULANCE_ASSIGNED");
        return ResponseEntity.ok(d);
    }

    @PostMapping("/dispatches/{id}/status")
    @Transactional
    public ResponseEntity<?> updateStatus(@PathVariable UUID id, @RequestBody Map<String, String> body) {
        Dispatch d = dispatches.findById(id).orElse(null);
        if (d == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Dispatch not found: " + id));
        }

        String nextStatus = body.get("status");
        if (nextStatus == null || nextStatus.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "status is required"));
        }

        Emergency e = emergencies.findById(d.getEmergencyId()).orElse(null);
        Ambulance a = ambulances.findById(d.getAmbulanceId()).orElse(null);

        String prevStatus = d.getStatus();
        d.setStatus(nextStatus);

        if (e != null) {
            e.setStatus(nextStatus);
            e.setUpdatedAt(Instant.now());
            emergencies.save(e);
        }

        if (a != null) {
            switch (nextStatus) {
                case "AMBULANCE_ACCEPTED":
                    d.setAcceptedAt(Instant.now());
                    a.setStatus("DISPATCHED");
                    break;
                case "EN_ROUTE_TO_SCENE":
                    a.setStatus("EN_ROUTE_TO_PATIENT");
                    break;
                case "ARRIVED_AT_SCENE":
                    a.setStatus("ARRIVED_AT_SCENE");
                    a.setSpeed(0);
                    break;
                case "PATIENT_ONBOARD":
                    a.setStatus("PATIENT_ONBOARD");
                    break;
                case "EN_ROUTE_TO_HOSPITAL":
                    a.setStatus("EN_ROUTE_TO_HOSPITAL");
                    break;
                case "ARRIVED_AT_HOSPITAL":
                    a.setStatus("AT_HOSPITAL");
                    a.setSpeed(0);
                    break;
                case "PATIENT_HANDED_OVER":
                case "COMPLETED":
                    d.setCompletedAt(Instant.now());
                    a.setStatus("AVAILABLE");
                    a.setSpeed(0);
                    simulationService.stopSimulation(id);
                    break;
                case "CANCELLED":
                    a.setStatus("AVAILABLE");
                    a.setSpeed(0);
                    simulationService.stopSimulation(id);
                    break;
                default:
                    break;
            }
            ambulances.save(a);
        }

        dispatches.save(d);

        audit.log(body.getOrDefault("dispatcher", "Dispatcher"), "STATUS_CHANGED", "DISPATCH", id,
                prevStatus, nextStatus, "emergency=" + d.getEmergencyId() + ";ambulance=" + d.getAmbulanceId());

        if (incidentEventRepository != null) {
            incidentEventRepository.save(new IncidentEvent(
                    d.getEmergencyId(),
                    d.getId(),
                    "STATUS_CHANGED",
                    body.getOrDefault("actor", body.getOrDefault("dispatcher", "Personnel")),
                    prevStatus,
                    nextStatus,
                    body.getOrDefault("notes", "Status transitioned to " + nextStatus)
            ));
        }

        ws.broadcast(String.format("{\"event\":\"STATUS_CHANGED\",\"dispatchId\":\"%s\",\"status\":\"%s\",\"ambulanceStatus\":\"%s\"}",
                id, nextStatus, a != null ? a.getStatus() : ""));

        return ResponseEntity.ok(d);
    }

    @PostMapping("/dispatches/{id}/hospital")
    @Transactional
    public ResponseEntity<?> assignHospital(@PathVariable UUID id, @RequestBody Map<String, String> body) {
        Dispatch d = dispatches.findById(id).orElse(null);
        if (d == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Dispatch not found"));

        String hidStr = body.get("hospitalId");
        if (hidStr == null) return ResponseEntity.badRequest().body(Map.of("error", "hospitalId is required"));

        UUID hid = UUID.fromString(hidStr);
        Hospital h = hospitals.findById(hid).orElse(null);
        if (h == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Hospital not found"));

        d.setHospitalId(hid);
        dispatches.save(d);

        audit.log(body.getOrDefault("dispatcher", "Dispatcher"), "HOSPITAL_SELECTED", "DISPATCH", id,
                null, "HOSPITAL_SELECTED", "hospital=" + h.getName());

        ws.broadcast(String.format("{\"event\":\"HOSPITAL_SELECTED\",\"dispatchId\":\"%s\",\"hospitalId\":\"%s\",\"hospitalName\":\"%s\"}",
                id, hid, h.getName()));

        return ResponseEntity.ok(d);
    }

    @PostMapping("/simulation/start/{dispatchId}")
    public ResponseEntity<?> startSimulation(@PathVariable UUID dispatchId) {
        try {
            Map<String, Object> res = simulationService.startSimulation(dispatchId);
            return ResponseEntity.ok(res);
        } catch (Exception ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", ex.getMessage()));
        }
    }

    @PostMapping("/simulation/stop/{dispatchId}")
    public ResponseEntity<?> stopSimulation(@PathVariable UUID dispatchId) {
        boolean stopped = simulationService.stopSimulation(dispatchId);
        return ResponseEntity.ok(Map.of("stopped", stopped, "dispatchId", dispatchId.toString()));
    }

    @GetMapping("/dispatches/{id}/route")
    public ResponseEntity<?> getRoute(@PathVariable UUID id) {
        Dispatch d = dispatches.findById(id).orElse(null);
        if (d == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Dispatch not found"));

        Ambulance a = ambulances.findById(d.getAmbulanceId()).orElse(null);
        Emergency e = emergencies.findById(d.getEmergencyId()).orElse(null);
        if (a == null || e == null) return ResponseEntity.badRequest().body(Map.of("error", "Ambulance or Emergency not found"));

        double destLat = e.getLatitude();
        double destLon = e.getLongitude();

        if (d.getHospitalId() != null && ("EN_ROUTE_TO_HOSPITAL".equals(d.getStatus()) || "ARRIVED_AT_HOSPITAL".equals(d.getStatus()) || "PATIENT_ONBOARD".equals(d.getStatus()))) {
            Hospital h = hospitals.findById(d.getHospitalId()).orElse(null);
            if (h != null) {
                destLat = h.getLatitude();
                destLon = h.getLongitude();
            }
        }

        RoutingService.RouteResult route = routingService.calculateRoute(a.getLatitude(), a.getLongitude(), destLat, destLon);
        return ResponseEntity.ok(Map.of(
                "distanceKm", route.getDistanceKm(),
                "durationMinutes", route.getDurationMinutes(),
                "waypoints", route.getWaypoints(),
                "steps", route.getSteps(),
                "isEstimated", route.isEstimated()
        ));
    }

    @GetMapping("/emergencies/{id}/events")
    public ResponseEntity<?> getIncidentEvents(@PathVariable UUID id) {
        if (incidentEventRepository == null) return ResponseEntity.ok(List.of());
        return ResponseEntity.ok(incidentEventRepository.findByIncidentIdOrderByOccurredAtAsc(id));
    }

    @PostMapping("/emergencies/{id}/close")
    @Transactional
    public ResponseEntity<?> closeIncident(@PathVariable UUID id, @RequestBody(required = false) Map<String, String> body) {
        Emergency e = emergencies.findById(id).orElse(null);
        if (e == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Emergency not found"));

        String prevStatus = e.getStatus();
        String disposition = body != null && body.containsKey("disposition") ? body.get("disposition") : "RESOLVED";
        String actor = body != null && body.containsKey("actor") ? body.get("actor") : "Dispatcher";
        String notes = body != null && body.containsKey("notes") ? body.get("notes") : "Disposition: " + disposition;

        e.setStatus("CLOSED");
        e.setUpdatedAt(Instant.now());
        emergencies.save(e);

        dispatches.findByEmergencyId(id).ifPresent(d -> {
            d.setStatus("CLOSED");
            d.setCompletedAt(Instant.now());
            dispatches.save(d);
            ambulances.findById(d.getAmbulanceId()).ifPresent(a -> {
                a.setStatus("AVAILABLE");
                a.setSpeed(0);
                ambulances.save(a);
            });
            simulationService.stopSimulation(d.getId());
        });

        if (incidentEventRepository != null) {
            incidentEventRepository.save(new IncidentEvent(
                    id, null, "INCIDENT_CLOSED", actor, prevStatus, "CLOSED", notes
            ));
        }

        ws.broadcast(String.format("{\"event\":\"EMERGENCY_CLOSED\",\"id\":\"%s\",\"disposition\":\"%s\"}", id, disposition));
        return ResponseEntity.ok(Map.of("message", "Incident closed", "id", id, "disposition", disposition));
    }

    @GetMapping("/audit")
    public ResponseEntity<?> audit(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (!isAuthenticated(authHeader)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required"));
        }
        return ResponseEntity.ok(auditRepo.findAll());
    }

    @GetMapping("/hospitals")
    public Object allHospitals() {
        return hospitals.findAll();
    }

    @PostMapping("/dispatches/auto")
    public ResponseEntity<?> autoDispatchGeneral(@RequestBody Map<String, String> body) {
        String eid = body.get("emergencyId");
        if (eid == null || eid.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "emergencyId is required"));
        }
        return autoAssign(UUID.fromString(eid), body);
    }

    private Hospital selectBestHospital(Emergency e) {
        List<Hospital> allHosp = hospitals.findAll();
        Hospital bestHosp = null;
        double bestHospScore = -Double.MAX_VALUE;

        for (Hospital h : allHosp) {
            if ("FULL".equalsIgnoreCase(h.getStatus()) || "DIVERSION".equalsIgnoreCase(h.getStatus())) {
                continue;
            }
            double hScore = 0.5;
            if (h.isEmergencyDepartment()) hScore += 0.2;
            if ("CARDIAC".equalsIgnoreCase(e.getType()) && h.isCardiacServices()) hScore += 0.3;
            if ("TRAUMA".equalsIgnoreCase(e.getType()) && h.getTraumaBaysAvailable() > 0) hScore += 0.3;
            if (h.isIcuAvailable() && h.getIcuBedsAvailable() > 0) hScore += 0.2;

            double distToH = Math.hypot(h.getLatitude() - e.getLatitude(), h.getLongitude() - e.getLongitude()) * 111.0;
            hScore -= (distToH * 0.05);

            if (hScore > bestHospScore) {
                bestHospScore = hScore;
                bestHosp = h;
            }
        }
        if (bestHosp == null && !allHosp.isEmpty()) {
            bestHosp = allHosp.get(0);
        }
        return bestHosp;
    }

    @PostMapping("/emergencies/{id}/auto-assign")
    @Transactional
    public ResponseEntity<?> autoAssign(@PathVariable UUID id, @RequestBody(required = false) Map<String, String> body) {
        Emergency e = emergencies.findById(id).orElse(null);
        if (e == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Emergency not found"));
        }
        if (!"PENDING_DISPATCH".equals(e.getStatus()) && !"CREATED".equals(e.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Emergency is already in status: " + e.getStatus()));
        }

        List<Map<String, Object>> candidates = engine.candidates(e);
        if (candidates.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "No available ambulances found in range"));
        }

        // Pick top ranked candidate
        Map<String, Object> bestCandidate = candidates.get(0);
        Ambulance a = (Ambulance) bestCandidate.get("ambulance");
        double dist = (Double) bestCandidate.get("distanceKm");
        double eta = (Double) bestCandidate.get("etaMinutes");
        double score = (Double) bestCandidate.get("score");

        Hospital bestHosp = selectBestHospital(e);

        Dispatch d = new Dispatch();
        d.setId(UUID.randomUUID());
        d.setEmergencyId(e.getId());
        d.setAmbulanceId(a.getId());
        d.setDispatcherName(body != null && body.containsKey("dispatcher") ? body.get("dispatcher") : "AI Auto-Dispatcher");
        d.setStatus("DISPATCHED");
        d.setDistanceKm(dist);
        d.setEtaMinutes(eta);
        d.setScore(score);
        if (bestHosp != null) {
            d.setHospitalId(bestHosp.getId());
        }
        d.setAssignedAt(Instant.now());
        dispatches.save(d);

        a.setStatus("DISPATCHED");
        ambulances.save(a);

        e.setStatus("DISPATCHED");
        e.setUpdatedAt(Instant.now());
        emergencies.save(e);

        audit.log(d.getDispatcherName(), "AMBULANCE_AUTO_ASSIGNED", "DISPATCH", d.getId(),
                "PENDING_DISPATCH", "DISPATCHED", "ambulance=" + a.getId() + ";hospital=" + (bestHosp != null ? bestHosp.getName() : "None"));

        ws.broadcast(String.format("{\"event\":\"AMBULANCE_ASSIGNED\",\"dispatchId\":\"%s\",\"ambulanceId\":\"%s\",\"emergencyId\":\"%s\",\"autoAssigned\":true}",
                d.getId(), a.getId(), e.getId()));

        if (bestHosp != null) {
            ws.broadcast(String.format("{\"event\":\"HOSPITAL_SELECTED\",\"dispatchId\":\"%s\",\"hospitalId\":\"%s\",\"hospitalName\":\"%s\"}",
                    d.getId(), bestHosp.getId(), bestHosp.getName()));
        }

        triggerAutoSave("AUTO_ASSIGN");

        // Immediately start full autonomous road simulation
        try {
            simulationService.startSimulation(d.getId());
        } catch (Exception ex) {
            // log error if simulation couldn't start immediately
        }

        return ResponseEntity.ok(Map.of(
                "dispatch", d,
                "ambulance", a,
                "hospital", bestHosp != null ? bestHosp : Map.of(),
                "message", "Auto-assigned " + a.getRegistrationNumber() + " to incident and destination facility " + (bestHosp != null ? bestHosp.getName() : "General ED")
        ));
    }

    @GetMapping("/hospitals/{id}/capacity")
    public ResponseEntity<?> getHospitalCapacity(@PathVariable UUID id) {
        Hospital h = hospitals.findById(id).orElse(null);
        if (h == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Hospital not found"));
        return ResponseEntity.ok(Map.of(
                "id", h.getId(),
                "name", h.getName(),
                "status", h.getStatus(),
                "totalBeds", h.getTotalBeds(),
                "availableBeds", h.getAvailableBeds(),
                "icuBedsTotal", h.getIcuBedsTotal(),
                "icuBedsAvailable", h.getIcuBedsAvailable(),
                "traumaBaysTotal", h.getTraumaBaysTotal(),
                "traumaBaysAvailable", h.getTraumaBaysAvailable(),
                "cathLabOperational", h.isCathLabOperational()
        ));
    }

    @PostMapping("/hospitals/{id}/capacity")
    @Transactional
    public ResponseEntity<?> updateHospitalCapacity(@PathVariable UUID id, @RequestBody Map<String, Object> body) {
        Hospital h = hospitals.findById(id).orElse(null);
        if (h == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Hospital not found"));

        if (body.containsKey("availableBeds")) h.setAvailableBeds(((Number) body.get("availableBeds")).intValue());
        if (body.containsKey("icuBedsAvailable")) h.setIcuBedsAvailable(((Number) body.get("icuBedsAvailable")).intValue());
        if (body.containsKey("traumaBaysAvailable")) h.setTraumaBaysAvailable(((Number) body.get("traumaBaysAvailable")).intValue());
        if (body.containsKey("status")) h.setStatus((String) body.get("status"));
        if (body.containsKey("cathLabOperational")) h.setCathLabOperational((Boolean) body.get("cathLabOperational"));

        hospitals.save(h);

        ws.broadcast(String.format("{\"event\":\"HOSPITAL_CAPACITY_UPDATED\",\"hospitalId\":\"%s\",\"availableBeds\":%d,\"icuBeds\":%d,\"traumaBays\":%d}",
                h.getId(), h.getAvailableBeds(), h.getIcuBedsAvailable(), h.getTraumaBaysAvailable()));

        audit.log(body.containsKey("operator") ? (String) body.get("operator") : "ED Personnel",
                "HOSPITAL_CAPACITY_UPDATED", "HOSPITAL", h.getId(), null, h.getStatus(),
                "Available Beds: " + h.getAvailableBeds() + ", ICU: " + h.getIcuBedsAvailable());

        triggerAutoSave("CAPACITY_UPDATED");
        return ResponseEntity.ok(h);
    }

    @PostMapping("/dispatches/{id}/vitals")
    public ResponseEntity<?> streamVitals(@PathVariable UUID id, @RequestBody Map<String, Object> vitals) {
        Dispatch d = dispatches.findById(id).orElse(null);
        if (d == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Dispatch not found"));

        String vitalsJson = String.format(
                "{\"event\":\"VITALS_UPDATED\",\"dispatchId\":\"%s\",\"ambulanceId\":\"%s\",\"hospitalId\":\"%s\"," +
                "\"vitals\":{\"heartRate\":%s,\"bloodPressureSys\":%s,\"bloodPressureDia\":%s,\"spO2\":%s," +
                "\"respiratoryRate\":%s,\"temperature\":%s,\"gcs\":%s,\"conditionSummary\":\"%s\"}}",
                d.getId(),
                d.getAmbulanceId(),
                d.getHospitalId() != null ? d.getHospitalId().toString() : "",
                vitals.getOrDefault("heartRate", 80),
                vitals.getOrDefault("bloodPressureSys", 120),
                vitals.getOrDefault("bloodPressureDia", 80),
                vitals.getOrDefault("spO2", 98),
                vitals.getOrDefault("respiratoryRate", 16),
                vitals.getOrDefault("temperature", 36.8),
                vitals.getOrDefault("gcs", 15),
                vitals.getOrDefault("conditionSummary", "Vitals stable, en route").toString().replace("\"", "'")
        );

        ws.broadcast(vitalsJson);

        return ResponseEntity.ok(Map.of("status", "STREAMING_ACTIVE", "dispatchId", id, "vitals", vitals));
    }

    @PostMapping("/ai/triage")
    public ResponseEntity<?> triageIncident(@RequestBody Map<String, String> body) {
        String desc = body.getOrDefault("description", "").toLowerCase();
        String rawType = body.getOrDefault("type", body.getOrDefault("emergencyType", "ACCIDENT"));
        String type = (rawType == null || rawType.isBlank() ? "ACCIDENT" : rawType).toUpperCase();

        String priority;
        String esi;
        String requiredUnit;
        String suggestedType = type;
        List<String> protocol = new ArrayList<>();

        boolean isCardiac = "CARDIAC".equals(type)
                || desc.contains("chest") || desc.contains("cardiac") || desc.contains("heart")
                || desc.contains("infarct") || desc.contains("cpr") || desc.contains("arrest")
                || desc.contains("pulseless") || desc.contains("collapsed") || desc.contains("unresponsive")
                || desc.contains("stemi") || desc.contains("angina");

        boolean isTrauma = "TRAUMA".equals(type)
                || desc.contains("bleed") || desc.contains("unconscious") || desc.contains("trauma")
                || desc.contains("collision") || desc.contains("crash") || desc.contains("fracture")
                || desc.contains("hemorrhage") || desc.contains("stroke") || desc.contains("seizure");

        boolean isBreathing = "BREATHING".equals(type)
                || desc.contains("breath") || desc.contains("asthma") || desc.contains("chok")
                || desc.contains("dyspnea") || desc.contains("cyanotic") || desc.contains("spo2")
                || desc.contains("respiratory") || desc.contains("wheez");

        if (isCardiac) {
            priority = "CRITICAL";
            esi = "Level 1 - Resuscitation";
            suggestedType = "CARDIAC";
            requiredUnit = "ALS (Advanced Life Support)";
            protocol.add("Initiate immediate CPR / AED rhythm check if unresponsive");
            protocol.add("Acquire 12-lead ECG & transmit to receiving ED");
            protocol.add("Administer chewable Aspirin 325mg if conscious and not contraindicated");
            protocol.add("Alert Hospital Cardiac Cath Lab for rapid STEMI activation");
        } else if (isTrauma) {
            priority = "CRITICAL";
            esi = "Level 1 - Emergent Trauma";
            suggestedType = "ACCIDENT".equals(type) ? "ACCIDENT" : "TRAUMA";
            requiredUnit = "ALS (Advanced Life Support)";
            protocol.add("Direct pressure hemorrhage control / Tourniquet application");
            protocol.add("C-Spine stabilization and pelvic binder if indicated");
            protocol.add("High-flow 100% O2 via non-rebreather mask");
            protocol.add("Notify Trauma Team: Prepare Trauma Bay 1 & massive transfusion");
        } else if (isBreathing) {
            priority = "HIGH";
            esi = "Level 2 - High Risk Respiratory";
            suggestedType = "BREATHING";
            requiredUnit = "ALS (Advanced Life Support)";
            protocol.add("Continuous SpO2 & End-Tidal CO2 monitoring");
            protocol.add("Nebulized Albuterol/Ipratropium inhalational therapy");
            protocol.add("Prepare CPAP assistance if work of breathing increases");
            protocol.add("Designate Emergency Department respiratory isolation bay");
        } else {
            priority = "MEDIUM";
            esi = "Level 3 - Urgent / Stable";
            requiredUnit = "BLS (Basic Life Support)";
            protocol.add("Baseline vital signs (NIBP, HR, SpO2, Temp)");
            protocol.add("Pain score assessment and targeted splinting/bandaging");
            protocol.add("Routine transport with continuous reassessment every 15 min");
        }

        return ResponseEntity.ok(Map.of(
                "priority", priority,
                "esiLevel", esi,
                "suggestedType", suggestedType,
                "requiredUnit", requiredUnit,
                "protocolChecklist", protocol
        ));
    }

    @PostMapping("/ai/chat")
    public ResponseEntity<?> aiChat(@RequestBody Map<String, String> body) {
        String msg = body.getOrDefault("message", "").toLowerCase().trim();

        // 1. Check for Auto-assign action
        if (msg.contains("auto assign") || msg.contains("auto dispatch") || msg.contains("dispatch closest") || msg.contains("dispatch next")) {
            List<Emergency> pending = emergencies.findAll().stream()
                    .filter(e -> "PENDING_DISPATCH".equals(e.getStatus()) || "CREATED".equals(e.getStatus()))
                    .sorted((a, b) -> {
                        if ("CRITICAL".equals(a.getPriority()) && !"CRITICAL".equals(b.getPriority())) return -1;
                        if (!"CRITICAL".equals(a.getPriority()) && "CRITICAL".equals(b.getPriority())) return 1;
                        return 0;
                    })
                    .toList();

            if (pending.isEmpty()) {
                return ResponseEntity.ok(Map.of(
                        "reply", "All reported emergency incidents are currently dispatched or resolved! No pending incidents in queue.",
                        "actionExecuted", "NONE"
                ));
            }

            Emergency target = pending.get(0);
            ResponseEntity<?> assignRes = autoAssign(target.getId(), Map.of("dispatcher", "AI Dispatch Assistant"));
            if (assignRes.getStatusCode() == HttpStatus.OK) {
                return ResponseEntity.ok(Map.of(
                        "reply", "⚡ Auto-dispatch successfully executed! Dispatched optimal ambulance to incident [" + target.getType() + " at " + target.getAddress() + "] with destination hospital set.",
                        "actionExecuted", "AUTO_ASSIGN",
                        "data", assignRes.getBody()
                ));
            } else {
                return ResponseEntity.ok(Map.of(
                        "reply", "Unable to auto-dispatch: " + assignRes.getBody(),
                        "actionExecuted", "ERROR"
                ));
            }
        }

        // 2. Check for Fleet status
        if (msg.contains("fleet") || msg.contains("ambulance") || msg.contains("units available")) {
            List<Ambulance> ambList = ambulances.findAll();
            long avail = ambList.stream().filter(a -> "AVAILABLE".equals(a.getStatus())).count();
            long outOfService = ambList.stream().filter(a -> "OUT_OF_SERVICE".equals(a.getStatus())).count();
            long active = ambList.size() - avail - outOfService;
            return ResponseEntity.ok(Map.of(
                    "reply", String.format("Central CAD Fleet Report: %d total vehicles. %d units are READY/AVAILABLE, %d are on active missions, and %d out of service.", ambList.size(), avail, active, outOfService),
                    "actionExecuted", "FLEET_QUERY"
            ));
        }

        // 3. Check for Hospital Beds
        if (msg.contains("hospital") || msg.contains("bed") || msg.contains("icu") || msg.contains("trauma bay")) {
            List<Hospital> hospList = hospitals.findAll();
            int totalAvailBeds = hospList.stream().mapToInt(Hospital::getAvailableBeds).sum();
            int totalIcu = hospList.stream().mapToInt(Hospital::getIcuBedsAvailable).sum();
            int totalTrauma = hospList.stream().mapToInt(Hospital::getTraumaBaysAvailable).sum();
            return ResponseEntity.ok(Map.of(
                    "reply", String.format("Regional Hospital ED Capacity: %d general beds, %d ICU beds, and %d emergency trauma bays currently open across %d facilities.", totalAvailBeds, totalIcu, totalTrauma, hospList.size()),
                    "actionExecuted", "HOSPITAL_QUERY"
            ));
        }

        // 4. Default intelligent CAD conversational response
        return ResponseEntity.ok(Map.of(
                "reply", "Aegis AI Copilot online. I am monitoring live CAD feeds, OSRM road telemetry, weather conditions, and hospital bed capacities. You can ask me to: 'Auto assign next emergency', 'Show fleet readiness', 'Check ICU bed availability', or paste symptoms to run instant clinical triage.",
                "actionExecuted", "CHAT"
        ));
    }

    @PostMapping("/missions/notify-hospital")
    public ResponseEntity<?> notifyHospital(@RequestBody Map<String, Object> body) {
        String missionIdStr = (String) body.get("missionId");
        String hospitalIdStr = (String) body.get("hospitalId");

        if (missionIdStr == null || hospitalIdStr == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "missionId and hospitalId are required"));
        }

        UUID missionId = UUID.fromString(missionIdStr);
        UUID hospitalId = UUID.fromString(hospitalIdStr);

        Dispatch d = dispatches.findById(missionId).orElse(null);
        Hospital h = hospitals.findById(hospitalId).orElse(null);

        if (d == null || h == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Dispatch mission or hospital not found"));
        }

        Ambulance a = ambulances.findById(d.getAmbulanceId()).orElse(null);
        Emergency e = emergencies.findById(d.getEmergencyId()).orElse(null);

        @SuppressWarnings("unchecked")
        Map<String, Object> vitals = (Map<String, Object>) body.get("vitals");

        Map<String, Object> smsResult = smsService.sendHospitalPreArrivalNotification(a, e, h, d, vitals);

        ws.broadcast(String.format("{\"event\":\"SMS_HOSPITAL_NOTIFIED\",\"dispatchId\":\"%s\",\"hospitalId\":\"%s\",\"phone\":\"%s\"}",
                d.getId(), h.getId(), smsResult.get("recipient")));

        return ResponseEntity.ok(smsResult);
    }

    @PostMapping("/missions/sms-webhook")
    public ResponseEntity<?> handleSmsWebhook(@RequestParam Map<String, String> params) {
        String body = params.getOrDefault("Body", "").trim();
        String from = params.getOrDefault("From", "");

        audit.log("Hospital ED Webhook", "SMS_INBOUND_REPLY", "SMS_GATEWAY", null,
                null, body, "from=" + from);

        if ("1".equals(body)) {
            ws.broadcast(String.format("{\"event\":\"HOSPITAL_BAY_CONFIRMED\",\"phone\":\"%s\",\"ready\":true}", from));
        } else if ("2".equals(body)) {
            ws.broadcast(String.format("{\"event\":\"HOSPITAL_DIVERSION_DECLARED\",\"phone\":\"%s\",\"diversion\":true}", from));
        }

        return ResponseEntity.ok(Map.of("status", "RECEIVED", "reply", body));
    }

    @GetMapping("/hospitals/capacity")
    public ResponseEntity<?> getHospitalCapacity() {
        return ResponseEntity.ok(hospitalCapacityService.getCapacityOverview());
    }

    @PostMapping("/hospitals/{id}/diversion")
    public ResponseEntity<?> toggleHospitalDiversion(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> body
    ) {
        boolean diversion = Boolean.TRUE.equals(body.get("diversion"));
        String reason = (String) body.get("reason");
        Hospital h = hospitalCapacityService.toggleDiversion(id, diversion, reason);
        if (h == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Hospital not found"));
        }
        ws.broadcast(String.format("{\"event\":\"HOSPITAL_STATUS_CHANGED\",\"hospitalId\":\"%s\",\"status\":\"%s\"}",
                h.getId(), h.getStatus()));
        return ResponseEntity.ok(h);
    }

    @GetMapping("/predictive/staging-zones")
    public ResponseEntity<?> getPredictiveStagingZones() {
        return ResponseEntity.ok(predictiveStagingService.getStagingZones());
    }

    @GetMapping("/mci/matrix")
    public ResponseEntity<?> getMciMatrix() {
        return ResponseEntity.ok(Map.of(
                "active", true,
                "counts", Map.of("red", 8, "yellow", 14, "green", 18, "black", 2),
                "totalCasualties", 42,
                "traumaCentersAvailable", 4,
                "regionalBedsFree", 38,
                "protocol", "START / SALT Triage Matrix v4.2"
        ));
    }

    @GetMapping("/v2x/corridor")
    public ResponseEntity<?> getV2xCorridor() {
        return ResponseEntity.ok(Map.of(
                "corridorActive", true,
                "preemptionProtocol", "NTCIP 1202 / SCATS V2X",
                "activeIntersections", List.of(
                        Map.of("id", "SIG-101", "name", "Brigade Rd & Residency Rd Junction", "state", "GREEN_PREEMPTED", "countdownS", 24),
                        Map.of("id", "SIG-102", "name", "Richmond Circle Flyover Approach", "state", "GREEN_REQUESTED", "countdownS", 45),
                        Map.of("id", "SIG-103", "name", "Koramangala 80ft Intermediate Light", "state", "STANDBY", "countdownS", 90)
                )
        ));
    }

}
