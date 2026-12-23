import React, { createContext, useContext, useState, useEffect, useMemo, useRef } from 'react';
import { DataSource, ConnectionStatus } from './DataSource';
import { LiveDataSource } from './LiveDataSource';
import { API_BASE } from '../config';

export type AppMode = 'LIVE';

interface ModeContextType {
  mode: AppMode;
  dataSource: DataSource;
  connectionStatus: ConnectionStatus;
  isBackendReachable: boolean;
  checkBackendHealth: () => Promise<boolean>;
}

const ModeContext = createContext<ModeContextType | null>(null);

export const useMode = (): ModeContextType => {
  const ctx = useContext(ModeContext);
  if (!ctx) throw new Error('useMode must be used within a ModeProvider');
  return ctx;
};

export const ModeProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const mode: AppMode = 'LIVE';
  const [connectionStatus, setConnectionStatus] = useState<ConnectionStatus>('CONNECTING');
  const [isBackendReachable, setIsBackendReachable] = useState<boolean>(true);

  const dataSourceRef = useRef<DataSource | null>(null);
  if (!dataSourceRef.current) {
    dataSourceRef.current = new LiveDataSource();
  }
  const currentDataSource = dataSourceRef.current;

  // Clean up any legacy demo/token localStorage keys on startup
  useEffect(() => {
    try {
      localStorage.removeItem('aegis.mode');
      localStorage.removeItem('aegis.live.token');
      localStorage.removeItem('aegis.live.auth_session');
      const keysToRemove: string[] = [];
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (k && k.startsWith('aegis.demo.')) {
          keysToRemove.push(k);
        }
      }
      keysToRemove.forEach((k) => localStorage.removeItem(k));
    } catch {}
  }, []);

  useEffect(() => {
    const unsub = currentDataSource.subscribeToConnectionStatus((status) => {
      setConnectionStatus(status);
      if (status === 'CONNECTED') {
        setIsBackendReachable(true);
      }
    });
    return () => unsub();
  }, [currentDataSource]);

  const checkBackendHealth = async (): Promise<boolean> => {
    try {
      const url = `${API_BASE || '/api'}/health`;
      const res = await fetch(url, { method: 'GET', cache: 'no-store' });
      const reachable = res.ok;
      setIsBackendReachable(reachable);
      setConnectionStatus(reachable ? 'CONNECTED' : 'OFFLINE');
      return reachable;
    } catch {
      setIsBackendReachable(false);
      setConnectionStatus('OFFLINE');
      return false;
    }
  };

  useEffect(() => {
    checkBackendHealth();
    const interval = setInterval(checkBackendHealth, 10000);
    return () => clearInterval(interval);
  }, []);

  const contextValue = useMemo<ModeContextType>(
    () => ({
      mode,
      dataSource: currentDataSource,
      connectionStatus,
      isBackendReachable,
      checkBackendHealth,
    }),
    [currentDataSource, connectionStatus, isBackendReachable]
  );

  return (
    <ModeContext.Provider value={contextValue}>
      {children}
    </ModeContext.Provider>
  );
};
