import React, { useState } from 'react';
import { CitizenProfile } from '../types';
import { useMode } from '../services/ModeProvider';
import { HeartPulse, Plus, Trash2, ShieldCheck, Loader2, AlertTriangle } from 'lucide-react';

interface Props {
  initialProfile?: CitizenProfile;
  onComplete: (profile: CitizenProfile) => void;
}

const BLOOD_GROUPS = ['', 'O+', 'O-', 'A+', 'A-', 'B+', 'B-', 'AB+', 'AB-'];

export const CitizenOnboarding: React.FC<Props> = ({ initialProfile, onComplete }) => {
  const { dataSource } = useMode();

  const [fullName, setFullName] = useState(
    initialProfile?.name && initialProfile.name !== 'Citizen' ? initialProfile.name : ''
  );
  const [dateOfBirth, setDateOfBirth] = useState(initialProfile?.dateOfBirth || '');
  const [bloodGroup, setBloodGroup] = useState(initialProfile?.bloodGroup || '');
  const [conditionsInput, setConditionsInput] = useState((initialProfile?.diseases || []).join(', '));
  const [allergiesInput, setAllergiesInput] = useState((initialProfile?.allergies || []).join(', '));
  const [contacts, setContacts] = useState<Array<{ name: string; relationship: string; phoneE164: string }>>(
    initialProfile?.emergencyContacts && initialProfile.emergencyContacts.length > 0
      ? initialProfile.emergencyContacts.map((c) => ({
          name: c.name,
          relationship: c.relationship || '',
          phoneE164: c.phoneE164,
        }))
      : [{ name: '', relationship: '', phoneE164: '' }]
  );
  const [consentAccepted, setConsentAccepted] = useState(Boolean(initialProfile?.dpdpConsentAt));
  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const addContactRow = () => {
    if (contacts.length >= 3) return;
    setContacts([...contacts, { name: '', relationship: '', phoneE164: '' }]);
  };

  const removeContactRow = (idx: number) => {
    setContacts(contacts.filter((_, i) => i !== idx));
  };

  const handleSave = async (skipOptional: boolean) => {
    setErrorMsg(null);
    if (fullName.trim().length < 2) {
      setErrorMsg('Please enter your full name.');
      return;
    }
    if (!consentAccepted) {
      setErrorMsg('Please provide consent to process medical data and emergency GPS location.');
      return;
    }

    setLoading(true);
    try {
      const cleanContacts = skipOptional
        ? []
        : contacts
            .filter((c) => c.name.trim() && c.phoneE164.trim())
            .map((c) => ({
              name: c.name.trim(),
              relationship: c.relationship.trim(),
              phoneE164: c.phoneE164.trim(),
            }));

      const res = await dataSource.updateCitizenOnboardingProfile({
        fullName: fullName.trim(),
        dateOfBirth: skipOptional ? undefined : dateOfBirth.trim() || undefined,
        bloodGroup: skipOptional ? undefined : bloodGroup || undefined,
        conditions: skipOptional
          ? []
          : conditionsInput
              .split(',')
              .map((s) => s.trim())
              .filter(Boolean),
        allergies: skipOptional
          ? []
          : allergiesInput
              .split(',')
              .map((s) => s.trim())
              .filter(Boolean),
        emergencyContacts: cleanContacts,
        consentAccepted: true,
      });

      onComplete(res.citizenProfile);
    } catch (err: any) {
      setErrorMsg(err?.message || 'Unable to save profile details.');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="aegis-auth-page">
      <div className="aegis-auth-card aegis-auth-card--wide">
        <div className="aegis-auth-brand" style={{ marginBottom: 18 }}>
          <div className="aegis-auth-brand-icon" style={{ backgroundColor: 'var(--md-sys-color-primary-container)', color: 'var(--md-sys-color-primary)' }}>
            <HeartPulse size={24} />
          </div>
          <div>
            <h1 className="aegis-auth-h1" style={{ fontSize: 21 }}>Complete your emergency profile</h1>
            <p className="aegis-auth-subtitle" style={{ fontSize: 13 }}>
              First-time setup. Shared only with paramedics & receiving hospitals when you trigger SOS.
            </p>
          </div>
        </div>

        {errorMsg && (
          <div className="aegis-auth-alert aegis-auth-alert--inline aegis-auth-alert--error">
            <AlertTriangle size={17} style={{ flexShrink: 0, marginTop: 2 }} />
            <span>{errorMsg}</span>
          </div>
        )}

        <div className="aegis-auth-form" style={{ marginTop: 12 }}>
          <div>
            <label className="aegis-auth-label">Full Name *</label>
            <input
              type="text"
              placeholder="e.g., Priya Sharma"
              value={fullName}
              onChange={(e) => setFullName(e.target.value)}
              data-testid="onboarding-fullname"
              className="aegis-auth-input"
            />
          </div>

          <div className="aegis-form-grid-2">
            <div>
              <label className="aegis-auth-label">Date of Birth (Optional)</label>
              <input
                type="date"
                value={dateOfBirth}
                onChange={(e) => setDateOfBirth(e.target.value)}
                data-testid="onboarding-dob"
                className="aegis-auth-input"
              />
            </div>

            <div>
              <label className="aegis-auth-label">Blood Group (Optional)</label>
              <select
                value={bloodGroup}
                onChange={(e) => setBloodGroup(e.target.value)}
                data-testid="onboarding-bloodgroup"
                className="aegis-auth-input"
              >
                {BLOOD_GROUPS.map((bg) => (
                  <option key={bg} value={bg}>
                    {bg || 'Select later'}
                  </option>
                ))}
              </select>
            </div>
          </div>

          <div className="aegis-form-grid-2">
            <div>
              <label className="aegis-auth-label">Medical Conditions (Optional)</label>
              <input
                type="text"
                placeholder="Asthma, Diabetes"
                value={conditionsInput}
                onChange={(e) => setConditionsInput(e.target.value)}
                className="aegis-auth-input"
              />
            </div>
            <div>
              <label className="aegis-auth-label">Allergies (Optional)</label>
              <input
                type="text"
                placeholder="Penicillin, Peanuts"
                value={allergiesInput}
                onChange={(e) => setAllergiesInput(e.target.value)}
                className="aegis-auth-input"
              />
            </div>
          </div>

          <div>
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 6 }}>
              <label className="aegis-auth-label" style={{ marginBottom: 0 }}>Emergency Contacts (up to 3, Optional)</label>
              {contacts.length < 3 && (
                <button type="button" onClick={addContactRow} className="aegis-btn-text" style={{ fontSize: 12 }}>
                  <Plus size={14} /> Add Contact
                </button>
              )}
            </div>
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {contacts.map((c, idx) => (
                <div key={idx} style={{ display: 'grid', gridTemplateColumns: '2fr 1.5fr 2fr auto', gap: 8, alignItems: 'center' }}>
                  <input
                    type="text"
                    placeholder="Contact Name"
                    value={c.name}
                    onChange={(e) => {
                      const next = [...contacts];
                      next[idx].name = e.target.value;
                      setContacts(next);
                    }}
                    className="aegis-auth-input"
                    style={{ height: 40 }}
                  />
                  <input
                    type="text"
                    placeholder="Relation"
                    value={c.relationship}
                    onChange={(e) => {
                      const next = [...contacts];
                      next[idx].relationship = e.target.value;
                      setContacts(next);
                    }}
                    className="aegis-auth-input"
                    style={{ height: 40 }}
                  />
                  <input
                    type="tel"
                    placeholder="+91 98..."
                    value={c.phoneE164}
                    onChange={(e) => {
                      const next = [...contacts];
                      next[idx].phoneE164 = e.target.value;
                      setContacts(next);
                    }}
                    className="aegis-auth-input"
                    style={{ height: 40 }}
                  />
                  {contacts.length > 1 && (
                    <button
                      type="button"
                      onClick={() => removeContactRow(idx)}
                      className="aegis-btn-text"
                      style={{ color: 'var(--md-sys-color-error)' }}
                    >
                      <Trash2 size={15} />
                    </button>
                  )}
                </div>
              ))}
            </div>
          </div>

          <label
            style={{
              display: 'flex',
              alignItems: 'flex-start',
              gap: 10,
              padding: 14,
              borderRadius: 16,
              backgroundColor: 'var(--md-sys-color-surface-container)',
              border: '1px solid var(--md-sys-color-outline)',
              cursor: 'pointer',
              fontSize: 12,
              lineHeight: 1.5,
            }}
          >
            <input
              type="checkbox"
              checked={consentAccepted}
              onChange={(e) => setConsentAccepted(e.target.checked)}
              data-testid="onboarding-consent"
              style={{ marginTop: 3, width: 16, height: 16, accentColor: 'var(--md-sys-color-primary)' }}
            />
            <span>
              <strong style={{ color: 'var(--md-sys-color-primary)', display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                <ShieldCheck size={14} /> Explicit Data Consent (Digital Personal Data Protection Act, 2023):
              </strong>{' '}
              I authorize Aegis to store my medical summary and share my GPS coordinates and health profile solely with assigned emergency dispatchers, paramedics, and receiving hospital teams during active SOS incidents. Consent can be updated or withdrawn anytime from settings.
            </span>
          </label>

          <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap', paddingTop: 4 }}>
            <button
              type="button"
              disabled={loading}
              onClick={() => handleSave(false)}
              data-testid="onboarding-save-btn"
              className="aegis-btn-primary"
              style={{ flex: 1 }}
            >
              {loading && <Loader2 size={16} className="aegis-spin" />}
              <span>Save & Enter Citizen Portal</span>
            </button>

            <button
              type="button"
              disabled={loading}
              onClick={() => handleSave(true)}
              data-testid="onboarding-skip-btn"
              className="aegis-btn-secondary"
            >
              Skip for now
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
