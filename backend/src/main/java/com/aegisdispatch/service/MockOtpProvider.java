package com.aegisdispatch.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Development-only OTP & transactional message provider.
 * Prints OTPs to server console and supports fixed dev code 123456 ONLY when app.env != production.
 */
@Service
public class MockOtpProvider implements OtpProvider {

    private static final Logger log = LoggerFactory.getLogger(MockOtpProvider.class);

    private final String appEnv;

    public MockOtpProvider(@Value("${app.env:development}") String appEnv) {
        this.appEnv = appEnv;
    }

    @Override
    public String channel() {
        return "mock";
    }

    @Override
    public String providerName() {
        return "mock";
    }

    @Override
    public boolean isMock() {
        return true;
    }

    public boolean isProductionEnv() {
        return "production".equalsIgnoreCase(appEnv) || "prod".equalsIgnoreCase(appEnv);
    }

    @Override
    public void sendOtp(String recipient, String otpCode, String messageText) {
        if (isProductionEnv()) {
            throw new IllegalStateException("MockOtpProvider cannot be used in production");
        }
        log.info("[DEV OTP -> {}] Code: {} | Message: {}", recipient, otpCode, messageText);
    }

    @Override
    public void sendTransactional(String recipient, String subject, String messageText) {
        if (isProductionEnv()) {
            throw new IllegalStateException("MockOtpProvider cannot be used in production");
        }
        log.info("[DEV EMAIL/SMS -> {}] Subject: {} | Body: {}", recipient, subject, messageText);
    }
}
