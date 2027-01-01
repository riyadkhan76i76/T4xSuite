import React, { useState } from 'react';
import { Download, Share, PlusSquare, Smartphone, X } from 'lucide-react';
import { usePWAInstall } from '../lib/usePWAInstall';

interface PWAInstallButtonProps {
  compact?: boolean;
}

export const PWAInstallButton: React.FC<PWAInstallButtonProps> = ({ compact = false }) => {
  const { isInstallable, isInstalled, isIOS, install } = usePWAInstall();
  const [showIOSGuide, setShowIOSGuide] = useState(false);

  if (isInstalled) {
    return compact ? <div style={{ width: 38 }} /> : null;
  }

  const handleClick = () => {
    if (isInstallable) {
      void install();
    } else {
      setShowIOSGuide(true);
    }
  };

  return (
    <>
      {compact ? (
        <button
          type="button"
          onClick={handleClick}
          aria-label="Install app on iPhone or mobile"
          title={isIOS ? 'Add to iPhone Home Screen' : 'Install App'}
          className="header-logo-btn"
          style={{
            width: 38,
            height: 38,
            color: 'var(--gold)',
            borderColor: 'rgba(214, 181, 109, 0.4)',
          }}
        >
          {isInstallable ? <Download size={17} /> : <Smartphone size={17} />}
        </button>
      ) : (
        <button
          type="button"
          onClick={handleClick}
          className="btn-glass btn-gold-outline"
          style={{ padding: '10px 18px', fontSize: 13 }}
        >
          {isInstallable ? <Download size={15} /> : <Smartphone size={15} />}
          {isInstallable ? 'Install App' : 'iPhone / Home Screen'}
        </button>
      )}

      {showIOSGuide && (
        <div
          role="dialog"
          aria-modal="true"
          aria-label="Install T4xSuite on iPhone"
          onClick={() => setShowIOSGuide(false)}
          style={{
            position: 'fixed',
            inset: 0,
            zIndex: 90,
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            padding: 18,
            background: 'rgba(3, 5, 9, 0.78)',
            backdropFilter: 'blur(10px)',
            WebkitBackdropFilter: 'blur(10px)',
          }}
        >
          <div
            className="glass-card"
            onClick={(e) => e.stopPropagation()}
            style={{
              width: '100%',
              maxWidth: 370,
              borderColor: 'rgba(214, 181, 109, 0.42)',
              display: 'flex',
              flexDirection: 'column',
              gap: 14,
            }}
          >
            <div className="row-between">
              <div style={{ display: 'flex', alignItems: 'center', gap: 9 }}>
                <div
                  style={{
                    width: 34,
                    height: 34,
                    borderRadius: 10,
                    background: 'rgba(214, 181, 109, 0.14)',
                    border: '1px solid rgba(214, 181, 109, 0.42)',
                    display: 'grid',
                    placeItems: 'center',
                    color: 'var(--gold)',
                  }}
                >
                  <Smartphone size={17} />
                </div>
                <div>
                  <div style={{ fontSize: 15, fontWeight: 700, color: 'var(--text)' }}>
                    iPhone-এ ইনস্টল করুন
                  </div>
                  <div style={{ fontSize: 11.5, color: 'var(--muted)' }}>
                    Safari Home Screen App (Full-screen)
                  </div>
                </div>
              </div>
              <button
                type="button"
                aria-label="Close"
                onClick={() => setShowIOSGuide(false)}
                className="icon-circle-btn"
                style={{ width: 32, height: 32 }}
              >
                <X size={15} />
              </button>
            </div>

            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 11,
                  padding: '10px 12px',
                  borderRadius: 14,
                  background: 'rgba(255,255,255,0.03)',
                  border: '1px solid var(--stroke)',
                  fontSize: 13,
                  lineHeight: 1.45,
                  color: 'var(--secondary)',
                }}
              >
                <div className="about-step-num" style={{ width: 28, height: 28, fontSize: 12 }}>
                  1
                </div>
                <span>
                  এই লিংকটি iPhone-এর <strong style={{ color: 'var(--text)' }}>Safari</strong> ব্রাউজারে ওপেন করুন।
                </span>
              </div>

              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 11,
                  padding: '10px 12px',
                  borderRadius: 14,
                  background: 'rgba(255,255,255,0.03)',
                  border: '1px solid var(--stroke)',
                  fontSize: 13,
                  lineHeight: 1.45,
                  color: 'var(--secondary)',
                }}
              >
                <div className="about-step-num" style={{ width: 28, height: 28, fontSize: 12 }}>
                  2
                </div>
                <span>
                  নিচের <Share size={13} style={{ display: 'inline', verticalAlign: 'middle', color: 'var(--gold)' }} />{' '}
                  <strong style={{ color: 'var(--text)' }}>Share</strong> বাটনে চাপ দিন।
                </span>
              </div>

              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 11,
                  padding: '10px 12px',
                  borderRadius: 14,
                  background: 'rgba(255,255,255,0.03)',
                  border: '1px solid var(--stroke)',
                  fontSize: 13,
                  lineHeight: 1.45,
                  color: 'var(--secondary)',
                }}
              >
                <div className="about-step-num" style={{ width: 28, height: 28, fontSize: 12 }}>
                  3
                </div>
                <span>
                  নিচে স্ক্রল করে <PlusSquare size={13} style={{ display: 'inline', verticalAlign: 'middle', color: 'var(--gold)' }} />{' '}
                  <strong style={{ color: 'var(--text)' }}>Add to Home Screen</strong> → <strong style={{ color: 'var(--gold)' }}>Add</strong> চাপুন।
                </span>
              </div>
            </div>

            <p style={{ margin: 0, fontSize: 11.5, color: 'var(--muted)', lineHeight: 1.45 }}>
              দ্রষ্টব্য: iPhone-এর Apple নিয়মের কারণে সিস্টেম-লেভেল VPN/MITM প্রক্সি চলে না, তবে এই Web App-এ Browser, Proxy Workbench, History, Repeater, Decoder, Comparer, Hub ও Tag Overlay সবই অ্যাপের মতো পূর্ণ স্ক্রিনে ও অফলাইনে চলবে।
            </p>

            <button
              type="button"
              onClick={() => setShowIOSGuide(false)}
              className="btn-glass btn-gold-solid"
              style={{ width: '100%', padding: '10px 14px' }}
            >
              বুঝেছি
            </button>
          </div>
        </div>
      )}
    </>
  );
};
