package com.aegisdispatch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * India-ready SMS OTP provider supporting MSG91 (with TRAI DLT parameters) and Twilio REST fallback.
 */
@Service
public class SmsOtpProvider implements OtpProvider {

    private static final Logger log = LoggerFactory.getLogger(SmsOtpProvider.class);

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${app.otp.provider:mock}")
    private String configuredProvider;

    @Value("${app.otp.msg91-auth-key:}")
    private String msg91AuthKey;

    @Value("${app.otp.dlt-entity-id:}")
    private String dltEntityId;

    @Value("${app.otp.dlt-template-id:}")
    private String dltTemplateId;

    @Value("${app.otp.sms-sender-id:AEGISS}")
    private String senderId;

    @Value("${twilio.account.sid:}")
    private String twilioSid;

    @Value("${twilio.auth.token:}")
    private String twilioToken;

    @Value("${twilio.phone.number:}")
    private String twilioFrom;

    @Override
    public String channel() {
        return "sms";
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
    public void sendOtp(String recipientE164, String otpCode, String messageText) {
        if ("msg91".equalsIgnoreCase(configuredProvider)) {
            sendViaMsg91(recipientE164, otpCode);
            return;
        }
        if ("twilio".equalsIgnoreCase(configuredProvider)) {
            sendViaTwilio(recipientE164, messageText);
            return;
        }
        throw new IllegalStateException("SmsOtpProvider invoked with unsupported provider: " + configuredProvider);
    }

    @Override
    public void sendTransactional(String recipient, String subject, String messageText) {
        if ("twilio".equalsIgnoreCase(configuredProvider)) {
            sendViaTwilio(recipient, messageText);
        } else {
            log.info("[SMS Notification -> {}]: {}", maskRecipient(recipient), messageText);
        }
    }

    private void sendViaMsg91(String recipientE164, String otpCode) {
        if (msg91AuthKey == null || msg91AuthKey.isBlank() || dltTemplateId == null || dltTemplateId.isBlank()) {
            throw new IllegalStateException("MSG91 requires MSG91_AUTH_KEY and DLT_TEMPLATE_ID");
        }
        try {
            String mobileNo = recipientE164.replace("+", "");
            Map<String, Object> payload = Map.of(
                    "template_id", dltTemplateId,
                    "sender", senderId,
                    "DLT_TE_ID", dltTemplateId,
                    "DLT_ENTITY_ID", dltEntityId != null ? dltEntityId : "",
                    "recipients", List.of(Map.of("mobiles", mobileNo, "OTP", otpCode))
            );
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://control.msg91.com/api/v5/flow"))
                    .header("authkey", msg91AuthKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(8))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new RuntimeException("MSG91 returned HTTP " + res.statusCode());
            }
        } catch (Exception e) {
            log.error("MSG91 SMS dispatch failed for {}: {}", maskRecipient(recipientE164), e.getMessage());
            throw new RuntimeException("Failed to deliver SMS verification code", e);
        }
    }

    private void sendViaTwilio(String recipientE164, String messageText) {
        if (twilioSid == null || twilioSid.isBlank() || twilioToken == null || twilioToken.isBlank() || twilioFrom == null || twilioFrom.isBlank()) {
            throw new IllegalStateException("Twilio requires TWILIO_ACCOUNT_SID, TWILIO_AUTH_TOKEN, and TWILIO_PHONE_NUMBER");
        }
        try {
            String url = String.format("https://api.twilio.com/2010-04-01/Accounts/%s/Messages.json", twilioSid);
            String form = "To=" + URLEncoder.encode(recipientE164, StandardCharsets.UTF_8)
                    + "&From=" + URLEncoder.encode(twilioFrom, StandardCharsets.UTF_8)
                    + "&Body=" + URLEncoder.encode(messageText, StandardCharsets.UTF_8);
            String auth = Base64.getEncoder().encodeToString((twilioSid + ":" + twilioToken).getBytes(StandardCharsets.UTF_8));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Basic " + auth)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .timeout(Duration.ofSeconds(8))
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new RuntimeException("Twilio returned HTTP " + res.statusCode());
            }
        } catch (Exception e) {
            log.error("Twilio SMS dispatch failed for {}: {}", maskRecipient(recipientE164), e.getMessage());
            throw new RuntimeException("Failed to deliver SMS verification code", e);
        }
    }

    private static String maskRecipient(String s) {
        if (s == null || s.length() <= 4) return "****";
        return "***" + s.substring(s.length() - 4);
    }
}
