import React, { useEffect, useState } from 'react';
import { ActiveSessionInfo, CitizenProfile } from '../types';
import { useMode } from '../services/ModeProvider';
import { Dialog } from './common/Dialog';
import {
  ShieldCheck,
  Smartphone,
  Mail,
  Laptop,
  LogOut,
  CheckCircle2,
  AlertTriangle,
  Fingerprint,
  Loader2,
  Trash2,
} from 'lucide-react';

interface Props {
  open: boolean;
  onClose: () => void;
  profile: CitizenProfile;
  onProfileUpdated: (updated: CitizenProfile) => void;
  onLogoutAll: () => void;
}

export const CitizenSecurityModal: React.FC<Props> = ({
  open,
  onClose,
  profile,
  onProfileUpdated,
  onLogoutAll,
}) => {
  const { dataSource } = useMode();

  const [sessions, setSessions] = useState<ActiveSessionInfo[]>([]);
  const [loadingSessions, setLoadingSessions] = useState(false);

  const missingPhone = !profile.phoneE164;
  const missingEmail = !profile.email;
  const [linkChannel, setLinkChannel] = useState<'sms' | 'email'>(missingEmail ? 'email' : 'sms');
  const [linkValue, setLinkValue] = useState('');
  const [linkChallengeId, setLinkChallengeId] = useState('');
  const [linkOtp, setLinkOtp] = useState('');
  const [linkMsg, setLinkMsg] = useState<string | null>(null);
  const [linkErr, setLinkErr] = useState<string | null>(null);
  const [linkLoading, setLinkLoading] = useState(false);

  const [quickPin, setQuickPin] = useState('');
  const [hasQuickUnlock, setHasQuickUnlock] = useState(false);
  const [unlockStatus, setUnlockStatus] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setLinkChannel(missingEmail ? 'email' : 'sms');
    setLinkChallengeId('');
    setLinkOtp('');
    setLinkErr(null);
    setLinkMsg(null);
    loadSessions();
    try {
      setHasQuickUnlock(Boolean(localStorage.getItem('aegis.local.quick_unlock_pin_hash')));
    } catch {}
  }, [open, missingEmail]);

  const loadSessions = async () => {
    setLoadingSessions(true);
    try {
      const list = await dataSource.getSessions();
      setSessions(list);
    } catch {
      setSessions([]);
    } finally {
      setLoadingSessions(false);
    }
  };

  const handleRevokeSession = async (id: string) => {
    try {
      await dataSource.revokeSession(id);
      setSessions((prev) => prev.filter((s) => s.id !== id));
    } catch {}
  };

  const handleSendLinkOtp = async (e: React.FormEvent) => {
    e.preventDefault();
    setLinkErr(null);
    setLinkMsg(null);
    setLinkLoading(true);
    try {
      const identifier =
        linkChannel === 'sms' && !linkValue.startsWith('+')
          ? `+91${linkValue.replace(/[^0-9]/g, '')}`
          : linkValue.trim();
      const res = await dataSource.requestAddIdentifier(linkChannel, identifier);
      setLinkChallengeId(res.challengeId);
      setLinkMsg('Verification code sent. Enter the 6-digit OTP below.');
    } catch (err: any) {
      setLinkErr(err?.message || 'Unable to start verification.');
    } finally {
      setLinkLoading(false);
    }
  };

  const handleVerifyLinkOtp = async (e: React.FormEvent) => {
    e.preventDefault();
    setLinkErr(null);
    setLinkLoading(true);
    try {
      const res = await dataSource.verifyAddIdentifier(linkChallengeId, linkOtp.trim());
      onProfileUpdated(res.citizenProfile);
      setLinkChallengeId('');
      setLinkOtp('');
      setLinkValue('');
      setLinkMsg('Secondary contact verified and linked cleanly without duplicate accounts.');
    } catch (err: any) {
      setLinkErr(err?.message || 'Invalid verification code.');
    } finally {
      setLinkLoading(false);
    }
  };

  const handleEnableQuickPin = async () => {
    if (!/^\d{4,6}$/.test(quickPin.trim())) {
      setUnlockStatus('Enter a 4 to 6 digit PIN for device-local quick unlock.');
      return;
    }
    try {
      const enc = new TextEncoder().encode(`aegis_device_pin:${quickPin.trim()}`);
      const digest = await crypto.subtle.digest('SHA-256', enc);
      const hex = Array.from(new Uint8Array(digest))
        .map((b) => b.toString(16).padStart(2, '0'))
        .join('');
      localStorage.setItem('aegis.local.quick_unlock_pin_hash', hex);
      setHasQuickUnlock(true);
      setQuickPin('');
      setUnlockStatus('Device-local Quick Unlock PIN enabled.');
    } catch {
      setUnlockStatus('Unable to configure local PIN in this browser.');
    }
  };

  const handleDisableQuickUnlock = () => {
    try {
      localStorage.removeItem('aegis.local.quick_unlock_pin_hash');
      setHasQuickUnlock(false);
      setUnlockStatus('Device Quick Unlock removed.');
    } catch {}
  };

  const supportsWebAuthn =
    typeof window !== 'undefined' && typeof window.PublicKeyCredential !== 'undefined';

  return (
    <Dialog isOpen={open} onClose={onClose} title="Account Security & Active Devices">
      <div style={{ display: 'flex', flexDirection: 'column', gap: 18, fontSize: 13 }}>
        {/* Section 1: Verified Contacts & Account Linking */}
        <div style={{ padding: 14, borderRadius: 16, backgroundColor: 'var(--md-sys-color-surface-container)', border: '1px solid var(--md-sys-color-outline)', display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ fontSize: 12, fontWeight: 700, color: 'var(--md-sys-color-text-secondary)', display: 'flex', alignItems: 'center', gap: 6 }}>
            <ShieldCheck size={15} style={{ color: 'var(--md-sys-color-primary)' }} />
            <span>Verified Contact Channels (No Duplicate Accounts)</span>
          </div>

          <div className="aegis-form-grid-2">
            <div className="aegis-secret-box">
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12 }}>
                <Smartphone size={14} style={{ color: 'var(--md-sys-color-primary)' }} />
                {profile.phoneE164 || profile.phone || 'No mobile linked'}
              </span>
              {profile.phoneVerified && <CheckCircle2 size={15} style={{ color: 'var(--md-sys-color-success)' }} />}
            </div>
            <div className="aegis-secret-box">
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12, overflow: 'hidden', textOverflow: 'ellipsis' }}>
                <Mail size={14} style={{ color: 'var(--md-sys-color-primary)' }} />
                {profile.email || 'No email linked'}
              </span>
              {profile.emailVerified && <CheckCircle2 size={15} style={{ color: 'var(--md-sys-color-success)' }} />}
            </div>
          </div>

          {linkMsg && (
            <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--success" style={{ margin: 0 }}>
              <span>{linkMsg}</span>
            </div>
          )}

          {(missingPhone || missingEmail) && (
            <div style={{ paddingTop: 10, borderTop: '1px solid var(--md-sys-color-outline-variant)', display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 12 }}>
                <strong>Link & verify {linkChannel === 'email' ? 'Email Address' : 'Mobile Number'}</strong>
                {missingPhone && missingEmail && (
                  <button
                    type="button"
                    onClick={() => setLinkChannel(linkChannel === 'email' ? 'sms' : 'email')}
                    className="aegis-btn-text"
                    style={{ fontSize: 12 }}
                  >
                    Switch to {linkChannel === 'email' ? 'Phone' : 'Email'}
                  </button>
                )}
              </div>

              {linkErr && (
                <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error" style={{ margin: 0 }}>
                  <AlertTriangle size={14} />
                  <span>{linkErr}</span>
                </div>
              )}

              {!linkChallengeId ? (
                <form onSubmit={handleSendLinkOtp} style={{ display: 'flex', gap: 8 }}>
                  <input
                    type={linkChannel === 'email' ? 'email' : 'tel'}
                    placeholder={linkChannel === 'email' ? 'name@example.com' : '+91 9876543210'}
                    value={linkValue}
                    onChange={(e) => setLinkValue(e.target.value)}
                    className="aegis-auth-input"
                    style={{ height: 38, fontSize: 13 }}
                    required
                  />
                  <button type="submit" disabled={linkLoading} className="aegis-btn-primary" style={{ width: 'auto', height: 38, padding: '0 14px', fontSize: 12 }}>
                    Send OTP
                  </button>
                </form>
              ) : (
                <form onSubmit={handleVerifyLinkOtp} style={{ display: 'flex', gap: 8 }}>
                  <input
                    type="text"
                    inputMode="numeric"
                    maxLength={6}
                    placeholder="6-digit code"
                    value={linkOtp}
                    onChange={(e) => setLinkOtp(e.target.value.replace(/\D/g, '').slice(0, 6))}
                    className="aegis-auth-input"
                    style={{ height: 38, fontFamily: 'monospace' }}
                    required
                  />
                  <button type="submit" disabled={linkLoading} className="aegis-btn-primary" style={{ width: 'auto', height: 38, padding: '0 14px', fontSize: 12 }}>
                    Verify & Link
                  </button>
                </form>
              )}
            </div>
          )}
        </div>

        {/* Section 2: Quick Unlock */}
        <div style={{ padding: 14, borderRadius: 16, backgroundColor: 'var(--md-sys-color-surface-container)', border: '1px solid var(--md-sys-color-outline)', display: 'flex', flexDirection: 'column', gap: 8 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span style={{ fontSize: 12, fontWeight: 700, color: 'var(--md-sys-color-text-secondary)', display: 'flex', alignItems: 'center', gap: 6 }}>
              <Fingerprint size={15} style={{ color: 'var(--md-sys-color-primary)' }} />
              Device Quick Unlock {supportsWebAuthn ? '(Biometric / App PIN)' : '(App PIN)'}
            </span>
            {hasQuickUnlock && (
              <button type="button" onClick={handleDisableQuickUnlock} className="aegis-btn-text" style={{ color: 'var(--md-sys-color-error)', fontSize: 12 }}>
                Disable
              </button>
            )}
          </div>
          {unlockStatus && <div style={{ fontSize: 12, color: 'var(--md-sys-color-primary)', fontWeight: 500 }}>{unlockStatus}</div>}
          {!hasQuickUnlock ? (
            <div style={{ display: 'flex', gap: 8 }}>
              <input
                type="password"
                inputMode="numeric"
                maxLength={6}
                placeholder="Set 4-6 digit app PIN"
                value={quickPin}
                onChange={(e) => setQuickPin(e.target.value.replace(/\D/g, '').slice(0, 6))}
                className="aegis-auth-input"
                style={{ height: 38, fontFamily: 'monospace' }}
              />
              <button type="button" onClick={handleEnableQuickPin} className="aegis-btn-secondary" style={{ height: 38, fontSize: 12 }}>
                Enable App PIN
              </button>
            </div>
          ) : (
            <div style={{ fontSize: 12, color: 'var(--md-sys-color-success)', fontWeight: 500 }}>
              Quick App PIN active on this device. Your trusted session stays active for 30 days.
            </div>
          )}
        </div>

        {/* Section 3: Active Sessions */}
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span style={{ fontSize: 12, fontWeight: 700, color: 'var(--md-sys-color-text-secondary)', display: 'flex', alignItems: 'center', gap: 6 }}>
              <Laptop size={15} style={{ color: 'var(--md-sys-color-primary)' }} />
              Active Signed-In Devices ({sessions.length})
            </span>
            <button
              type="button"
              onClick={onLogoutAll}
              data-testid="logout-all-devices-btn"
              className="aegis-btn-text"
              style={{ color: 'var(--md-sys-color-error)', fontSize: 12 }}
            >
              <LogOut size={14} />
              <span>Log out all devices</span>
            </button>
          </div>

          {loadingSessions ? (
            <div style={{ display: 'flex', justifyContent: 'center', padding: 16 }}>
              <Loader2 size={20} className="aegis-spin" style={{ color: 'var(--md-sys-color-primary)' }} />
            </div>
          ) : sessions.length === 0 ? (
            <div style={{ fontSize: 12, color: 'var(--md-sys-color-text-muted)' }}>No session metadata available.</div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8, maxHeight: 190, overflowY: 'auto' }}>
              {sessions.map((s) => (
                <div key={s.id} className="aegis-secret-box">
                  <div style={{ minWidth: 0 }}>
                    <div style={{ fontWeight: 600, fontSize: 12, display: 'flex', alignItems: 'center', gap: 8 }}>
                      <span>{s.deviceInfo || 'Trusted Browser'}</span>
                      {s.current && <span className="aegis-pill-badge">This device</span>}
                    </div>
                    <div style={{ fontSize: 11, color: 'var(--md-sys-color-text-muted)', marginTop: 2 }}>
                      IP: {s.ip} • Active: {new Date(s.lastActiveAt).toLocaleString()}
                    </div>
                  </div>
                  {!s.current && (
                    <button
                      type="button"
                      onClick={() => handleRevokeSession(s.id)}
                      className="aegis-btn-text"
                      style={{ color: 'var(--md-sys-color-error)' }}
                      title="Sign out this device"
                    >
                      <Trash2 size={15} />
                    </button>
                  )}
                </div>
              ))}
            </div>
          )}
        </div>
      </div>
    </Dialog>
  );
};
