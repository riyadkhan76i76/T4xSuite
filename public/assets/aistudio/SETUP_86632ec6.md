# T4xSuite Tag Tab + Auto Clicker Kit

Drop-in setup guide for mounting the floating **TagOverlay** system (`Tags | Files | Auto | Scan`) in any React + Vite + Tailwind CSS app.

## 1. Included Files

| Kit File | Destination in Your App | Purpose |
| --- | --- | --- |
| `TagOverlay.tsx` | `src/components/TagOverlay.tsx` | Floating Tag panel, 2–3 round monitor, visual button/X,Y picker, sub-1ms locked clicker, file analyzer |
| `roundTagFinder.ts` | `src/lib/roundTagFinder.ts` | Consecutive-round segmentation (`2R`/`3R`), once-per-round & pre-crash tag discovery |
| `httpTools.ts` | `src/lib/httpTools.ts` | `exchangeToRawRequest` and `tryPrettyFormat` helpers used by `TagOverlay.tsx` |
| `types.ts` | `src/types.ts` | `TrafficExchange`, `HttpHeader`, and `MatchReplaceRule` TypeScript types |

## 2. Install Required Dependency

```bash
npm install lucide-react
```

(Requires React 18+, TypeScript, and Tailwind CSS v3/v4.)

## 3. Mount in Your App

```tsx
import { TagOverlay } from './components/TagOverlay';
import type { TrafficExchange } from './types';

export function App() {
  const exchanges: TrafficExchange[] = []; // feed your captured HTTP/WS entries here

  return (
    <>
      {/* Your existing app UI */}
      <TagOverlay
        exchanges={exchanges}
        onSendToRepeater={(raw, scheme, title) => {
          console.log('Send to repeater:', { scheme, title, raw });
        }}
      />
    </>
  );
}
```

## 4. Direct Sub-1ms Trigger Bridge (Zero React Re-render Wait)

Dispatch a signal straight from your WebSocket, `fetch`, or game event listener:

```ts
// Event-based trigger
window.dispatchEvent(
  new CustomEvent('t4x:tag-signal', {
    detail: { text: 'round_crash_pre', resetRound: false },
  })
);

// Direct JS API exposed by TagOverlay
window.__t4xClicker?.trigger('round_crash_pre'); // match against enabled rules & click
window.__t4xClicker?.click();                    // fire locked button immediately
window.__t4xClicker?.resetRound();               // unlock 1x/R latch for next round
window.__t4xClicker?.status();                   // inspect armed/locked/target state
```
