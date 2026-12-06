import { API_BASE } from '../config';

let inMemoryAccessToken: string | null = null;
let refreshPromise: Promise<string | null> | null = null;
let inFlightPayloadPromise: Promise<RefreshResponsePayload | null> | null = null;
let lastRefreshAt = 0;
let lastRefreshResult: RefreshResponsePayload | null = null;
const tokenListeners = new Set<(token: string | null) => void>();

export function getAccessToken(): string | null {
  return inMemoryAccessToken;
}

export function setAccessToken(token: string | null): void {
  if (inMemoryAccessToken === token) return;
  inMemoryAccessToken = token;
  tokenListeners.forEach((listener) => {
    try {
      listener(token);
    } catch {}
  });
}

export function clearAccessToken(): void {
  lastRefreshResult = null;
  lastRefreshAt = 0;
  setAccessToken(null);
}

export function subscribeAccessToken(listener: (token: string | null) => void): () => void {
  tokenListeners.add(listener);
  return () => tokenListeners.delete(listener);
}

export function getCsrfToken(): string {
  if (typeof document === 'undefined') return '';
  const pairs = document.cookie ? document.cookie.split(';') : [];
  for (const raw of pairs) {
    const idx = raw.indexOf('=');
    if (idx === -1) continue;
    const key = raw.slice(0, idx).trim();
    if (key === 'aegis_csrf') {
      return decodeURIComponent(raw.slice(idx + 1).trim());
    }
  }
  return '';
}

export interface RefreshResponsePayload {
  accessToken: string;
  sessionId?: string;
  role: string;
  userLabel?: string;
  orgId?: string;
  assignedVehicleId?: string;
  assignedHospitalId?: string;
}

export async function refreshSessionTokens(): Promise<RefreshResponsePayload | null> {
  if (!API_BASE) return null;
  const csrf = getCsrfToken();
  if (!csrf) return null;

  // Reuse recent refresh within 1.5s window (handles React StrictMode double-mount cleanly without false refresh-reuse detection)
  if (lastRefreshResult && Date.now() - lastRefreshAt < 1500 && inMemoryAccessToken) {
    return lastRefreshResult;
  }

  if (inFlightPayloadPromise) {
    return inFlightPayloadPromise;
  }

  inFlightPayloadPromise = (async () => {
    try {
      const res = await fetch(`${API_BASE}/auth/refresh`, {
        method: 'POST',
        credentials: 'include',
        headers: {
          'Content-Type': 'application/json',
          'X-CSRF-TOKEN': csrf,
        },
      });
      if (!res.ok) {
        clearAccessToken();
        return null;
      }
      const data: RefreshResponsePayload = await res.json();
      const token = data.accessToken || (data as any).token || null;
      lastRefreshResult = { ...data, accessToken: token };
      lastRefreshAt = Date.now();
      setAccessToken(token);
      return lastRefreshResult;
    } catch {
      return null;
    } finally {
      inFlightPayloadPromise = null;
    }
  })();

  return inFlightPayloadPromise;
}

export async function refreshAccessTokenDeduplicated(): Promise<string | null> {
  if (!refreshPromise) {
    refreshPromise = refreshSessionTokens()
      .then((res) => res?.accessToken || null)
      .finally(() => {
        refreshPromise = null;
      });
  }
  return refreshPromise;
}
