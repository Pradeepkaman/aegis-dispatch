package com.aegisdispatch.websocket;

import com.aegisdispatch.service.JwtService;
import com.aegisdispatch.service.SessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

/**
 * WebSocket configuration with strict origin allowlist and JWT + active session handshake enforcement.
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final LiveSocketHandler handler;
    private final JwtService jwtService;
    private final SessionService sessionService;

    @Value("${app.cors-allowed-origins:${CORS_ORIGIN:http://localhost:5173,http://localhost:8080,http://127.0.0.1:5173,http://127.0.0.1:8080}}")
    private String allowedOrigins;

    public WebSocketConfig(LiveSocketHandler handler, JwtService jwtService, SessionService sessionService) {
        this.handler = handler;
        this.jwtService = jwtService;
        this.sessionService = sessionService;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        String[] origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty() && !"*".equals(s))
                .toArray(String[]::new);

        registry.addHandler(handler, "/ws/live")
                .addInterceptors(new HandshakeInterceptor() {
                    @Override
                    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
                        String token = UriComponentsBuilder.fromUri(request.getURI())
                                .build()
                                .getQueryParams()
                                .getFirst("token");
                        if (token == null || token.isBlank()) {
                            String authHeader = request.getHeaders().getFirst("Authorization");
                            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                                token = authHeader.substring(7);
                            }
                        }
                        if (token == null || token.isBlank()) {
                            response.setStatusCode(HttpStatus.UNAUTHORIZED);
                            return false;
                        }
                        Map<String, Object> claims = jwtService.validateAndExtractClaims(token);
                        if (claims == null) {
                            response.setStatusCode(HttpStatus.UNAUTHORIZED);
                            return false;
                        }
                        Object sidObj = claims.get("session_id");
                        if (sidObj != null) {
                            try {
                                if (!sessionService.isSessionActive(UUID.fromString(String.valueOf(sidObj)))) {
                                    response.setStatusCode(HttpStatus.UNAUTHORIZED);
                                    return false;
                                }
                            } catch (IllegalArgumentException e) {
                                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                                return false;
                            }
                        }
                        attributes.put("role", String.valueOf(claims.get("role")));
                        attributes.put("sub", String.valueOf(claims.get("sub")));
                        return true;
                    }

                    @Override
                    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                               WebSocketHandler wsHandler, Exception exception) {
                    }
                })
                .setAllowedOriginPatterns(origins);
    }
}
