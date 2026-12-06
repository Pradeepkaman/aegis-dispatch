import React, { useEffect, useState } from 'react';
import { AuthSession } from '../types';
import { useMode } from '../services/ModeProvider';
import { StaffLoginMfaChallenge } from '../services/DataSource';
import {
  Shield,
  ArrowLeft,
  Lock,
  Mail,
  KeyRound,
  AlertTriangle,
  Loader2,
  Smartphone,
  CheckCircle2,
  Copy,
} from 'lucide-react';

interface Props {
  initialView?: 'login' | 'forgot' | 'reset';
  onLogin: (session: AuthSession) => void;
  onNavigate: (path: string) => void;
}

export const StaffLoginPage: React.FC<Props> = ({ initialView = 'login', onLogin, onNavigate }) => {
  const { dataSource } = useMode();

  const [view, setView] = useState<'login' | 'mfa' | 'responder-pin' | 'forgot' | 'reset'>(initialView);
  const [responderPinEnabled, setResponderPinEnabled] = useState(false);

  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');

  const [mfaChallenge, setMfaChallenge] = useState<StaffLoginMfaChallenge | null>(null);
  const [mfaMethod, setMfaMethod] = useState<'totp' | 'sms'>('totp');
  const [mfaCode, setMfaCode] = useState('');
  const [smsChallengeId, setSmsChallengeId] = useState('');
  const [smsMaskedPhone, setSmsMaskedPhone] = useState('');

  const [respPhone, setRespPhone] = useState('');
  const [respChallengeId, setRespChallengeId] = useState('');
  const [respOtp, setRespOtp] = useState('');
  const [respPin, setRespPin] = useState('');

  const [forgotEmail, setForgotEmail] = useState('');
  const [forgotSuccess, setForgotSuccess] = useState<string | null>(null);
  const [resetToken, setResetToken] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');

  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [copiedSecret, setCopiedSecret] = useState(false);

  useEffect(() => {
    dataSource
      .getAuthConfig()
      .then((cfg) => setResponderPinEnabled(Boolean(cfg.responderPhonePinEnabled)))
      .catch(() => {});

    if (initialView === 'reset' && typeof window !== 'undefined') {
      const token = new URLSearchParams(window.location.search).get('token') || '';
      setResetToken(token);
      setView('reset');
    } else if (initialView === 'forgot') {
      setView('forgot');
    } else {
      setView('login');
    }
  }, [initialView]);

  const handleStaffPasswordSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg(null);
    setLoading(true);
    try {
      const challenge = await dataSource.staffLogin(email.trim(), password);
      setMfaChallenge(challenge);
      setMfaMethod('totp');
      setMfaCode('');
      setView('mfa');
    } catch (err: any) {
      setErrorMsg(err?.message || 'Invalid credentials.');
    } finally {
      setLoading(false);
    }
  };

  const handleRequestMfaSms = async () => {
    if (!mfaChallenge) return;
    setErrorMsg(null);
    setLoading(true);
    try {
      const res = await dataSource.sendStaffMfaSms(mfaChallenge.mfaToken);
      setSmsChallengeId(res.challengeId);
      setSmsMaskedPhone(res.maskedPhone);
      setMfaMethod('sms');
      setMfaCode('');
    } catch (err: any) {
      setErrorMsg(err?.message || 'Unable to send SMS MFA code.');
    } finally {
      setLoading(false);
    }
  };

  const handleVerifyMfa = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!mfaChallenge) return;
    setErrorMsg(null);
    setLoading(true);
    try {
      const session = await dataSource.verifyStaffMfa({
        mfaToken: mfaChallenge.mfaToken,
        code: mfaCode.trim(),
        method: mfaMethod,
        challengeId: mfaMethod === 'sms' ? smsChallengeId : undefined,
      });
      onLogin(session);
    } catch (err: any) {
      setErrorMsg(err?.message || 'MFA verification failed.');
    } finally {
      setLoading(false);
    }
  };

  const handleRequestResponderOtp = async () => {
    setErrorMsg(null);
    setLoading(true);
    try {
      const normalized = respPhone.startsWith('+') ? respPhone : `+91${respPhone.replace(/[^0-9]/g, '')}`;
      const res = await dataSource.requestOtp('sms', normalized, 'responder_login');
      setRespChallengeId(res.challengeId);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Unable to request OTP.');
    } finally {
      setLoading(false);
    }
  };

  const handleResponderPinSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg(null);
    setLoading(true);
    try {
      const session = await dataSource.responderPhonePinLogin({
        challengeId: respChallengeId,
        code: respOtp.trim(),
        pin: respPin.trim(),
      });
      onLogin(session);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Responder sign-in failed.');
    } finally {
      setLoading(false);
    }
  };

  const handleForgotSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg(null);
    setLoading(true);
    try {
      const res = await dataSource.forgotPassword(forgotEmail.trim());
      setForgotSuccess(res.message);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Failed to submit reset request.');
    } finally {
      setLoading(false);
    }
  };

  const handleResetSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg(null);
    if (newPassword !== confirmPassword) {
      setErrorMsg('Passwords do not match.');
      return;
    }
    setLoading(true);
    try {
      const res = await dataSource.resetPassword(resetToken, newPassword);
      setForgotSuccess(res.message);
      setTimeout(() => {
        setForgotSuccess(null);
        onNavigate('/staff/login');
        setView('login');
      }, 1500);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Unable to reset password.');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="aegis-auth-page">
      <div className="aegis-auth-topbar">
        <button type="button" onClick={() => onNavigate('/')} className="aegis-btn-text">
          <ArrowLeft size={16} />
          <span>Citizen Portal</span>
        </button>
        <span className="aegis-pill-badge">Invite-Only Staff Access</span>
      </div>

      <div className="aegis-auth-card">
        <div className="aegis-auth-brand" style={{ marginBottom: 18 }}>
          <div className="aegis-auth-brand-icon">
            <Shield size={20} />
          </div>
          <div>
            <h1 className="aegis-auth-h1" style={{ fontSize: 21 }}>Authorized Staff Sign In</h1>
            <p className="aegis-auth-subtitle" style={{ fontSize: 12 }}>
              Role assignment is enforced server-side from your invitation.
            </p>
          </div>
        </div>

        {errorMsg && (
          <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
            <AlertTriangle size={17} style={{ flexShrink: 0, marginTop: 2 }} />
            <span>{errorMsg}</span>
          </div>
        )}

        {forgotSuccess && (
          <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--success">
            <CheckCircle2 size={17} style={{ flexShrink: 0, marginTop: 2 }} />
            <span>{forgotSuccess}</span>
          </div>
        )}

        {view === 'login' && (
          <form onSubmit={handleStaffPasswordSubmit} className="aegis-auth-form">
            <div>
              <label className="aegis-auth-label">Work Email or Staff ID</label>
              <div className="aegis-auth-input-wrap">
                <span className="aegis-auth-input-icon"><Mail size={16} /></span>
                <input
                  type="text"
                  autoComplete="username"
                  placeholder="name@aegis.local"
                  value={email}
                  onChange={(e) => setEmail(e.target.value)}
                  data-testid="staff-email-input"
                  className="aegis-auth-input aegis-auth-input--with-icon"
                  required
                />
              </div>
            </div>

            <div>
              <label className="aegis-auth-label">Password</label>
              <div className="aegis-auth-input-wrap">
                <span className="aegis-auth-input-icon"><Lock size={16} /></span>
                <input
                  type="password"
                  autoComplete="current-password"
                  placeholder="Enter password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  data-testid="staff-password-input"
                  className="aegis-auth-input aegis-auth-input--with-icon"
                  required
                />
              </div>
            </div>

            <button
              type="submit"
              disabled={loading}
              data-testid="staff-login-submit"
              className="aegis-btn-primary"
            >
              {loading && <Loader2 size={16} className="aegis-spin" />}
              <span>Continue to MFA</span>
            </button>

            <div className="aegis-auth-staff-row" style={{ paddingTop: 4 }}>
              <button
                type="button"
                onClick={() => {
                  setErrorMsg(null);
                  setView('forgot');
                }}
                className="aegis-btn-text"
              >
                Forgot password?
              </button>

              {responderPinEnabled && (
                <button
                  type="button"
                  onClick={() => {
                    setErrorMsg(null);
                    setView('responder-pin');
                  }}
                  data-testid="responder-quick-pin-toggle"
                  className="aegis-btn-text aegis-btn-text--muted"
                >
                  <Smartphone size={14} />
                  <span>Responder Phone + PIN</span>
                </button>
              )}
            </div>
          </form>
        )}

        {view === 'mfa' && mfaChallenge && (
          <form onSubmit={handleVerifyMfa} className="aegis-auth-form">
            {mfaChallenge.mfaSetupRequired && mfaChallenge.setupSecret && (
              <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--info" style={{ flexDirection: 'column', gap: 8 }}>
                <div style={{ fontWeight: 700 }}>First-Time Authenticator Enrollment Required</div>
                <div style={{ fontSize: 12 }}>
                  Add this key to Google Authenticator / Authy / 1Password, then enter the 6-digit code below.
                </div>
                <div className="aegis-secret-box" style={{ width: '100%' }}>
                  <code style={{ fontSize: 12, fontFamily: 'monospace', fontWeight: 700, wordBreak: 'break-all' }}>
                    {mfaChallenge.setupSecret}
                  </code>
                  <button
                    type="button"
                    onClick={() => {
                      navigator.clipboard?.writeText(mfaChallenge.setupSecret || '');
                      setCopiedSecret(true);
                      setTimeout(() => setCopiedSecret(false), 1500);
                    }}
                    className="aegis-btn-text"
                    style={{ fontSize: 12 }}
                  >
                    <Copy size={14} />
                    <span>{copiedSecret ? 'Copied' : 'Copy'}</span>
                  </button>
                </div>
              </div>
            )}

            <div>
              <label className="aegis-auth-label">
                {mfaMethod === 'sms'
                  ? `SMS Verification Code (${smsMaskedPhone})`
                  : 'Authenticator App Code (6 digits)'}
              </label>
              <div className="aegis-auth-input-wrap">
                <span className="aegis-auth-input-icon"><KeyRound size={16} /></span>
                <input
                  type="text"
                  inputMode="numeric"
                  maxLength={6}
                  placeholder="123456"
                  value={mfaCode}
                  onChange={(e) => setMfaCode(e.target.value.replace(/\D/g, '').slice(0, 6))}
                  data-testid="staff-mfa-code"
                  className="aegis-auth-input aegis-auth-input--with-icon"
                  style={{ fontFamily: 'monospace', letterSpacing: 4 }}
                  required
                />
              </div>
            </div>

            <button
              type="submit"
              disabled={loading || mfaCode.length !== 6}
              data-testid="staff-mfa-submit"
              className="aegis-btn-primary"
            >
              {loading && <Loader2 size={16} className="aegis-spin" />}
              <span>Verify & Sign In</span>
            </button>

            <div className="aegis-auth-staff-row">
              <button type="button" onClick={() => setView('login')} className="aegis-btn-text aegis-btn-text--muted">
                Back to password
              </button>
              {!mfaChallenge.mfaSetupRequired && mfaChallenge.mfaMethods?.includes('sms') && mfaMethod !== 'sms' && (
                <button type="button" onClick={handleRequestMfaSms} className="aegis-btn-text">
                  Send SMS code instead
                </button>
              )}
            </div>
          </form>
        )}

        {view === 'responder-pin' && (
          <form onSubmit={handleResponderPinSubmit} className="aegis-auth-form">
            <div>
              <label className="aegis-auth-label">Registered Responder Mobile</label>
              <div style={{ display: 'flex', gap: 8 }}>
                <input
                  type="tel"
                  placeholder="+91 98..."
                  value={respPhone}
                  onChange={(e) => setRespPhone(e.target.value)}
                  className="aegis-auth-input"
                  required
                />
                <button
                  type="button"
                  onClick={handleRequestResponderOtp}
                  disabled={loading}
                  className="aegis-btn-secondary"
                >
                  Send OTP
                </button>
              </div>
            </div>

            {respChallengeId && (
              <>
                <div>
                  <label className="aegis-auth-label">SMS OTP (6 digits)</label>
                  <input
                    type="text"
                    inputMode="numeric"
                    maxLength={6}
                    value={respOtp}
                    onChange={(e) => setRespOtp(e.target.value.replace(/\D/g, '').slice(0, 6))}
                    className="aegis-auth-input"
                    style={{ fontFamily: 'monospace' }}
                    required
                  />
                </div>
                <div>
                  <label className="aegis-auth-label">6-Digit Responder Quick PIN</label>
                  <input
                    type="password"
                    inputMode="numeric"
                    maxLength={6}
                    value={respPin}
                    onChange={(e) => setRespPin(e.target.value.replace(/\D/g, '').slice(0, 6))}
                    className="aegis-auth-input"
                    style={{ fontFamily: 'monospace' }}
                    required
                  />
                </div>
                <button type="submit" disabled={loading} className="aegis-btn-primary">
                  Sign In to Responder MDT
                </button>
              </>
            )}

            <button type="button" onClick={() => setView('login')} className="aegis-btn-text" style={{ justifyContent: 'center' }}>
              Back to Email + Password
            </button>
          </form>
        )}

        {view === 'forgot' && (
          <form onSubmit={handleForgotSubmit} className="aegis-auth-form">
            <p className="aegis-auth-subtitle" style={{ fontSize: 13 }}>
              Enter your staff email address. If active, we will send a single-use reset link valid for 15 minutes.
            </p>
            <input
              type="email"
              placeholder="name@aegis.local"
              value={forgotEmail}
              onChange={(e) => setForgotEmail(e.target.value)}
              className="aegis-auth-input"
              required
            />
            <button type="submit" disabled={loading} className="aegis-btn-primary">
              Send Reset Link
            </button>
            <button type="button" onClick={() => setView('login')} className="aegis-btn-text" style={{ justifyContent: 'center' }}>
              Back to Staff Sign In
            </button>
          </form>
        )}

        {view === 'reset' && (
          <form onSubmit={handleResetSubmit} className="aegis-auth-form">
            <p className="aegis-auth-subtitle" style={{ fontSize: 13 }}>
              Set a new strong staff password (10+ characters, upper, lower, digit, symbol). All active sessions will be revoked.
            </p>
            <input
              type="password"
              placeholder="New password"
              value={newPassword}
              onChange={(e) => setNewPassword(e.target.value)}
              className="aegis-auth-input"
              required
            />
            <input
              type="password"
              placeholder="Confirm new password"
              value={confirmPassword}
              onChange={(e) => setConfirmPassword(e.target.value)}
              className="aegis-auth-input"
              required
            />
            <button type="submit" disabled={loading} className="aegis-btn-primary">
              Update Password & Sign Out Other Sessions
            </button>
          </form>
        )}
      </div>
    </div>
  );
};
