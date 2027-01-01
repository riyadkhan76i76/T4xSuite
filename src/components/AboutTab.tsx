import React from 'react';
import {
  ArrowLeftRight,
  Clock,
  Code2,
  Globe,
  Heart,
  LayoutGrid,
  Lock,
  RefreshCw,
  Shield,
  Sparkles,
  Star,
} from 'lucide-react';
import { PWAInstallButton } from './PWAInstallButton';

export const AboutTab: React.FC = () => {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* Hero Card matching video 00:10-00:13 */}
      <section className="about-box" style={{ textAlign: 'center' }}>
        <div className="about-eyebrow">T4X SUITE</div>
        <div className="about-app-icon">
          <img src="/assets/ic_t4xsuite.svg" alt="T4xSuite" />
        </div>
        <h1 className="about-title">T4xSuite</h1>
        <div className="row" style={{ justifyContent: 'center', gap: 9 }}>
          <span
            style={{
              padding: '5px 12px',
              borderRadius: 999,
              border: '1px solid rgba(214,181,109,0.42)',
              background: 'rgba(214,181,109,0.07)',
              color: 'var(--gold)',
              fontSize: 12,
              fontWeight: 600,
            }}
          >
            Version 1.6.0
          </span>
          <a
            href="https://github.com/tausifzaman/T4xSuite/releases/latest"
            target="_blank"
            rel="noopener noreferrer"
            className="about-upd-btn"
          >
            <RefreshCw size={13} /> Check update
          </a>
        </div>
        <div style={{ marginTop: 12, display: 'flex', justifyContent: 'center' }}>
          <PWAInstallButton />
        </div>
        <p style={{ margin: '18px 0 6px', fontSize: 14, color: '#B7C2CF', lineHeight: 1.55 }}>
          Non-root Android HTTP/HTTPS proxy and pentest toolkit. A lightweight Burp Suite alternative.
        </p>

        <ul className="about-feat-grid">
          <li>
            <Shield size={17} color="var(--gold)" />
            <span>Browser, Proxy &amp; VPN</span>
          </li>
          <li>
            <Lock size={17} color="var(--gold)" />
            <span>HTTPS Intercept &amp; Replace</span>
          </li>
          <li>
            <Clock size={17} color="var(--gold)" />
            <span>History, Filter &amp; Sitemap</span>
          </li>
          <li>
            <ArrowLeftRight size={17} color="var(--gold)" />
            <span>Repeater &amp; Intruder Lite</span>
          </li>
          <li>
            <Code2 size={17} color="var(--gold)" />
            <span>Decoder, Comparer &amp; JWT</span>
          </li>
          <li>
            <LayoutGrid size={17} color="var(--gold)" />
            <span>Hub &amp; .t4x Store</span>
          </li>
          <li className="full">
            <Sparkles size={17} color="var(--gold)" />
            <span>AI Assistant</span>
          </li>
        </ul>
      </section>

      {/* Support Card matching video 00:13-00:15 */}
      <section className="about-box" style={{ textAlign: 'center' }}>
        <h2 style={{ margin: '0 0 8px', fontSize: 18 }}>Support T4xSuite</h2>
        <p style={{ margin: '0 0 18px', fontSize: 13.5, color: '#B7C2CF', lineHeight: 1.55 }}>
          If T4xSuite helps your work, star it on GitHub or chip in with a donation. It helps more people find the app and keeps development going.
        </p>
        <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 11 }}>
          <a
            href="https://tausifzaman.online/support"
            target="_blank"
            rel="noopener noreferrer"
            className="btn-glass btn-gold-outline"
            style={{ minWidth: 180, padding: '12px 24px', textDecoration: 'none', color: 'var(--text)' }}
          >
            <Heart size={16} fill="var(--gold)" color="var(--gold)" /> Donate
          </a>
          <a
            href="https://github.com/tausifzaman/T4xSuite"
            target="_blank"
            rel="noopener noreferrer"
            className="btn-glass btn-gold-outline"
            style={{ minWidth: 180, padding: '12px 24px', textDecoration: 'none', color: 'var(--text)' }}
          >
            <Star size={16} fill="var(--gold)" color="var(--gold)" /> Star on GitHub
          </a>
        </div>
        <div style={{ marginTop: 14, fontSize: 12, color: 'var(--gold)' }}>
          github.com/tausifzaman/T4xSuite
        </div>
      </section>

      {/* Developer Card matching video 00:16-00:18 */}
      <section className="about-box" style={{ textAlign: 'center', padding: '32px 18px 26px' }}>
        <div className="about-avatar-ring">
          <img src="/assets/pic.jpg" alt="Tausif Zaman" />
        </div>
        <div className="about-eyebrow" style={{ marginBottom: 8 }}>
          THE DEVELOPER
        </div>
        <h2
          style={{
            margin: '0 0 8px',
            fontSize: 32,
            fontWeight: 800,
            background: 'linear-gradient(100deg,#fff,#f3dfa8,#d6b56d,#fff)',
            WebkitBackgroundClip: 'text',
            backgroundClip: 'text',
            color: 'transparent',
          }}
        >
          Tausif Zaman
        </h2>
        <p style={{ margin: '0 0 4px', fontSize: 13.5, color: 'var(--text)' }}>
          Developer · Security Researcher · Tool Builder
        </p>
        <p style={{ margin: '0 0 20px', fontSize: 13, color: 'var(--gold)' }}>
          Founder, T4X Protection
        </p>
        <div className="row" style={{ justifyContent: 'center', gap: 9 }}>
          {[
            ['Website', 'https://tausifzaman.online'],
            ['GitHub', 'https://github.com/tausifzaman'],
            ['Instagram', 'https://instagram.com/_tausif_zaman'],
            ['Facebook', 'https://facebook.com/tausif.zaman.official'],
            ['X', 'https://x.com/Tausif_Zaman_'],
          ].map(([label, href]) => (
            <a
              key={label}
              href={href}
              target="_blank"
              rel="noopener noreferrer"
              className="btn-glass"
              style={{
                padding: '8px 14px',
                borderColor: 'rgba(214,181,109,0.28)',
                textDecoration: 'none',
                fontSize: 12.5,
              }}
            >
              <Globe size={13} color="var(--gold)" /> {label}
            </a>
          ))}
        </div>
      </section>

      {/* Tutorial Card matching video 00:18 */}
      <section className="about-box">
        <h2 style={{ margin: '0 0 16px', fontSize: 17 }}>Tutorial: Set up HTTPS interception</h2>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          <div style={{ display: 'flex', gap: 12 }}>
            <div className="about-step-num">1</div>
            <div style={{ fontSize: 13, color: '#B7C2CF', lineHeight: 1.55 }}>
              <strong style={{ color: 'var(--text)' }}>Generate the CA.</strong> Open the Proxy tab and tap “Generate CA”.
            </div>
          </div>
          <div style={{ display: 'flex', gap: 12 }}>
            <div className="about-step-num">2</div>
            <div style={{ fontSize: 13, color: '#B7C2CF', lineHeight: 1.55 }}>
              <strong style={{ color: 'var(--text)' }}>Install the certificate.</strong> Open Settings &gt; Security &amp; privacy &gt; Encryption &amp; credentials &gt; Install a certificate &gt; CA certificate, and choose the <code style={{ color: 'var(--gold)' }}>.crt</code> file from <strong>Download/T4X-SUITE</strong>.
            </div>
          </div>
          <div style={{ display: 'flex', gap: 12 }}>
            <div className="about-step-num">3</div>
            <div style={{ fontSize: 13, color: '#B7C2CF', lineHeight: 1.55 }}>
              <strong style={{ color: 'var(--text)' }}>Start intercepting.</strong> In Proxy &gt; Config, toggle HTTPS Inspection ON, then tap Start proxy and browse.
            </div>
          </div>
        </div>
      </section>
    </div>
  );
};
