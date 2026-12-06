-- AEGIS DISPATCH DDL Schema (Persistent)
CREATE TABLE IF NOT EXISTS hospitals (
 id UUID PRIMARY KEY, name VARCHAR(160) NOT NULL, phone VARCHAR(40), designated_ed_phone VARCHAR(40), address VARCHAR(300) NOT NULL,
 latitude DOUBLE PRECISION NOT NULL, longitude DOUBLE PRECISION NOT NULL,
 status VARCHAR(30) NOT NULL, emergency_department BOOLEAN NOT NULL DEFAULT TRUE,
 icu_available BOOLEAN NOT NULL DEFAULT FALSE, cardiac_services BOOLEAN NOT NULL DEFAULT FALSE,
 pediatric_services BOOLEAN NOT NULL DEFAULT FALSE, maternity_services BOOLEAN NOT NULL DEFAULT FALSE,
 total_beds INT NOT NULL DEFAULT 120, available_beds INT NOT NULL DEFAULT 34,
 icu_beds_total INT NOT NULL DEFAULT 20, icu_beds_available INT NOT NULL DEFAULT 5,
 trauma_bays_total INT NOT NULL DEFAULT 8, trauma_bays_available INT NOT NULL DEFAULT 3,
 cath_lab_operational BOOLEAN NOT NULL DEFAULT TRUE,
 demo_data BOOLEAN NOT NULL DEFAULT TRUE, created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

ALTER TABLE hospitals ADD COLUMN IF NOT EXISTS designated_ed_phone VARCHAR(40);
UPDATE hospitals SET designated_ed_phone = '+918022220001' WHERE id = '10000000-0000-0000-0000-000000000001' AND (designated_ed_phone IS NULL OR designated_ed_phone = '');
UPDATE hospitals SET designated_ed_phone = '+918022220002' WHERE id = '10000000-0000-0000-0000-000000000002' AND (designated_ed_phone IS NULL OR designated_ed_phone = '');
UPDATE hospitals SET designated_ed_phone = '+918022220003' WHERE id = '10000000-0000-0000-0000-000000000003' AND (designated_ed_phone IS NULL OR designated_ed_phone = '');

CREATE TABLE IF NOT EXISTS hospital_capabilities (
 hospital_id UUID NOT NULL REFERENCES hospitals(id) ON DELETE CASCADE,
 capability VARCHAR(60) NOT NULL,
 PRIMARY KEY(hospital_id, capability)
);

CREATE TABLE IF NOT EXISTS ambulances (
 id UUID PRIMARY KEY, registration_number VARCHAR(40) UNIQUE NOT NULL, type VARCHAR(40) NOT NULL,
 status VARCHAR(40) NOT NULL, driver_name VARCHAR(120), emt_name VARCHAR(120),
 latitude DOUBLE PRECISION NOT NULL, longitude DOUBLE PRECISION NOT NULL, speed DOUBLE PRECISION NOT NULL DEFAULT 0,
 heading DOUBLE PRECISION NOT NULL DEFAULT 0, last_location_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS ambulance_capabilities (
 ambulance_id UUID NOT NULL REFERENCES ambulances(id) ON DELETE CASCADE,
 capability VARCHAR(60) NOT NULL,
 PRIMARY KEY(ambulance_id, capability)
);

CREATE TABLE IF NOT EXISTS emergencies (
 id UUID PRIMARY KEY, caller_name VARCHAR(120) NOT NULL, phone VARCHAR(40) NOT NULL, type VARCHAR(40) NOT NULL,
 patient_count INT NOT NULL CHECK(patient_count > 0), priority VARCHAR(20) NOT NULL, description TEXT,
 latitude DOUBLE PRECISION NOT NULL, longitude DOUBLE PRECISION NOT NULL, address VARCHAR(300) NOT NULL,
 status VARCHAR(40) NOT NULL, created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS dispatches (
 id UUID PRIMARY KEY, emergency_id UUID NOT NULL REFERENCES emergencies(id), ambulance_id UUID NOT NULL REFERENCES ambulances(id),
 dispatcher_name VARCHAR(120) NOT NULL, status VARCHAR(40) NOT NULL, distance_km DOUBLE PRECISION NOT NULL,
 eta_minutes DOUBLE PRECISION NOT NULL, score DOUBLE PRECISION NOT NULL, hospital_id UUID REFERENCES hospitals(id),
 assigned_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), accepted_at TIMESTAMP WITH TIME ZONE, completed_at TIMESTAMP WITH TIME ZONE,
 UNIQUE(emergency_id, ambulance_id)
);

CREATE TABLE IF NOT EXISTS ambulance_locations (
 id BIGSERIAL PRIMARY KEY, ambulance_id UUID NOT NULL REFERENCES ambulances(id) ON DELETE CASCADE,
 latitude DOUBLE PRECISION NOT NULL, longitude DOUBLE PRECISION NOT NULL, speed DOUBLE PRECISION NOT NULL,
 heading DOUBLE PRECISION NOT NULL, status VARCHAR(40) NOT NULL, recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS audit_logs (
 id BIGSERIAL PRIMARY KEY, actor VARCHAR(120) NOT NULL, action VARCHAR(100) NOT NULL, entity_type VARCHAR(80) NOT NULL,
 entity_id UUID, previous_state TEXT, new_state TEXT, metadata TEXT, created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS users (
  id UUID PRIMARY KEY,
  username VARCHAR(80) UNIQUE NOT NULL,
  password_hash VARCHAR(255) NOT NULL,
  role VARCHAR(40) NOT NULL,
  full_name VARCHAR(120) NOT NULL,
  phone VARCHAR(40),
  assigned_vehicle_id VARCHAR(80),
  assigned_hospital_id VARCHAR(80),
  force_password_change BOOLEAN NOT NULL DEFAULT FALSE,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  metadata TEXT,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

ALTER TABLE users ADD COLUMN IF NOT EXISTS enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE users ALTER COLUMN password_hash DROP NOT NULL;
ALTER TABLE users ALTER COLUMN password_hash SET NULL;
ALTER TABLE users ADD COLUMN IF NOT EXISTS phone_e164 VARCHAR(32);
ALTER TABLE users ADD COLUMN IF NOT EXISTS phone_verified_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS email VARCHAR(160);
ALTER TABLE users ADD COLUMN IF NOT EXISTS email_verified_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS mfa_secret_encrypted TEXT;
ALTER TABLE users ADD COLUMN IF NOT EXISTS mfa_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS status VARCHAR(30) NOT NULL DEFAULT 'active';
ALTER TABLE users ADD COLUMN IF NOT EXISTS profile_completed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS org_id VARCHAR(80);
ALTER TABLE users ADD COLUMN IF NOT EXISTS last_login_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS failed_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN IF NOT EXISTS locked_until TIMESTAMP WITH TIME ZONE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS pin_hash VARCHAR(255);

CREATE TABLE IF NOT EXISTS otp_challenges (
  id UUID PRIMARY KEY,
  identifier VARCHAR(160) NOT NULL,
  channel VARCHAR(20) NOT NULL,
  code_hash VARCHAR(128) NOT NULL,
  purpose VARCHAR(40) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  consumed_at TIMESTAMP WITH TIME ZONE,
  ip VARCHAR(64),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS sessions (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  refresh_token_hash VARCHAR(128) NOT NULL,
  family_id UUID NOT NULL,
  device_info VARCHAR(200),
  ip VARCHAR(64),
  user_agent VARCHAR(400),
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  revoked_at TIMESTAMP WITH TIME ZONE,
  last_active_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS invites (
  id UUID PRIMARY KEY,
  email VARCHAR(160) NOT NULL,
  role VARCHAR(40) NOT NULL,
  org_id VARCHAR(80),
  token_hash VARCHAR(128) UNIQUE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  accepted_at TIMESTAMP WITH TIME ZONE,
  created_by UUID,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS password_reset_tokens (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  token_hash VARCHAR(128) UNIQUE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  used_at TIMESTAMP WITH TIME ZONE,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS medical_profiles (
  id UUID PRIMARY KEY,
  user_id UUID UNIQUE NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  full_name VARCHAR(120) NOT NULL,
  date_of_birth VARCHAR(20),
  blood_group VARCHAR(16),
  conditions_json TEXT,
  allergies_json TEXT,
  dpdp_consent_at TIMESTAMP WITH TIME ZONE,
  consent_version VARCHAR(30),
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS emergency_contacts (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name VARCHAR(120) NOT NULL,
  relationship VARCHAR(60),
  phone_e164 VARCHAR(32) NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS actor_id UUID;
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS target VARCHAR(160);
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS ip VARCHAR(64);

CREATE TABLE IF NOT EXISTS incident_events (
  id BIGSERIAL PRIMARY KEY,
  incident_id UUID NOT NULL,
  dispatch_id UUID,
  event_type VARCHAR(60) NOT NULL,
  actor VARCHAR(120) NOT NULL,
  from_status VARCHAR(40),
  to_status VARCHAR(40) NOT NULL,
  notes TEXT,
  occurred_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_users_username ON users(username);
CREATE UNIQUE INDEX IF NOT EXISTS idx_users_phone_e164 ON users(phone_e164);
CREATE UNIQUE INDEX IF NOT EXISTS idx_users_email ON users(email);
CREATE INDEX IF NOT EXISTS idx_otp_identifier_created ON otp_challenges(identifier, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_sessions_user ON sessions(user_id);
CREATE INDEX IF NOT EXISTS idx_sessions_refresh_hash ON sessions(refresh_token_hash);
CREATE INDEX IF NOT EXISTS idx_invites_token_hash ON invites(token_hash);
CREATE INDEX IF NOT EXISTS idx_incident_events_incident ON incident_events(incident_id);
CREATE INDEX IF NOT EXISTS idx_emergencies_status ON emergencies(status);
CREATE INDEX IF NOT EXISTS idx_ambulances_status ON ambulances(status);
CREATE INDEX IF NOT EXISTS idx_ambulance_locations_time ON ambulance_locations(ambulance_id, recorded_at DESC);
CREATE INDEX IF NOT EXISTS idx_dispatches_emergency ON dispatches(emergency_id);
