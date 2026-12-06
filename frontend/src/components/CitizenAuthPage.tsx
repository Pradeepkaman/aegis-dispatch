import React, { useEffect, useRef, useState } from 'react';
import { AuthSession } from '../types';
import { useMode } from '../services/ModeProvider';
import {
  Phone,
  Mail,
  ShieldCheck,
  AlertTriangle,
  ArrowLeft,
  Loader2,
  MapPin,
  Users,
  PhoneCall,
  RefreshCw,
} from 'lucide-react';

interface Props {
  onLogin: (session: AuthSession) => void;
  onNavigate: (path: string) => void;
}

const COUNTRY_CODES = [
  { code: '+91', label: 'India (+91)' },
  { code: '+1', label: 'US / Canada (+1)' },
  { code: '+44', label: 'UK (+44)' },
  { code: '+65', label: 'Singapore (+65)' },
  { code: '+971', label: 'UAE (+971)' },
];

export const CitizenAuthPage: React.FC<Props> = ({ onLogin, onNavigate }) => {
  const { dataSource, isBackendReachable } = useMode();

  const [channel, setChannel] = useState<'sms' | 'email'>('sms');
  const [countryCode, setCountryCode] = useState('+91');
  const [phoneInput, setPhoneInput] = useState('');
  const [emailInput, setEmailInput] = useState('');

  const [step, setStep] = useState<'IDENTIFIER' | 'OTP'>('IDENTIFIER');
  const [challengeId, setChallengeId] = useState('');
  const [maskedTarget, setMaskedTarget] = useState('');
  const [digits, setDigits] = useState<string[]>(['', '', '', '', '', '']);
  const [resendSeconds, setResendSeconds] = useState(0);
  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [attemptsLeft, setAttemptsLeft] = useState<number | null>(null);

  const [showGuestSos, setShowGuestSos] = useState(false);
  const [guestPhone, setGuestPhone] = useState('');
  const [guestCoords, setGuestCoords] = useState<{ lat: number; lon: number }>({ lat: 12.9716, lon: 77.5946 });
  const [guestAddress, setGuestAddress] = useState('Detecting current GPS location...');
  const [guestNote, setGuestNote] = useState('');
  const [guestLoading, setGuestLoading] = useState(false);
  const [guestError, setGuestError] = useState<string | null>(null);
  const [guestConfirmed, setGuestConfirmed] = useState<{ emergencyId: string; message: string } | null>(null);

  const otpRefs = useRef<Array<HTMLInputElement | null>>([]);

  useEffect(() => {
    if (resendSeconds <= 0) return;
    const t = setInterval(() => {
      setResendSeconds((prev) => (prev > 0 ? prev - 1 : 0));
    }, 1000);
    return () => clearInterval(t);
  }, [resendSeconds]);

  useEffect(() => {
    if (step !== 'OTP' || channel !== 'sms') return;
    if (typeof window === 'undefined' || !('OTPCredential' in window) || !navigator.credentials) return;

    const ac = new AbortController();
    (navigator.credentials as any)
      .get({
        otp: { transport: ['sms'] },
        signal: ac.signal,
      })
      .then((otp: any) => {
        if (otp?.code && /^\d{6}$/.test(otp.code)) {
          setDigits(otp.code.split(''));
          handleVerifyCode(otp.code);
        }
      })
      .catch(() => {});

    return () => ac.abort();
  }, [step, channel, challengeId]);

  const buildIdentifier = (): string => {
    if (channel === 'email') {
      return emailInput.trim().toLowerCase();
    }
    const cleanDigits = phoneInput.replace(/[^0-9+]/g, '');
    if (cleanDigits.startsWith('+')) return cleanDigits;
    const numeric = cleanDigits.replace(/[^0-9]/g, '');
    return `${countryCode}${numeric}`;
  };

  const handleRequestOtp = async (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    setErrorMsg(null);
    setAttemptsLeft(null);

    const identifier = buildIdentifier();
    if (channel === 'sms' && identifier.replace(/[^0-9]/g, '').length < 10) {
      setErrorMsg('Please enter a valid 10-digit mobile number.');
      return;
    }
    if (channel === 'email' && !identifier.includes('@')) {
      setErrorMsg('Please enter a valid email address.');
      return;
    }

    setLoading(true);
    try {
      const res = await dataSource.requestOtp(channel, identifier, 'citizen_login');
      setChallengeId(res.challengeId);
      setResendSeconds(res.resendAfter || 30);
      setMaskedTarget(identifier);
      setDigits(['', '', '', '', '', '']);
      setStep('OTP');
      setTimeout(() => otpRefs.current[0]?.focus(), 80);
    } catch (err: any) {
      if (err?.data?.resendAfter) {
        setResendSeconds(Number(err.data.resendAfter));
      }
      setErrorMsg(err?.message || 'Unable to send verification code. Please try again.');
    } finally {
      setLoading(false);
    }
  };

  const handleVerifyCode = async (codeStr: string) => {
    if (!challengeId || codeStr.length !== 6 || loading) return;
    setErrorMsg(null);
    setLoading(true);
    try {
      const session = await dataSource.verifyOtp(challengeId, codeStr, navigator.userAgent);
      onLogin(session);
    } catch (err: any) {
      if (typeof err?.data?.attemptsRemaining === 'number') {
        setAttemptsLeft(err.data.attemptsRemaining);
      }
      setErrorMsg(err?.message || 'Verification failed. Please check the 6-digit code.');
      setDigits(['', '', '', '', '', '']);
      setTimeout(() => otpRefs.current[0]?.focus(), 80);
    } finally {
      setLoading(false);
    }
  };

  const handleDigitChange = (idx: number, val: string) => {
    const clean = val.replace(/\D/g, '');
    if (clean.length > 1) {
      const chars = clean.slice(0, 6).split('');
      const next = [...digits];
      chars.forEach((c, i) => {
        if (idx + i < 6) next[idx + i] = c;
      });
      setDigits(next);
      const joined = next.join('');
      if (joined.length === 6) {
        handleVerifyCode(joined);
      } else {
        otpRefs.current[Math.min(5, idx + chars.length)]?.focus();
      }
      return;
    }

    const next = [...digits];
    next[idx] = clean;
    setDigits(next);
    if (clean && idx < 5) {
      otpRefs.current[idx + 1]?.focus();
    }
    const joined = next.join('');
    if (joined.length === 6) {
      handleVerifyCode(joined);
    }
  };

  const handleDigitKeyDown = (idx: number, e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === 'Backspace' && !digits[idx] && idx > 0) {
      otpRefs.current[idx - 1]?.focus();
    }
  };

  const handlePaste = (e: React.ClipboardEvent) => {
    const text = e.clipboardData.getData('text').replace(/\D/g, '').slice(0, 6);
    if (text.length > 0) {
      e.preventDefault();
      const next = ['', '', '', '', '', ''];
      text.split('').forEach((c, i) => {
        next[i] = c;
      });
      setDigits(next);
      if (text.length === 6) {
        handleVerifyCode(text);
      } else {
        otpRefs.current[Math.min(5, text.length)]?.focus();
      }
    }
  };

  const openGuestSosModal = () => {
    setShowGuestSos(true);
    setGuestError(null);
    setGuestConfirmed(null);
    if (typeof navigator !== 'undefined' && navigator.geolocation) {
      navigator.geolocation.getCurrentPosition(
        (pos) => {
          setGuestCoords({ lat: pos.coords.latitude, lon: pos.coords.longitude });
          setGuestAddress(`GPS (${pos.coords.latitude.toFixed(4)}, ${pos.coords.longitude.toFixed(4)})`);
        },
        () => {
          setGuestAddress('Bengaluru Central (GPS permission unavailable - manual fallback)');
        },
        { timeout: 6000 }
      );
    } else {
      setGuestAddress('Bengaluru Central (GPS fallback)');
    }
  };

  const handleGuestSosSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setGuestError(null);
    setGuestLoading(true);
    try {
      const normalizedPhone = guestPhone.startsWith('+')
        ? guestPhone
        : `${countryCode}${guestPhone.replace(/[^0-9]/g, '')}`;
      const res = await dataSource.submitGuestSos({
        phone: normalizedPhone,
        latitude: guestCoords.lat,
        longitude: guestCoords.lon,
        address: guestAddress,
        type: 'MEDICAL',
        description: guestNote || 'Guest emergency SOS triggered without login',
      });
      setGuestConfirmed({ emergencyId: res.emergencyId, message: res.message });
    } catch (err: any) {
      setGuestError(err?.message || 'Failed to send SOS alert. Please dial 112 immediately.');
    } finally {
      setGuestLoading(false);
    }
  };

  return (
    <div className="aegis-auth-page">
      <div className="aegis-auth-topbar">
        <div className="aegis-auth-brand">
          <div className="aegis-auth-brand-icon">
            <ShieldCheck size={22} />
          </div>
          <div>
            <div className="aegis-auth-brand-title">Aegis</div>
            <div className="aegis-auth-brand-sub">Emergency Response Platform</div>
          </div>
        </div>

        <a href="tel:112" className="aegis-call-112-btn" data-testid="call-112-btn">
          <PhoneCall size={15} />
          <span>Call 112</span>
        </a>
      </div>

      {!isBackendReachable && (
        <div className="aegis-auth-alert aegis-auth-alert--error">
          <AlertTriangle size={18} style={{ flexShrink: 0, marginTop: 2 }} />
          <span>Emergency gateway is reconnecting. If you need immediate help, dial 112 directly.</span>
        </div>
      )}

      <div className="aegis-auth-card">
        {step === 'IDENTIFIER' ? (
          <>
            <div>
              <h1 className="aegis-auth-h1">Sign in or create account</h1>
              <p className="aegis-auth-subtitle">
                One fast verification step. No passwords required for citizens.
              </p>
            </div>

            {errorMsg && (
              <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
                <AlertTriangle size={17} style={{ flexShrink: 0, marginTop: 2 }} />
                <span>{errorMsg}</span>
              </div>
            )}

            <form onSubmit={handleRequestOtp} className="aegis-auth-form">
              {channel === 'sms' ? (
                <div>
                  <label className="aegis-auth-label">Mobile Number</label>
                  <div className="aegis-auth-phone-row">
                    <select
                      aria-label="Country code"
                      value={countryCode}
                      onChange={(e) => setCountryCode(e.target.value)}
                      className="aegis-auth-select"
                    >
                      {COUNTRY_CODES.map((c) => (
                        <option key={c.code} value={c.code}>
                          {c.label}
                        </option>
                      ))}
                    </select>
                    <div className="aegis-auth-input-wrap">
                      <span className="aegis-auth-input-icon">
                        <Phone size={16} />
                      </span>
                      <input
                        type="tel"
                        inputMode="tel"
                        autoComplete="tel-national"
                        placeholder="98765 43210"
                        value={phoneInput}
                        onChange={(e) => setPhoneInput(e.target.value)}
                        data-testid="citizen-phone-input"
                        className="aegis-auth-input aegis-auth-input--with-icon"
                        required
                      />
                    </div>
                  </div>
                </div>
              ) : (
                <div>
                  <label className="aegis-auth-label">Email Address</label>
                  <div className="aegis-auth-input-wrap">
                    <span className="aegis-auth-input-icon">
                      <Mail size={16} />
                    </span>
                    <input
                      type="email"
                      autoComplete="email"
                      placeholder="name@example.com"
                      value={emailInput}
                      onChange={(e) => setEmailInput(e.target.value)}
                      data-testid="citizen-email-input"
                      className="aegis-auth-input aegis-auth-input--with-icon"
                      required
                    />
                  </div>
                </div>
              )}

              <button
                type="submit"
                disabled={loading}
                data-testid="citizen-continue-btn"
                className="aegis-btn-primary"
              >
                {loading && <Loader2 size={16} className="aegis-spin" />}
                <span>Continue</span>
              </button>
            </form>

            <div className="aegis-auth-center-row">
              <button
                type="button"
                onClick={() => {
                  setErrorMsg(null);
                  setChannel(channel === 'sms' ? 'email' : 'sms');
                }}
                data-testid="toggle-channel-btn"
                className="aegis-btn-text"
              >
                {channel === 'sms' ? 'Use email instead' : 'Use mobile number instead'}
              </button>
            </div>
          </>
        ) : (
          <div>
            <button
              type="button"
              onClick={() => {
                setStep('IDENTIFIER');
                setErrorMsg(null);
                setAttemptsLeft(null);
              }}
              data-testid="change-identifier-btn"
              className="aegis-btn-text"
              style={{ marginBottom: 12 }}
            >
              <ArrowLeft size={15} />
              <span>{channel === 'sms' ? 'Change number' : 'Change email'}</span>
            </button>

            <h1 className="aegis-auth-h1" style={{ fontSize: 21 }}>Enter 6-digit code</h1>
            <p className="aegis-auth-subtitle">
              Sent to <strong>{maskedTarget}</strong>. Valid for 5 minutes.
            </p>

            {errorMsg && (
              <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
                <div>
                  <div>{errorMsg}</div>
                  {attemptsLeft !== null && attemptsLeft > 0 && (
                    <div style={{ marginTop: 4, fontWeight: 700 }}>
                      {attemptsLeft} attempt(s) left before code lockout.
                    </div>
                  )}
                </div>
              </div>
            )}

            <div className="aegis-otp-grid" onPaste={handlePaste}>
              {digits.map((digit, idx) => (
                <input
                  key={idx}
                  ref={(el) => {
                    otpRefs.current[idx] = el;
                  }}
                  type="text"
                  inputMode="numeric"
                  maxLength={idx === 0 ? 6 : 1}
                  autoComplete={idx === 0 ? 'one-time-code' : 'off'}
                  aria-label={`OTP digit ${idx + 1}`}
                  data-testid={`otp-box-${idx}`}
                  value={digit}
                  onChange={(e) => handleDigitChange(idx, e.target.value)}
                  onKeyDown={(e) => handleDigitKeyDown(idx, e)}
                  className="aegis-otp-box"
                />
              ))}
            </div>

            <button
              type="button"
              disabled={loading || digits.join('').length !== 6}
              onClick={() => handleVerifyCode(digits.join(''))}
              data-testid="verify-otp-btn"
              className="aegis-btn-primary"
            >
              {loading && <Loader2 size={16} className="aegis-spin" />}
              <span>Verify & Continue</span>
            </button>

            <div className="aegis-auth-center-row" style={{ fontSize: 13, color: 'var(--md-sys-color-text-secondary)' }}>
              {resendSeconds > 0 ? (
                <span>Resend code in {resendSeconds}s</span>
              ) : (
                <button
                  type="button"
                  onClick={() => handleRequestOtp()}
                  disabled={loading}
                  data-testid="resend-otp-btn"
                  className="aegis-btn-text"
                >
                  <RefreshCw size={14} />
                  <span>Resend verification code</span>
                </button>
              )}
            </div>
          </div>
        )}

        <div className="aegis-auth-divider-footer">
          <button
            type="button"
            onClick={openGuestSosModal}
            data-testid="guest-sos-trigger"
            className="aegis-guest-sos-btn"
          >
            <AlertTriangle size={16} />
            <span>Request emergency help without signing in</span>
          </button>

          <div className="aegis-auth-staff-row">
            <span>Emergency Personnel?</span>
            <button
              type="button"
              onClick={() => onNavigate('/staff/login')}
              data-testid="staff-signin-link"
              className="aegis-btn-text"
            >
              <Users size={15} />
              <span>Staff sign in</span>
            </button>
          </div>
        </div>
      </div>

      <div className="aegis-auth-legal-links">
        <button type="button" onClick={() => onNavigate('/privacy')} className="aegis-btn-text aegis-btn-text--muted" style={{ fontSize: 12 }}>
          Data Protection Notice
        </button>
        <span>•</span>
        <button type="button" onClick={() => onNavigate('/terms')} className="aegis-btn-text aegis-btn-text--muted" style={{ fontSize: 12 }}>
          Terms of Use
        </button>
      </div>

      {showGuestSos && (
        <div className="aegis-modal-backdrop">
          <div className="aegis-modal-card">
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
              <h2 style={{ margin: 0, fontSize: 18, fontWeight: 700, color: 'var(--md-sys-color-emergency)', display: 'flex', alignItems: 'center', gap: 8 }}>
                <AlertTriangle size={20} />
                Guest Emergency SOS
              </h2>
              <button
                type="button"
                onClick={() => setShowGuestSos(false)}
                className="aegis-btn-text aegis-btn-text--muted"
              >
                Close
              </button>
            </div>

            {guestConfirmed ? (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
                <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--success">
                  <div>
                    <div style={{ fontWeight: 700 }}>SOS Incident #{guestConfirmed.emergencyId.slice(0, 8)}</div>
                    <div style={{ marginTop: 4 }}>{guestConfirmed.message}</div>
                  </div>
                </div>
                <a href="tel:112" className="aegis-btn-primary aegis-btn-primary--danger" style={{ textDecoration: 'none' }}>
                  <PhoneCall size={16} />
                  <span>Call 112 Voice Helpline</span>
                </a>
              </div>
            ) : (
              <form onSubmit={handleGuestSosSubmit} className="aegis-auth-form" style={{ marginTop: 8 }}>
                <p className="aegis-auth-subtitle" style={{ fontSize: 13 }}>
                  Dispatches are prioritized immediately without waiting for sign-in. Share only your callback number and location.
                </p>

                {guestError && (
                  <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
                    <span>{guestError}</span>
                  </div>
                )}

                <div>
                  <label className="aegis-auth-label">Callback Mobile Number</label>
                  <input
                    type="tel"
                    placeholder="+91 9876543210"
                    value={guestPhone}
                    onChange={(e) => setGuestPhone(e.target.value)}
                    data-testid="guest-sos-phone"
                    className="aegis-auth-input"
                    required
                  />
                </div>

                <div>
                  <label className="aegis-auth-label">Incident Location / Landmark</label>
                  <div className="aegis-auth-input-wrap">
                    <span className="aegis-auth-input-icon">
                      <MapPin size={16} />
                    </span>
                    <input
                      type="text"
                      value={guestAddress}
                      onChange={(e) => setGuestAddress(e.target.value)}
                      className="aegis-auth-input aegis-auth-input--with-icon"
                      required
                    />
                  </div>
                </div>

                <div>
                  <label className="aegis-auth-label">Brief Situation Note (optional)</label>
                  <input
                    type="text"
                    placeholder="e.g., Road collision near Indiranagar Metro"
                    value={guestNote}
                    onChange={(e) => setGuestNote(e.target.value)}
                    className="aegis-auth-input"
                  />
                </div>

                <button
                  type="submit"
                  disabled={guestLoading}
                  data-testid="guest-sos-submit"
                  className="aegis-btn-primary aegis-btn-primary--danger"
                >
                  {guestLoading && <Loader2 size={16} className="aegis-spin" />}
                  <span>Send Priority Guest SOS</span>
                </button>
              </form>
            )}
          </div>
        </div>
      )}
    </div>
  );
};
