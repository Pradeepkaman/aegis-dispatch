import {
  DashboardData,
  Emergency,
  Candidate,
  Dispatch,
  Hospital,
  PatientVitals,
  AuditLog,
  AuthSession,
  TriageAssessment,
  ActiveSessionInfo,
  CitizenProfile,
} from '../types';

export type ConnectionStatus = 'CONNECTED' | 'CONNECTING' | 'RECONNECTING' | 'OFFLINE';

export type Unsubscribe = () => void;

export interface RouteDetails {
  distanceKm: number;
  etaMinutes: number;
  waypoints: [number, number][];
  maneuvers?: Array<{
    instruction: string;
    distanceMeters: number;
    location: [number, number];
  }>;
}

export interface V2xCorridorData {
  corridorActive: boolean;
  preemptionProtocol?: string;
  activeIntersections: Array<{
    id: string;
    name: string;
    state: string;
    distanceM?: number;
    countdownS?: number;
  }>;
}

export interface OtpChallengeResponse {
  challengeId: string;
  resendAfter: number;
}

export interface StaffLoginMfaChallenge {
  mfaRequired: boolean;
  mfaSetupRequired: boolean;
  mfaToken: string;
  mfaMethods: string[];
  setupSecret?: string;
  otpauthUri?: string;
  maskedPhone?: string;
}

export interface DataSource {
  readonly mode: 'LIVE';

  // Realtime & Connectivity
  getConnectionStatus(): ConnectionStatus;
  subscribeToEvents(listener: (event: any) => void): Unsubscribe;
  subscribeToConnectionStatus(listener: (status: ConnectionStatus) => void): Unsubscribe;

  // Citizen & Unified Passwordless OTP Auth
  getAuthConfig(): Promise<{ responderPhonePinEnabled: boolean; defaultCountryCode: string }>;
  requestOtp(channel: 'sms' | 'email', identifier: string, purpose?: string, captchaToken?: string): Promise<OtpChallengeResponse>;
  verifyOtp(challengeId: string, code: string, deviceInfo?: string): Promise<AuthSession>;
  restoreSession(): Promise<AuthSession | null>;
  logout(): Promise<void>;
  logoutAll(): Promise<void>;
  getSessions(): Promise<ActiveSessionInfo[]>;
  revokeSession(sessionId: string): Promise<void>;

  // Citizen Onboarding, Profile & Account Linking
  getMe(): Promise<{ user: any; citizenProfile: CitizenProfile }>;
  updateCitizenOnboardingProfile(body: {
    fullName: string;
    dateOfBirth?: string;
    bloodGroup?: string;
    conditions?: string[];
    allergies?: string[];
    emergencyContacts?: Array<{ name: string; relationship?: string; phoneE164: string }>;
    consentAccepted: boolean;
  }): Promise<{ profileCompleted: boolean; citizenProfile: CitizenProfile }>;
  requestAddIdentifier(channel: 'sms' | 'email', identifier: string): Promise<OtpChallengeResponse>;
  verifyAddIdentifier(challengeId: string, code: string): Promise<{ citizenProfile: CitizenProfile }>;

  // Guest Emergency SOS (no login barrier)
  submitGuestSos(body: {
    phone: string;
    latitude: number;
    longitude: number;
    address?: string;
    type?: string;
    description?: string;
  }): Promise<{ emergencyId: string; status: string; trackingToken: string; message: string }>;
  trackGuestSos(emergencyId: string, token: string): Promise<any>;

  // Staff & Admin Auth (Invite-only + MFA)
  staffLogin(emailOrUsername: string, password: string): Promise<StaffLoginMfaChallenge>;
  adminLogin(emailOrUsername: string, password: string): Promise<StaffLoginMfaChallenge>;
  sendStaffMfaSms(mfaToken: string): Promise<{ challengeId: string; resendAfter: number; maskedPhone: string }>;
  verifyStaffMfa(body: {
    mfaToken: string;
    code: string;
    method?: 'totp' | 'sms';
    challengeId?: string;
    adminPortal?: boolean;
  }): Promise<AuthSession>;
  responderPhonePinLogin(body: { challengeId: string; code: string; pin: string }): Promise<AuthSession>;
  getInviteInfo(token: string): Promise<{
    email: string;
    role: string;
    orgId?: string;
    expiresAt: string;
    setupSecret: string;
    otpauthUri: string;
    setupToken: string;
  }>;
  acceptInvite(body: {
    token: string;
    fullName: string;
    password: string;
    phone?: string;
    pin?: string;
    setupToken: string;
    totpCode: string;
  }): Promise<AuthSession>;
  forgotPassword(email: string): Promise<{ message: string }>;
  resetPassword(token: string, newPassword: string): Promise<{ message: string }>;
  updateQuickPin(pin: string, currentPassword: string): Promise<void>;

  // Admin & Hospital-Admin Invite Management + Security Audit
  createStaffInvite(email: string, role: string, orgId?: string): Promise<{
    inviteId: string;
    email: string;
    role: string;
    orgId?: string;
    expiresAt: string;
    inviteUrl: string;
  }>;
  listStaffInvites(): Promise<any[]>;
  getSecurityAuditLogs(): Promise<any[]>;

  // Dashboard & State
  getDashboard(): Promise<DashboardData>;
  getAuditLogs(): Promise<AuditLog[]>;

  // Incidents
  createEmergency(emergency: Partial<Emergency>): Promise<Emergency>;
  updateEmergencyStatus(id: string, status: string, actor?: string): Promise<Emergency>;
  getCandidates(emergencyId: string): Promise<Candidate[]>;
  autoAssign(emergencyId: string, dispatcher?: string): Promise<{ dispatch: Dispatch }>;

  // Dispatches
  createDispatch(emergencyId: string, ambulanceId: string, dispatcher?: string): Promise<Dispatch>;
  advanceDispatchStatus(dispatchId: string, status: string, actor?: string): Promise<Dispatch>;
  reassignHospital(dispatchId: string, hospitalId: string): Promise<Dispatch>;
  getRoute(dispatchId: string): Promise<RouteDetails | null>;
  streamVitals(dispatchId: string, vitals: PatientVitals): Promise<void>;

  // Hospital Capacity
  updateHospitalCapacity(hospitalId: string, capacity: Partial<Hospital>): Promise<Hospital>;

  // Telemetry
  updateAmbulanceLocation(ambulanceId: string, latitude: number, longitude: number, speed?: number, heading?: number): Promise<void>;

  // Simulation controls (Route GPS telemetry)
  startSimulation(dispatchId: string): Promise<void>;
  stopSimulation(dispatchId: string): Promise<void>;

  // AI & Triage
  aiChat(message: string): Promise<{ reply: string; actionExecuted?: string }>;
  aiTriage(description: string, type?: string): Promise<TriageAssessment>;

  // V2X Grid
  getV2xCorridor(): Promise<V2xCorridorData>;

  // Analytics Export
  getAnalyticsExportCsvUrl(): string;

  // Cleanup
  destroy(): void;
}
