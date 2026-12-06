package com.aegisdispatch.service;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Hard-fails startup if mock OTP providers are configured while running in production.
 */
@Component
public class OtpProviderStartupGuard {

    private final String appEnv;
    private final String smsProvider;
    private final String emailProvider;

    public OtpProviderStartupGuard(
            @Value("${app.env:development}") String appEnv,
            @Value("${app.otp.provider:mock}") String smsProvider,
            @Value("${app.otp.email-provider:mock}") String emailProvider
    ) {
        this.appEnv = appEnv;
        this.smsProvider = smsProvider;
        this.emailProvider = emailProvider;
    }

    @PostConstruct
    public void validate() {
        boolean isProd = "production".equalsIgnoreCase(appEnv) || "prod".equalsIgnoreCase(appEnv);
        if (isProd && ("mock".equalsIgnoreCase(smsProvider) || "mock".equalsIgnoreCase(emailProvider))) {
            throw new IllegalStateException(
                    "SECURITY BLOCK: Mock OTP provider (OTP_PROVIDER=" + smsProvider +
                    ", EMAIL_OTP_PROVIDER=" + emailProvider + ") cannot be enabled when APP_ENV=" + appEnv
            );
        }
    }
}
