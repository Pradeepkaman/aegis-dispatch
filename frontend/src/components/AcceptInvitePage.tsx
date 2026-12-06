import React, { useEffect, useState } from 'react';
import { AuthSession } from '../types';
import { useMode } from '../services/ModeProvider';
import {
  ShieldCheck,
  UserPlus,
  KeyRound,
  AlertTriangle,
  Loader2,
  Copy,
  Check,
} from 'lucide-react';

interface Props {
  onLogin: (session: AuthSession) => void;
  onNavigate: (path: string) => void;
}

export const AcceptInvitePage: React.FC<Props> = ({ onLogin, onNavigate }) => {
  const { dataSource } = useMode();

  const [token, setToken] = useState('');
  const [inviteInfo, setInviteInfo] = useState<{
    email: string;
    role: string;
    orgId?: string;
    expiresAt: string;
    setupSecret: string;
    otpauthUri: string;
    setupToken: string;
  } | null>(null);

  const [fullName, setFullName] = useState('');
  const [phone, setPhone] = useState('');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [pin, setPin] = useState('');
  const [totpCode, setTotpCode] = useState('');

  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    const t = typeof window !== 'undefined' ? new URLSearchParams(window.location.search).get('token') || '' : '';
    setToken(t);
    if (!t) {
      setErrorMsg('Missing invitation token.');
      setLoading(false);
      return;
    }
    dataSource
      .getInviteInfo(t)
      .then((info) => {
        setInviteInfo(info);
        setLoading(false);
      })
      .catch((err: any) => {
        setErrorMsg(err?.message || 'Invitation link is invalid or expired.');
        setLoading(false);
      });
  }, []);

  const hasMinLen = password.length >= 10;
  const hasUpper = /[A-Z]/.test(password);
  const hasLower = /[a-z]/.test(password);
  const hasDigit = /\d/.test(password);
  const hasSymbol = /[^A-Za-z0-9]/.test(password);
  const passwordValid = hasMinLen && hasUpper && hasLower && hasDigit && hasSymbol;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!inviteInfo) return;
    setErrorMsg(null);
    if (!passwordValid) {
      setErrorMsg('Please meet all password strength requirements.');
      return;
    }
    if (password !== confirmPassword) {
      setErrorMsg('Passwords do not match.');
      return;
    }
    if (totpCode.trim().length !== 6) {
      setErrorMsg('Please enter the 6-digit code from your authenticator app.');
      return;
    }

    setSubmitting(true);
    try {
      const session = await dataSource.acceptInvite({
        token,
        fullName: fullName.trim(),
        password,
        phone: phone.trim() || undefined,
        pin: pin.trim() || undefined,
        setupToken: inviteInfo.setupToken,
        totpCode: totpCode.trim(),
      });
      onLogin(session);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Unable to activate invitation.');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="aegis-auth-page">
      <div className="aegis-auth-card aegis-auth-card--wide">
        <div className="aegis-auth-brand" style={{ marginBottom: 18 }}>
          <div className="aegis-auth-brand-icon">
            <UserPlus size={20} />
          </div>
          <div>
            <h1 className="aegis-auth-h1" style={{ fontSize: 21 }}>Activate Aegis Staff Account</h1>
            <p className="aegis-auth-subtitle" style={{ fontSize: 12 }}>
              Set a strong password and enroll 2FA before accessing operations.
            </p>
          </div>
        </div>

        {loading ? (
          <div style={{ padding: '40px 0', display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 10, fontSize: 13, color: 'var(--md-sys-color-text-secondary)' }}>
            <Loader2 size={24} className="aegis-spin" style={{ color: 'var(--md-sys-color-primary)' }} />
            <span>Verifying invitation token...</span>
          </div>
        ) : !inviteInfo ? (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
              <AlertTriangle size={18} style={{ flexShrink: 0 }} />
              <span>{errorMsg}</span>
            </div>
            <button type="button" onClick={() => onNavigate('/staff/login')} className="aegis-btn-primary">
              Go to Staff Sign In
            </button>
          </div>
        ) : (
          <form onSubmit={handleSubmit} className="aegis-auth-form">
            <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--info" style={{ flexDirection: 'column', gap: 4 }}>
              <div>
                <span>Invited Email:</span> <strong>{inviteInfo.email}</strong>
              </div>
              <div style={{ display: 'flex', gap: 16, flexWrap: 'wrap', fontSize: 12 }}>
                <span>Assigned Role: <strong>{inviteInfo.role}</strong></span>
                {inviteInfo.orgId && <span>Organization: <strong>{inviteInfo.orgId}</strong></span>}
              </div>
            </div>

            {errorMsg && (
              <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
                <span>{errorMsg}</span>
              </div>
            )}

            <div className="aegis-form-grid-2">
              <div>
                <label className="aegis-auth-label">Full Name *</label>
                <input
                  type="text"
                  value={fullName}
                  onChange={(e) => setFullName(e.target.value)}
                  data-testid="invite-fullname"
                  className="aegis-auth-input"
                  required
                />
              </div>
              <div>
                <label className="aegis-auth-label">Mobile Phone (for SMS MFA fallback)</label>
                <input
                  type="tel"
                  placeholder="+91 98..."
                  value={phone}
                  onChange={(e) => setPhone(e.target.value)}
                  data-testid="invite-phone"
                  className="aegis-auth-input"
                />
              </div>
            </div>

            <div className="aegis-form-grid-2">
              <div>
                <label className="aegis-auth-label">Password *</label>
                <input
                  type="password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  data-testid="invite-password"
                  className="aegis-auth-input"
                  required
                />
              </div>
              <div>
                <label className="aegis-auth-label">Confirm Password *</label>
                <input
                  type="password"
                  value={confirmPassword}
                  onChange={(e) => setConfirmPassword(e.target.value)}
                  data-testid="invite-confirm-password"
                  className="aegis-auth-input"
                  required
                />
              </div>
            </div>

            <div className="aegis-form-grid-2" style={{ fontSize: 12, color: 'var(--md-sys-color-text-secondary)' }}>
              <span style={{ color: hasMinLen ? 'var(--md-sys-color-success)' : undefined, fontWeight: hasMinLen ? 600 : 400 }}>• 10+ characters</span>
              <span style={{ color: hasUpper && hasLower ? 'var(--md-sys-color-success)' : undefined, fontWeight: hasUpper && hasLower ? 600 : 400 }}>• Upper & lowercase</span>
              <span style={{ color: hasDigit ? 'var(--md-sys-color-success)' : undefined, fontWeight: hasDigit ? 600 : 400 }}>• At least 1 number</span>
              <span style={{ color: hasSymbol ? 'var(--md-sys-color-success)' : undefined, fontWeight: hasSymbol ? 600 : 400 }}>• At least 1 symbol</span>
            </div>

            {inviteInfo.role === 'RESPONDER' && (
              <div>
                <label className="aegis-auth-label">6-Digit Mobile Quick PIN (Optional for rapid MDT login)</label>
                <input
                  type="password"
                  inputMode="numeric"
                  maxLength={6}
                  placeholder="6 digits"
                  value={pin}
                  onChange={(e) => setPin(e.target.value.replace(/\D/g, '').slice(0, 6))}
                  className="aegis-auth-input"
                  style={{ fontFamily: 'monospace' }}
                />
              </div>
            )}

            <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--info" style={{ flexDirection: 'column', gap: 10 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 700 }}>
                <ShieldCheck size={16} />
                <span>Mandatory TOTP Authenticator Enrollment</span>
              </div>
              <div style={{ fontSize: 12 }}>
                Add this key to your authenticator app (Google Authenticator / Authy), then enter the current 6-digit code.
              </div>
              <div className="aegis-secret-box" style={{ width: '100%' }}>
                <code style={{ fontSize: 12, fontFamily: 'monospace', fontWeight: 700, wordBreak: 'break-all' }} data-testid="invite-totp-secret">
                  {inviteInfo.setupSecret}
                </code>
                <button
                  type="button"
                  onClick={() => {
                    navigator.clipboard?.writeText(inviteInfo.setupSecret);
                    setCopied(true);
                    setTimeout(() => setCopied(false), 1500);
                  }}
                  className="aegis-btn-text"
                  style={{ fontSize: 12 }}
                >
                  {copied ? <Check size={14} /> : <Copy size={14} />}
                  <span>{copied ? 'Copied' : 'Copy'}</span>
                </button>
              </div>
              <div style={{ width: '100%' }}>
                <label className="aegis-auth-label">Authenticator 6-Digit Code *</label>
                <div className="aegis-auth-input-wrap">
                  <span className="aegis-auth-input-icon"><KeyRound size={16} /></span>
                  <input
                    type="text"
                    inputMode="numeric"
                    maxLength={6}
                    placeholder="123456"
                    value={totpCode}
                    onChange={(e) => setTotpCode(e.target.value.replace(/\D/g, '').slice(0, 6))}
                    data-testid="invite-totp-code"
                    className="aegis-auth-input aegis-auth-input--with-icon"
                    style={{ fontFamily: 'monospace', letterSpacing: 4 }}
                    required
                  />
                </div>
              </div>
            </div>

            <button
              type="submit"
              disabled={submitting}
              data-testid="invite-activate-btn"
              className="aegis-btn-primary"
            >
              {submitting && <Loader2 size={16} className="aegis-spin" />}
              <span>Activate Account & Sign In</span>
            </button>
          </form>
        )}
      </div>
    </div>
  );
};
