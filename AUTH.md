# Aegis Authentication & Security Architecture

This document explains the production authentication architecture of the Aegis emergency response platform across Citizens, Staff (Dispatchers, Field Responders, Hospital Coordinators), and System Administrators.

---

## 1. Design Goals & Threat Model

| Principal | Auth Path | Onboarding Model | Session Policy |
| :--- | :--- | :--- | :--- |
| **Citizen** | Passwordless 6-digit OTP (SMS or Email) + optional local App PIN | Unified `"Sign in or create account"`, `users` row created **only after OTP verify**, first-time onboarding + DPDP Act 2023 consent | 15m in-memory JWT + 30d rotating `httpOnly` refresh cookie (`aegis_refresh`) + CSRF (`X-CSRF-TOKEN`) |
| **Guest Caller (No Login)** | `"Call 112"` or `"Request emergency help without signing in"` (`POST /api/sos/guest`) | Collects only GPS + phone number, strictly IP & phone rate-limited | Scoped 1h read-only tracking token (`guest_sos_track`) |
| **Staff** (`DISPATCHER`, `RESPONDER`, `HOSPITAL_STAFF`) | `/staff/login`: Email + Argon2id Password + MFA (TOTP or SMS fallback). Optional `RESPONDER_PHONE_PIN_ENABLED` | **Invite-only** (48h single-use hashed link created by Admin or org-scoped Hospital Admin) | 15m in-memory JWT + 12h idle rotating `httpOnly` cookie; 5-fail 15m lockout + email alert |
| **Administrator** (`ADMIN`) | `/admin/login` (separate, unprominent) + optional `ADMIN_ALLOWED_IPS`: Email/Username + Argon2id Password + **Mandatory TOTP** | CLI bootstrap (`--seed-admin`) or env variables; never public UI | 15m JWT + 12h rotating cookie; all logins, invites, role actions written to immutable `audit_logs` |

---

## 2. Authentication Flow Diagrams

### 2A. Citizen Unified OTP & First-Time Onboarding

```mermaid
sequenceDiagram
    autonumber
    actor C as Citizen Browser / PWA
    participant API as Spring Boot AuthController
    participant OTP as OtpService + Provider (MSG91 / Resend / Mock)
    participant DB as PostgreSQL / H2

    C->>API: POST /api/auth/otp/request { channel, identifier }
    API->>OTP: Normalize (+91 E.164 / email), check cooldown (30s) & caps (5/hr id, 20/hr IP)
    OTP->>DB: Save OtpChallenge (HMAC-SHA256 codeHash, 5m TTL, 5 max attempts)
    OTP-->>C: Deliver 6-digit code ("<#> 123456 is your Aegis verification code...")
    API-->>C: 200 { challengeId, resendAfter: 30 }

    Note over C: Auto-submit 6 boxes, paste & WebOTP autofill
    C->>API: POST /api/auth/otp/verify { challengeId, code }
    API->>OTP: Constant-time HMAC verify & consume single-use challenge
    OTP-->>API: Verified (channel, normalized identifier)
    API->>DB: Lookup by phone_e164 / email (create user ONLY NOW if missing)
    API->>DB: Create UserSession (256-bit SHA-256 refresh hash, familyId, 30d TTL)
    API-->>C: 200 { accessToken, user: { isNewUser, profileCompleted } } + Set-Cookie: aegis_refresh (HttpOnly), aegis_csrf

    alt profileCompleted == false
        C->>API: PUT /api/me/profile { fullName, bloodGroup?, emergencyContacts?, consentAccepted: true }
        API->>DB: Save MedicalProfile + EmergencyContacts + dpdpConsentAt
    end
```

### 2B. Rotating Refresh Token & Reuse Detection

```mermaid
sequenceDiagram
    autonumber
    actor Client as Browser / Attacker
    participant Auth as AuthController (/api/auth/refresh)
    participant Sess as SessionService
    participant DB as sessions Table

    Client->>Auth: POST /api/auth/refresh (Cookie: aegis_refresh=T1 + X-CSRF-TOKEN)
    Auth->>Sess: Verify CSRF double-submit & lookup SHA-256(T1)
    alt T1 is active (revokedAt == null)
        Sess->>DB: Revoke T1, insert T2 in same familyId
        Auth-->>Client: 200 { accessToken } + Set-Cookie: aegis_refresh=T2
    else T1 was ALREADY rotated/revoked (Token Theft / Replay!)
        Sess->>DB: revokeFamily(familyId) + log SESSION_FAMILY_REVOKED in audit_logs
        Auth-->>Client: 401 Session revoked (forces re-login across family)
    end
```

### 2C. Invite-Only Staff Provisioning & MFA Login

```mermaid
sequenceDiagram
    autonumber
    actor Admin as Admin / Hospital Admin
    actor Staff as Dispatcher / Responder / Hospital Staff
    participant API as Backend (/api/admin/invites & /api/auth/staff/*)

    Admin->>API: POST /api/admin/invites { email, role, orgId }
    API-->>Admin: 200 { inviteUrl: "/accept-invite?token=..." } (+ Email sent, 48h TTL, single-use)
    Staff->>API: GET /api/auth/staff/invite-info?token=...
    API-->>Staff: { email, role, orgId, setupSecret, otpauthUri, setupToken }
    Staff->>API: POST /api/auth/staff/accept-invite { token, fullName, password, totpCode, setupToken }
    API-->>Staff: 200 { accessToken, role } + 12h rotating HttpOnly cookie
```

---

## 3. Provider Choice Rationale (India-Ready)

- **SMS (`SmsOtpProvider`):** **MSG91 Flow / OTP API** (with **Twilio REST** automatic fallback when Twilio env vars are configured instead of MSG91).
  - **Why MSG91 fits this stack best:** Native TRAI DLT parameter support (`DLT_ENTITY_ID`, `DLT_TEMPLATE_ID`, `SMS_SENDER_ID`), domestic Indian pricing (~INR 0.14–0.22/SMS vs ~INR 4–5/SMS international routes), direct Spring Boot `java.net.http.HttpClient` integration with zero heavy SDK bloat, and simple App Hash support for Android WebOTP (`<#> {OTP} ... {SMS_APP_HASH}`).
- **Email (`EmailOtpProvider`):** **Resend REST API** (`https://api.resend.com/emails`) via `HttpClient`. Simple JSON payload, fast inbox placement in India, trivial domain verification.
- **Development Mode (`MockOtpProvider`):** Enabled ONLY when `APP_ENV != production`. Prints OTPs and invite/reset links to server logs and accepts fixed test code `123456`. `OtpProviderStartupGuard` throws `IllegalStateException` and **aborts application startup** if `OTP_PROVIDER=mock` or `EMAIL_OTP_PROVIDER=mock` while `APP_ENV=production`.

---

## 4. Production Manual Setup Checklist

### A. India TRAI DLT Registration (Mandatory before live SMS in India)
1. Register your Principal Entity on a telecom DLT portal (Jio TrueConnect, Airtel DLT, or Vodafone Idea DLT) and obtain your **19-digit `DLT_ENTITY_ID`**.
2. Register your 6-character Header / Sender ID (e.g. `AEGISS`) -> set `SMS_SENDER_ID`.
3. Register an **Transactional / Service Implicit OTP Content Template** matching the exact SMS text:
   `"<#> {#var#} is your Aegis verification code. Valid for 5 minutes. Do not share it with anyone. {#var#}"`
   -> Copy the approved template ID to `DLT_TEMPLATE_ID` (and link it to a MSG91 Flow ID if using Flow).
4. Put live credentials in `.env`:
   `APP_ENV=production`, `OTP_PROVIDER=msg91`, `MSG91_AUTH_KEY=...`, `DLT_ENTITY_ID=...`, `DLT_TEMPLATE_ID=...`, `SMS_SENDER_ID=AEGISS`.

### B. Email DNS Authentication (SPF, DKIM, DMARC)
1. Add your sending domain (e.g. `aegisdispatch.org`) in Resend and publish the provided **DKIM (`TXT`)** and **SPF (`TXT`)** records in your DNS provider.
2. Add a DMARC TXT record (`v=DMARC1; p=quarantine; rua=mailto:security@aegisdispatch.org`).
3. Set `EMAIL_OTP_PROVIDER=resend`, `RESEND_API_KEY=re_...`, `EMAIL_FROM=no-reply@aegisdispatch.org`.

### C. Bootstrapping & Hardening the First Administrator
Never expose an admin registration page. Provision or rotate the first administrator via environment variables or the CLI seed flag:

```bash
# Option 1: Set env vars and run normal startup (admin is created if missing)
AEGIS_ADMIN_EMAIL=secops@yourhospital.org
AEGIS_ADMIN_PASSWORD=<strong-password>
AEGIS_ADMIN_TOTP_SECRET=<optional-base32-secret>

# Option 2: Invoke CLI seed flag to generate & print a fresh Base32 TOTP URI once
mvn -f backend/pom.xml spring-boot:run -Dspring-boot.run.arguments="--seed-admin"
```

Always configure distinct 32+ byte random secrets in production for:
- `JWT_SECRET`
- `OTP_HMAC_SECRET`
- `MFA_ENCRYPTION_KEY`
- `COOKIE_SECURE=true` (when served over HTTPS).
