package com.aegisdispatch.service;

/**
 * Abstraction for delivering OTPs and transactional auth messages over SMS or Email.
 */
public interface OtpProvider {
    String channel(); // "sms" or "email"
    String providerName();
    boolean isMock();
    void sendOtp(String recipient, String otpCode, String messageText);
    void sendTransactional(String recipient, String subject, String messageText);
}
