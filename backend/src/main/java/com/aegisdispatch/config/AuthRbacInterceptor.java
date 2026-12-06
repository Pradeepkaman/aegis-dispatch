package com.aegisdispatch.config;

import com.aegisdispatch.service.JwtService;
import com.aegisdispatch.service.SessionService;
import com.aegisdispatch.service.StaffAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Enforces Bearer JWT + active DB session + role-based access control across /api/** endpoints.
 */
@Component
public class AuthRbacInterceptor implements HandlerInterceptor {

    private static final Set<String> STAFF_ROLES = Set.of("DISPATCHER", "RESPONDER", "PARAMEDIC", "HOSPITAL_STAFF", "ADMIN");

    private final JwtService jwtService;
    private final SessionService sessionService;

    public AuthRbacInterceptor(JwtService jwtService, SessionService sessionService) {
        this.jwtService = jwtService;
        this.sessionService = sessionService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }

        String path = request.getRequestURI();
        String method = request.getMethod().toUpperCase();

        if (isPublicEndpoint(path, method)) {
            return true;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return reject(response, 401, "Authentication required.");
        }

        Map<String, Object> claims = jwtService.validateAndExtractClaims(authHeader.substring(7));
        if (claims == null) {
            return reject(response, 401, "Access token invalid or expired.");
        }

        Object sidObj = claims.get("session_id");
        if (sidObj != null) {
            try {
                UUID sessionId = UUID.fromString(String.valueOf(sidObj));
                if (!sessionService.isSessionActive(sessionId)) {
                    return reject(response, 401, "Session has been revoked or expired.");
                }
            } catch (IllegalArgumentException e) {
                return reject(response, 401, "Invalid session identifier.");
            }
        }

        String role = StaffAuthService.canonicalRole(String.valueOf(claims.get("role")));

        // Invites endpoint permits ADMIN or HOSPITAL_STAFF (further scoped to orgId in StaffAuthService)
        if (path.startsWith("/api/admin/invites")) {
            if (!"ADMIN".equals(role) && !"HOSPITAL_STAFF".equals(role)) {
                return reject(response, 403, "Administrator or hospital administrator access required.");
            }
            return true;
        }

        // Remaining /api/admin/** routes strictly require ADMIN
        if (path.startsWith("/api/admin/")) {
            if (!"ADMIN".equals(role)) {
                return reject(response, 403, "Administrator access required.");
            }
            return true;
        }

        // Staff-only operational CAD endpoints
        if (isStaffOnlyEndpoint(path, method) && !STAFF_ROLES.contains(role)) {
            return reject(response, 403, "Authorized emergency staff privileges required.");
        }

        return true;
    }

    private boolean isPublicEndpoint(String path, String method) {
        if (path == null) return true;
        if (!path.startsWith("/api/")) return true;
        if (path.equals("/api/health") || path.startsWith("/actuator/")) return true;
        if (path.startsWith("/api/sos/guest")) return true;
        if (path.equals("/api/missions/sms-webhook")) return true;
        if (path.equals("/api/admin/auth/login") || path.equals("/api/admin/auth/mfa/verify")) return true;

        if (path.startsWith("/api/auth/")) {
            // Session inspection and global logout require an active authenticated JWT
            if (path.equals("/api/auth/logout-all") || path.startsWith("/api/auth/sessions")) {
                return false;
            }
            return true;
        }
        return false;
    }

    private boolean isStaffOnlyEndpoint(String path, String method) {
        if (path.startsWith("/api/analytics") || path.startsWith("/api/system") || path.equals("/api/audit")) {
            return true;
        }
        if (path.startsWith("/api/simulation") || path.startsWith("/api/predictive")
                || path.startsWith("/api/mci") || path.startsWith("/api/v2x")) {
            return true;
        }
        if (path.startsWith("/api/ambulances/") && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method))) {
            return true;
        }
        if (path.startsWith("/api/hospitals/") && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method))) {
            return true;
        }
        if (path.equals("/api/missions/notify-hospital")) {
            return true;
        }
        // Citizens may read GET /api/dispatches/{id}/route for live ambulance ETA, but cannot create/mutate dispatches
        if (path.startsWith("/api/dispatches")) {
            if ("GET".equals(method) && path.endsWith("/route")) {
                return false;
            }
            return true;
        }
        if (path.matches("^/api/emergencies/[^/]+/(auto-assign|close|candidates)$") && !"GET".equals(method)) {
            return true;
        }
        return false;
    }

    private boolean reject(HttpServletResponse res, int status, String msg) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + msg.replace("\"", "'") + "\"}");
        return false;
    }
}
