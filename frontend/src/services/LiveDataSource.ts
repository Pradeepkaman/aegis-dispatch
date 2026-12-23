import {
  DataSource,
  ConnectionStatus,
  Unsubscribe,
  RouteDetails,
  V2xCorridorData,
  OtpChallengeResponse,
  StaffLoginMfaChallenge,
} from './DataSource';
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
import { API_BASE, WS_URL } from '../config';
import {
  getAccessToken,
  setAccessToken,
  clearAccessToken,
  getCsrfToken,
  refreshAccessTokenDeduplicated,
  refreshSessionTokens,
  subscribeAccessToken,
} from './AuthStore';

export class LiveDataSource implements DataSource {
  readonly mode = 'LIVE' as const;

  private ws: WebSocket | null = null;
  private eventListeners: Set<(event: any) => void> = new Set();
  private statusListeners: Set<(status: ConnectionStatus) => void> = new Set();
  private connectionStatus: ConnectionStatus = 'OFFLINE';
  private reconnectTimeout: any = null;
  private reconnectDelay = 1000;
  private isDestroyed = false;
  private lastSyncTime = 0;
  private unsubToken: (() => void) | null = null;

  constructor() {
    this.unsubToken = subscribeAccessToken((token) => {
      if (token) {
        this.reconnectDelay = 1000;
        this.connectWs();
      } else {
        this.closeWs();
      }
    });
    if (getAccessToken()) {
      this.connectWs();
    }
  }

  private setStatus(status: ConnectionStatus) {
    if (this.connectionStatus !== status) {
      this.connectionStatus = status;
      this.statusListeners.forEach((l) => {
        try {
          l(status);
        } catch {}
      });
    }
  }

  private closeWs(emitOffline = true) {
    if (this.reconnectTimeout) {
      clearTimeout(this.reconnectTimeout);
      this.reconnectTimeout = null;
    }
    if (this.ws) {
      this.ws.onclose = null;
      this.ws.onerror = null;
      this.ws.close();
      this.ws = null;
    }
    if (emitOffline) {
      this.setStatus('OFFLINE');
    }
  }

  private connectWs() {
    const token = getAccessToken();
    if (this.isDestroyed || !WS_URL || !token) {
      this.setStatus('OFFLINE');
      return;
    }

    try {
      this.closeWs(false);
      this.setStatus(this.reconnectDelay > 1000 ? 'RECONNECTING' : 'CONNECTING');
      const sep = WS_URL.includes('?') ? '&' : '?';
      this.ws = new WebSocket(`${WS_URL}${sep}token=${encodeURIComponent(token)}`);

      this.ws.onopen = () => {
        if (this.isDestroyed) return;
        this.reconnectDelay = 1000;
        this.lastSyncTime = Date.now();
        this.setStatus('CONNECTED');
        this.broadcastEvent({
          event: 'GATEWAY_CONNECTED',
          message: 'Connected to Aegis Dispatch Live WebSocket Gateway',
          timestamp: new Date().toISOString(),
        });
      };

      this.ws.onmessage = (event) => {
        if (this.isDestroyed) return;
        this.lastSyncTime = Date.now();
        try {
          const payload = JSON.parse(event.data);
          this.broadcastEvent(payload);
        } catch {
          // ignore non-json
        }
      };

      this.ws.onerror = () => {
        if (this.isDestroyed) return;
        this.setStatus('RECONNECTING');
      };

      this.ws.onclose = () => {
        if (this.isDestroyed || !getAccessToken()) {
          this.setStatus('OFFLINE');
          return;
        }
        this.setStatus('RECONNECTING');
        this.scheduleReconnect();
      };
    } catch {
      this.setStatus('OFFLINE');
      this.scheduleReconnect();
    }
  }

  private scheduleReconnect() {
    if (this.isDestroyed || !getAccessToken()) return;
    if (this.reconnectTimeout) clearTimeout(this.reconnectTimeout);
    this.reconnectTimeout = setTimeout(() => {
      this.reconnectDelay = Math.min(this.reconnectDelay * 1.5, 30000);
      this.connectWs();
    }, this.reconnectDelay);
  }

  private broadcastEvent(event: any) {
    this.eventListeners.forEach((l) => {
      try {
        l(event);
      } catch {}
    });
  }

  private getAuthHeaders(includeCsrf = false): Record<string, string> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
    };
    const token = getAccessToken();
    if (token) {
      headers['Authorization'] = `Bearer ${token}`;
    }
    if (includeCsrf) {
      const csrf = getCsrfToken();
      if (csrf) {
        headers['X-CSRF-TOKEN'] = csrf;
      }
    }
    return headers;
  }

  private async request<T>(
    endpoint: string,
    options: RequestInit = {},
    allowRefreshRetry = true
  ): Promise<T> {
    if (!API_BASE) {
      throw new Error('Backend not configured. Please set VITE_API_BASE_URL.');
    }
    const cleanPath = endpoint.startsWith('/') ? endpoint : `/${endpoint}`;
    const url = `${API_BASE}${cleanPath}`;
    const needsCsrf = cleanPath.startsWith('/auth/logout') || cleanPath.startsWith('/auth/refresh');

    const res = await fetch(url, {
      ...options,
      credentials: 'include',
      headers: {
        ...this.getAuthHeaders(needsCsrf),
        ...(options.headers as Record<string, string>),
      },
    });

    if (
      res.status === 401 &&
      allowRefreshRetry &&
      !cleanPath.startsWith('/auth/') &&
      !cleanPath.startsWith('/admin/auth/')
    ) {
      const newToken = await refreshAccessTokenDeduplicated();
      if (newToken) {
        return this.request<T>(endpoint, options, false);
      }
    }

    if (!res.ok) {
      const errorData = await res.json().catch(() => ({}));
      const msg = errorData.error || errorData.message || `Request failed with status ${res.status}`;
      const err = new Error(msg);
      (err as any).status = res.status;
      (err as any).data = errorData;
      throw err;
    }

    this.lastSyncTime = Date.now();
    return res.json() as Promise<T>;
  }

  private toAuthSession(res: any): AuthSession {
    const token = res.accessToken || res.token;
    if (token) {
      setAccessToken(token);
    }
    const u = res.user || {};
    const rawRole = String(u.role || res.role || 'CITIZEN').toUpperCase();
    const mappedRole = rawRole === 'PARAMEDIC' ? 'RESPONDER' : rawRole;
    return {
      role: mappedRole as AuthSession['role'],
      userId: u.id,
      sessionId: res.sessionId,
      userLabel: u.fullName || res.userLabel || 'User',
      orgId: u.orgId || res.orgId || u.assignedHospitalId || res.assignedHospitalId,
      ambulanceId: u.assignedVehicleId || res.assignedVehicleId || res.vehicleId,
      hospitalId: u.assignedHospitalId || res.assignedHospitalId || res.hospitalId,
      isNewUser: Boolean(res.isNewUser ?? u.isNewUser),
      profileCompleted: Boolean(res.profileCompleted ?? u.profileCompleted ?? true),
      forcePasswordChange: Boolean(res.forcePasswordChange ?? u.forcePasswordChange),
      citizenProfile: res.citizenProfile,
      loginTime: new Date().toISOString(),
    };
  }

  getConnectionStatus(): ConnectionStatus {
    if (this.connectionStatus === 'CONNECTED' && Date.now() - this.lastSyncTime > 30000) {
      return 'RECONNECTING';
    }
    return this.connectionStatus;
  }

  subscribeToEvents(listener: (event: any) => void): Unsubscribe {
    this.eventListeners.add(listener);
    return () => this.eventListeners.delete(listener);
  }

  subscribeToConnectionStatus(listener: (status: ConnectionStatus) => void): Unsubscribe {
    this.statusListeners.add(listener);
    listener(this.getConnectionStatus());
    return () => this.statusListeners.delete(listener);
  }

  // ==================== AUTH & SESSIONS ====================

  async getAuthConfig(): Promise<{ responderPhonePinEnabled: boolean; defaultCountryCode: string }> {
    return this.request('/auth/config', { method: 'GET' }, false);
  }

  async requestOtp(
    channel: 'sms' | 'email',
    identifier: string,
    purpose = 'citizen_login',
    captchaToken?: string
  ): Promise<OtpChallengeResponse> {
    return this.request<OtpChallengeResponse>(
      '/auth/otp/request',
      {
        method: 'POST',
        body: JSON.stringify({ channel, identifier, purpose, captchaToken }),
      },
      false
    );
  }

  async verifyOtp(challengeId: string, code: string, deviceInfo?: string): Promise<AuthSession> {
    const res = await this.request<any>(
      '/auth/otp/verify',
      {
        method: 'POST',
        body: JSON.stringify({ challengeId, code, deviceInfo }),
      },
      false
    );
    return this.toAuthSession(res);
  }

  async restoreSession(): Promise<AuthSession | null> {
    const refreshed = await refreshSessionTokens();
    if (!refreshed || !refreshed.accessToken) {
      return null;
    }
    try {
      const me = await this.getMe();
      return {
        role: (me.user?.role || refreshed.role || 'CITIZEN') as AuthSession['role'],
        userId: me.user?.id,
        sessionId: refreshed.sessionId,
        userLabel: me.user?.fullName || refreshed.userLabel || 'User',
        orgId: me.user?.orgId || refreshed.orgId,
        ambulanceId: refreshed.assignedVehicleId,
        hospitalId: refreshed.assignedHospitalId || me.user?.orgId,
        profileCompleted: Boolean(me.user?.profileCompleted ?? true),
        citizenProfile: me.citizenProfile,
        loginTime: new Date().toISOString(),
      };
    } catch {
      return this.toAuthSession(refreshed);
    }
  }

  async logout(): Promise<void> {
    try {
      await this.request('/auth/logout', { method: 'POST' }, false);
    } catch {}
    clearAccessToken();
  }

  async logoutAll(): Promise<void> {
    try {
      await this.request('/auth/logout-all', { method: 'POST' });
    } finally {
      clearAccessToken();
    }
  }

  async getSessions(): Promise<ActiveSessionInfo[]> {
    const res = await this.request<{ sessions: ActiveSessionInfo[] }>('/auth/sessions');
    return res.sessions || [];
  }

  async revokeSession(sessionId: string): Promise<void> {
    await this.request(`/auth/sessions/${sessionId}`, { method: 'DELETE' });
  }

  // ==================== CITIZEN ME & ONBOARDING ====================

  async getMe(): Promise<{ user: any; citizenProfile: CitizenProfile }> {
    return this.request('/me');
  }

  async updateCitizenOnboardingProfile(body: {
    fullName: string;
    dateOfBirth?: string;
    bloodGroup?: string;
    conditions?: string[];
    allergies?: string[];
    emergencyContacts?: Array<{ name: string; relationship?: string; phoneE164: string }>;
    consentAccepted: boolean;
  }): Promise<{ profileCompleted: boolean; citizenProfile: CitizenProfile }> {
    return this.request('/me/profile', {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  }

  async requestAddIdentifier(channel: 'sms' | 'email', identifier: string): Promise<OtpChallengeResponse> {
    return this.request('/me/identifiers/add', {
      method: 'POST',
      body: JSON.stringify({ channel, identifier }),
    });
  }

  async verifyAddIdentifier(challengeId: string, code: string): Promise<{ citizenProfile: CitizenProfile }> {
    return this.request('/me/identifiers/verify', {
      method: 'POST',
      body: JSON.stringify({ challengeId, code }),
    });
  }

  // ==================== GUEST SOS ====================

  async submitGuestSos(body: {
    phone: string;
    latitude: number;
    longitude: number;
    address?: string;
    type?: string;
    description?: string;
  }): Promise<{ emergencyId: string; status: string; trackingToken: string; message: string }> {
    return this.request(
      '/sos/guest',
      {
        method: 'POST',
        body: JSON.stringify(body),
      },
      false
    );
  }

  async trackGuestSos(emergencyId: string, token: string): Promise<any> {
    return this.request(`/sos/guest/${emergencyId}?token=${encodeURIComponent(token)}`, { method: 'GET' }, false);
  }

  // ==================== STAFF & ADMIN AUTH ====================

  async staffLogin(emailOrUsername: string, password: string): Promise<StaffLoginMfaChallenge> {
    return this.request(
      '/auth/staff/login',
      {
        method: 'POST',
        body: JSON.stringify({ email: emailOrUsername, password }),
      },
      false
    );
  }

  async adminLogin(emailOrUsername: string, password: string): Promise<StaffLoginMfaChallenge> {
    return this.request(
      '/admin/auth/login',
      {
        method: 'POST',
        body: JSON.stringify({ email: emailOrUsername, password }),
      },
      false
    );
  }

  async sendStaffMfaSms(mfaToken: string): Promise<{ challengeId: string; resendAfter: number; maskedPhone: string }> {
    return this.request(
      '/auth/staff/mfa/send-sms',
      {
        method: 'POST',
        body: JSON.stringify({ mfaToken }),
      },
      false
    );
  }

  async verifyStaffMfa(body: {
    mfaToken: string;
    code: string;
    method?: 'totp' | 'sms';
    challengeId?: string;
    adminPortal?: boolean;
  }): Promise<AuthSession> {
    const path = body.adminPortal ? '/admin/auth/mfa/verify' : '/auth/staff/mfa/verify';
    const res = await this.request<any>(
      path,
      {
        method: 'POST',
        body: JSON.stringify(body),
      },
      false
    );
    return this.toAuthSession(res);
  }

  async responderPhonePinLogin(body: { challengeId: string; code: string; pin: string }): Promise<AuthSession> {
    const res = await this.request<any>(
      '/auth/staff/responder-pin-login',
      {
        method: 'POST',
        body: JSON.stringify(body),
      },
      false
    );
    return this.toAuthSession(res);
  }

  async getInviteInfo(token: string) {
    return this.request<any>(`/auth/staff/invite-info?token=${encodeURIComponent(token)}`, { method: 'GET' }, false);
  }

  async acceptInvite(body: {
    token: string;
    fullName: string;
    password: string;
    phone?: string;
    pin?: string;
    setupToken: string;
    totpCode: string;
  }): Promise<AuthSession> {
    const res = await this.request<any>(
      '/auth/staff/accept-invite',
      {
        method: 'POST',
        body: JSON.stringify(body),
      },
      false
    );
    return this.toAuthSession(res);
  }

  async forgotPassword(email: string): Promise<{ message: string }> {
    return this.request(
      '/auth/password/forgot',
      {
        method: 'POST',
        body: JSON.stringify({ email }),
      },
      false
    );
  }

  async resetPassword(token: string, newPassword: string): Promise<{ message: string }> {
    return this.request(
      '/auth/password/reset',
      {
        method: 'POST',
        body: JSON.stringify({ token, newPassword }),
      },
      false
    );
  }

  async updateQuickPin(pin: string, currentPassword: string): Promise<void> {
    await this.request('/me/pin', {
      method: 'POST',
      body: JSON.stringify({ pin, currentPassword }),
    });
  }

  async createStaffInvite(email: string, role: string, orgId?: string) {
    return this.request<any>('/admin/invites', {
      method: 'POST',
      body: JSON.stringify({ email, role, orgId }),
    });
  }

  async listStaffInvites(): Promise<any[]> {
    const res = await this.request<{ invites: any[] }>('/admin/invites');
    return res.invites || [];
  }

  async getSecurityAuditLogs(): Promise<any[]> {
    const res = await this.request<{ logs: any[] }>('/admin/audit-logs');
    return res.logs || [];
  }

  // ==================== OPERATIONAL CAD METHODS ====================

  async getDashboard(): Promise<DashboardData> {
    return this.request<DashboardData>('/dashboard');
  }

  async getAuditLogs(): Promise<AuditLog[]> {
    return this.request<AuditLog[]>('/audit');
  }

  async createEmergency(emergency: Partial<Emergency>): Promise<Emergency> {
    return this.request<Emergency>('/emergencies', {
      method: 'POST',
      body: JSON.stringify(emergency),
    });
  }

  async updateEmergencyStatus(id: string, status: string, actor = 'Operator'): Promise<Emergency> {
    return this.request<Emergency>(`/emergencies/${id}/status`, {
      method: 'POST',
      body: JSON.stringify({ status, actor }),
    });
  }

  async getCandidates(emergencyId: string): Promise<Candidate[]> {
    return this.request<Candidate[]>(`/emergencies/${emergencyId}/candidates`);
  }

  async autoAssign(emergencyId: string, dispatcher = 'AI Auto-Dispatcher'): Promise<{ dispatch: Dispatch }> {
    return this.request<{ dispatch: Dispatch }>(`/emergencies/${emergencyId}/auto-assign`, {
      method: 'POST',
      body: JSON.stringify({ dispatcher }),
    });
  }

  async createDispatch(emergencyId: string, ambulanceId: string, dispatcher = 'EMS Commander'): Promise<Dispatch> {
    return this.request<Dispatch>('/dispatches', {
      method: 'POST',
      body: JSON.stringify({ emergencyId, ambulanceId, dispatcher }),
    });
  }

  async advanceDispatchStatus(dispatchId: string, status: string, actor = 'Paramedic'): Promise<Dispatch> {
    return this.request<Dispatch>(`/dispatches/${dispatchId}/status`, {
      method: 'POST',
      body: JSON.stringify({ status, dispatcher: actor }),
    });
  }

  async reassignHospital(dispatchId: string, hospitalId: string): Promise<Dispatch> {
    return this.request<Dispatch>(`/dispatches/${dispatchId}/hospital`, {
      method: 'POST',
      body: JSON.stringify({ hospitalId }),
    });
  }

  async getRoute(dispatchId: string): Promise<RouteDetails | null> {
    try {
      return await this.request<RouteDetails>(`/dispatches/${dispatchId}/route`);
    } catch {
      return null;
    }
  }

  async streamVitals(dispatchId: string, vitals: PatientVitals): Promise<void> {
    await this.request<void>(`/dispatches/${dispatchId}/vitals`, {
      method: 'POST',
      body: JSON.stringify(vitals),
    });
  }

  async updateHospitalCapacity(hospitalId: string, capacity: Partial<Hospital>): Promise<Hospital> {
    return this.request<Hospital>(`/hospitals/${hospitalId}/capacity`, {
      method: 'POST',
      body: JSON.stringify(capacity),
    });
  }

  async updateAmbulanceLocation(ambulanceId: string, latitude: number, longitude: number, speed = 0, heading = 0): Promise<void> {
    await this.request<void>(`/ambulances/${ambulanceId}/location`, {
      method: 'POST',
      body: JSON.stringify({ latitude, longitude, speed, heading }),
    });
  }

  async startSimulation(dispatchId: string): Promise<void> {
    await this.request<void>(`/simulation/start/${dispatchId}`, {
      method: 'POST',
    });
  }

  async stopSimulation(dispatchId: string): Promise<void> {
    await this.request<void>(`/simulation/stop/${dispatchId}`, {
      method: 'POST',
    });
  }

  async aiChat(message: string): Promise<{ reply: string; actionExecuted?: string }> {
    return this.request<{ reply: string; actionExecuted?: string }>('/ai/chat', {
      method: 'POST',
      body: JSON.stringify({ message }),
    });
  }

  async aiTriage(description: string, type = 'ACCIDENT'): Promise<TriageAssessment> {
    return this.request<TriageAssessment>('/ai/triage', {
      method: 'POST',
      body: JSON.stringify({ description, type }),
    });
  }

  async getV2xCorridor(): Promise<V2xCorridorData> {
    return this.request<V2xCorridorData>('/v2x/corridor');
  }

  getAnalyticsExportCsvUrl(): string {
    return `${API_BASE}/analytics/export.csv`;
  }

  destroy(): void {
    this.isDestroyed = true;
    if (this.unsubToken) {
      this.unsubToken();
      this.unsubToken = null;
    }
    this.closeWs();
    this.eventListeners.clear();
    this.statusListeners.clear();
  }
}
