package com.aegisdispatch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Email OTP & transactional email provider (supports Resend REST API).
 */
@Service
public class EmailOtpProvider implements OtpProvider {

    private static final Logger log = LoggerFactory.getLogger(EmailOtpProvider.class);

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${app.otp.email-provider:mock}")
    private String configuredProvider;

    @Value("${app.otp.resend-api-key:}")
    private String resendApiKey;

    @Value("${app.otp.email-from:no-reply@aegisdispatch.org}")
    private String emailFrom;

    @Override
    public String channel() {
        return "email";
    }

    @Override
    public String providerName() {
        return configuredProvider;
    }

    @Override
    public boolean isMock() {
        return "mock".equalsIgnoreCase(configuredProvider);
    }

    @Override
    public void sendOtp(String recipientEmail, String otpCode, String messageText) {
        sendTransactional(recipientEmail, "Your Aegis Verification Code", messageText);
    }

    @Override
    public void sendTransactional(String recipientEmail, String subject, String messageText) {
        if ("resend".equalsIgnoreCase(configuredProvider)) {
            sendViaResend(recipientEmail, subject, messageText);
            return;
        }
        throw new IllegalStateException("EmailOtpProvider invoked with unsupported provider: " + configuredProvider);
    }

    private void sendViaResend(String to, String subject, String textBody) {
        if (resendApiKey == null || resendApiKey.isBlank()) {
            throw new IllegalStateException("Resend email provider requires RESEND_API_KEY");
        }
        try {
            String json = objectMapper.writeValueAsString(Map.of(
                    "from", emailFrom,
                    "to", List.of(to),
                    "subject", subject,
                    "text", textBody
            ));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.resend.com/emails"))
                    .header("Authorization", "Bearer " + resendApiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(8))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new RuntimeException("Resend returned HTTP " + res.statusCode());
            }
        } catch (Exception e) {
            log.error("Email dispatch failed: {}", e.getMessage());
            throw new RuntimeException("Failed to deliver email", e);
        }
    }
}
