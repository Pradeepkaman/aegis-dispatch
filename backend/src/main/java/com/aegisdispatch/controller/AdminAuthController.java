package com.aegisdispatch.controller;

import com.aegisdispatch.service.SessionService;
import com.aegisdispatch.service.StaffAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/admin/auth")
public class AdminAuthController {

    private final StaffAuthService staffAuthService;
    private final SessionService sessionService;

    public AdminAuthController(StaffAuthService staffAuthService, SessionService sessionService) {
        this.staffAuthService = staffAuthService;
        this.sessionService = sessionService;
    }

    @PostMapping("/login")
    public ResponseEntity<?> adminLogin(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String identifier = body.getOrDefault("email", body.getOrDefault("username", ""));
        String password = body.getOrDefault("password", "");
        StaffAuthService.StaffActionResult res = staffAuthService.loginPasswordStep(
                identifier, password, true, extractIp(request)
        );
        return ResponseEntity.status(res.httpStatus()).body(res.payload());
    }

    @PostMapping("/mfa/verify")
    public ResponseEntity<?> adminMfaVerify(
            @RequestBody Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        StaffAuthService.StaffActionResult res = staffAuthService.verifyMfaAndIssueSession(
                body.get("mfaToken"),
                body.get("code"),
                "totp",
                null,
                extractIp(request),
                request.getHeader("User-Agent"),
                body.get("deviceInfo")
        );
        if (!res.success()) {
            return ResponseEntity.status(res.httpStatus()).body(res.payload());
        }
        sessionService.attachSessionCookies(request, response, res.tokens(), res.user().getRole());
        return ResponseEntity.ok(res.payload());
    }

    private static String extractIp(HttpServletRequest req) {
        String f = req.getHeader("X-Forwarded-For");
        return (f != null && !f.isBlank()) ? f.split(",")[0].trim() : req.getRemoteAddr();
    }
}
