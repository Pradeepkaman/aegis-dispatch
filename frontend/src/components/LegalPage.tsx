import React from 'react';
import { ArrowLeft, ShieldCheck, FileText } from 'lucide-react';

interface Props {
  kind: 'privacy' | 'terms';
  onBack: () => void;
}

export const LegalPage: React.FC<Props> = ({ kind, onBack }) => {
  return (
    <div className="aegis-auth-page">
      <div className="aegis-auth-card aegis-auth-card--wide" style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
        <button type="button" onClick={onBack} className="aegis-btn-text" style={{ alignSelf: 'flex-start' }}>
          <ArrowLeft size={15} />
          <span>Back</span>
        </button>

        <div className="aegis-auth-brand">
          <div className="aegis-auth-brand-icon" style={{ backgroundColor: 'var(--md-sys-color-primary-container)', color: 'var(--md-sys-color-primary)' }}>
            {kind === 'privacy' ? <ShieldCheck size={20} /> : <FileText size={20} />}
          </div>
          <h1 className="aegis-auth-h1" style={{ fontSize: 21, margin: 0 }}>
            {kind === 'privacy' ? 'Aegis Emergency Data Protection Notice' : 'Aegis Platform Terms of Use'}
          </h1>
        </div>

        {kind === 'privacy' ? (
          <div style={{ fontSize: 14, color: 'var(--md-sys-color-text-secondary)', lineHeight: 1.6, display: 'flex', flexDirection: 'column', gap: 12 }}>
            <p style={{ margin: 0 }}>
              Under the Digital Personal Data Protection Act, 2023, Aegis collects your verified contact number or email, optional blood group, medical conditions, allergies, emergency contacts, and real-time GPS location strictly for dispatching ambulance support and sharing clinical intake summaries during active emergency incidents.
            </p>
            <p style={{ margin: 0 }}>
              You may skip optional medical fields during sign-up and update or withdraw processing consent at any time in your account settings.
            </p>
          </div>
        ) : (
          <div style={{ fontSize: 14, color: 'var(--md-sys-color-text-secondary)', lineHeight: 1.6, display: 'flex', flexDirection: 'column', gap: 12 }}>
            <p style={{ margin: 0 }}>
              Aegis coordinates ambulance dispatch, responder routing, and hospital capacity visibility. Always call national emergency helpline 112 in immediate life-threatening emergencies.
            </p>
            <p style={{ margin: 0 }}>
              Staff portals (Dispatchers, Responders, Hospital Staff, Administrators) are invite-only and audited for accountability.
            </p>
          </div>
        )}
      </div>
    </div>
  );
};
