const envApiUrl = (import.meta as any).env?.VITE_API_BASE_URL || (import.meta as any).env?.VITE_API_URL || '';
const envWsUrl = (import.meta as any).env?.VITE_WS_URL || '';
const isStaticOnlyEnv = (import.meta as any).env?.VITE_STATIC_ONLY === 'true';

const isDev = (import.meta as any).env?.DEV;
const isNetlifyWithoutApi =
  typeof window !== 'undefined' &&
  window.location.hostname.endsWith('.netlify.app') &&
  !envApiUrl;
const isSameOriginBackend =
  typeof window !== 'undefined' &&
  window.location.protocol.startsWith('http') &&
  !isStaticOnlyEnv &&
  !isNetlifyWithoutApi;

// In dev mode, Vite proxy routes /api and /ws to http://localhost:8080 without requiring any config.
// In production builds, use VITE_API_BASE_URL if provided, or same-origin /api for container/full-stack hosts (Render, Cloud Run, Docker).
export const API_BASE = envApiUrl
  ? envApiUrl.replace(/\/+$/, '')
  : isDev || isSameOriginBackend
  ? '/api'
  : '';

export const WS_URL = envWsUrl
  ? envWsUrl
  : isDev || isSameOriginBackend
  ? `${typeof window !== 'undefined' && window.location.protocol === 'https:' ? 'wss:' : 'ws:'}//${typeof window !== 'undefined' ? window.location.host : 'localhost:5173'}/ws/live`
  : API_BASE
  ? `${API_BASE.replace(/^http/, 'ws')}/ws/live`
  : '';

// A frontend-only deploy (e.g. Netlify without VITE_API_BASE_URL, or VITE_STATIC_ONLY=true) shows "Backend not configured"
export const IS_BACKEND_CONFIGURED = Boolean(envApiUrl || isDev || isSameOriginBackend);
