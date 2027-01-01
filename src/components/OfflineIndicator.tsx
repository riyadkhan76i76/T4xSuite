import React, { useEffect, useState } from 'react';
import { WifiOff } from 'lucide-react';

export const OfflineIndicator: React.FC = () => {
  const [isOnline, setIsOnline] = useState(
    typeof navigator !== 'undefined' ? navigator.onLine : true
  );

  useEffect(() => {
    const onOnline = () => setIsOnline(true);
    const onOffline = () => setIsOnline(false);
    window.addEventListener('online', onOnline);
    window.addEventListener('offline', onOffline);
    return () => {
      window.removeEventListener('online', onOnline);
      window.removeEventListener('offline', onOffline);
    };
  }, []);

  if (isOnline) return null;

  return (
    <div
      style={{
        position: 'fixed',
        top: 'calc(64px + env(safe-area-inset-top, 0px))',
        left: '50%',
        transform: 'translateX(-50%)',
        zIndex: 65,
        display: 'inline-flex',
        alignItems: 'center',
        gap: 6,
        padding: '6px 12px',
        borderRadius: 999,
        border: '1px solid rgba(230, 182, 92, 0.48)',
        background: 'rgba(26, 20, 10, 0.94)',
        color: '#f3dfa8',
        fontSize: 11.5,
        fontWeight: 600,
        boxShadow: '0 8px 22px rgba(0, 0, 0, 0.65)',
        whiteSpace: 'nowrap',
      }}
    >
      <WifiOff size={13} />
      Offline Mode — Cached app active
    </div>
  );
};
