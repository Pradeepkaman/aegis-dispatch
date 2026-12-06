import React, { useState } from 'react';
import { AuthSession } from '../types';
import { useMode } from '../services/ModeProvider';
import { StaffLoginMfaChallenge } from '../services/DataSource';
import { ShieldAlert, Lock, Mail, KeyRound, Loader2, AlertTriangle, Copy, ArrowLeft } from 'lucide-react';

interface Props {
  onLogin: (session: AuthSession) => void;
  onNavigate: (path: string) => void;
}

export const AdminLoginPage: React.FC<Props> = ({ onLogin, onNavigate }) => {
  const { dataSource } = useMode();

  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [mfaChallenge, setMfaChallenge] = useState<StaffLoginMfaChallenge | null>(null);
  const [totpCode, setTotpCode] = useState('');
  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [copiedSecret, setCopiedSecret] = useState(false);

  const handlePasswordSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg(null);
    setLoading(true);
    try {
      const res = await dataSource.adminLogin(email.trim(), password);
      setMfaChallenge(res);
      setTotpCode('');
    } catch (err: any) {
      setErrorMsg(err?.message || 'Invalid credentials.');
    } finally {
      setLoading(false);
    }
  };

  const handleTotpSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!mfaChallenge) return;
    setErrorMsg(null);
    setLoading(true);
    try {
      const session = await dataSource.verifyStaffMfa({
        mfaToken: mfaChallenge.mfaToken,
        code: totpCode.trim(),
        method: 'totp',
        adminPortal: true,
      });
      onLogin(session);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Invalid authenticator code.');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="aegis-auth-page">
      <div className="aegis-auth-topbar">
        <button type="button" onClick={() => onNavigate('/')} className="aegis-btn-text">
          <ArrowLeft size={16} />
          <span>Return to Citizen Portal</span>
        </button>
        <span className="aegis-pill-badge aegis-pill-badge--danger">Mandatory TOTP Gate</span>
      </div>

      <div className="aegis-auth-card">
        <div className="aegis-auth-brand" style={{ marginBottom: 18 }}>
          <div className="aegis-auth-brand-icon aegis-auth-brand-icon--danger">
            <ShieldAlert size={20} />
          </div>
          <div>
            <h1 className="aegis-auth-h1" style={{ fontSize: 21 }}>System Administrator Console</h1>
            <p className="aegis-auth-subtitle" style={{ fontSize: 12 }}>
              Every session, invite, and role action is audit-logged.
            </p>
          </div>
        </div>

        {errorMsg && (
          <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
            <AlertTriangle size={17} style={{ flexShrink: 0, marginTop: 2 }} />
            <span>{errorMsg}</span>
          </div>
        )}

        {!mfaChallenge ? (
          <form onSubmit={handlePasswordSubmit} className="aegis-auth-form">
            <div>
              <label className="aegis-auth-label">Admin Email or Username</label>
              <div className="aegis-auth-input-wrap">
                <span className="aegis-auth-input-icon"><Mail size={16} /></span>
                <input
                  type="text"
                  autoComplete="username"
                  placeholder="admin@aegis.local"
                  value={email}
                  onChange={(e) => setEmail(e.target.value)}
                  data-testid="admin-email-input"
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
                  placeholder="Administrator password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  data-testid="admin-password-input"
                  className="aegis-auth-input aegis-auth-input--with-icon"
                  required
                />
              </div>
            </div>

            <button
              type="submit"
              disabled={loading}
              data-testid="admin-login-submit"
              className="aegis-btn-primary"
            >
              {loading && <Loader2 size={16} className="aegis-spin" />}
              <span>Verify Password</span>
            </button>
          </form>
        ) : (
          <form onSubmit={handleTotpSubmit} className="aegis-auth-form">
            {mfaChallenge.mfaSetupRequired && mfaChallenge.setupSecret && (
              <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--info" style={{ flexDirection: 'column', gap: 8 }}>
                <div style={{ fontWeight: 700 }}>Mandatory Administrator TOTP Enrollment</div>
                <div style={{ fontSize: 12 }}>
                  Scan or copy this Base32 key into your authenticator app before entering the 6-digit code.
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
              <label className="aegis-auth-label">Mandatory TOTP Authenticator Code</label>
              <div className="aegis-auth-input-wrap">
                <span className="aegis-auth-input-icon"><KeyRound size={16} /></span>
                <input
                  type="text"
                  inputMode="numeric"
                  maxLength={6}
                  placeholder="6-digit code"
                  value={totpCode}
                  onChange={(e) => setTotpCode(e.target.value.replace(/\D/g, '').slice(0, 6))}
                  data-testid="admin-totp-input"
                  className="aegis-auth-input aegis-auth-input--with-icon"
                  style={{ fontFamily: 'monospace', letterSpacing: 4 }}
                  required
                />
              </div>
            </div>

            <button
              type="submit"
              disabled={loading || totpCode.length !== 6}
              data-testid="admin-totp-submit"
              className="aegis-btn-primary aegis-btn-primary--danger"
            >
              {loading && <Loader2 size={16} className="aegis-spin" />}
              <span>Authenticate to Admin Console</span>
            </button>
          </form>
        )}
      </div>
    </div>
  );
};
