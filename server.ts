import express from 'express';
import fs from 'node:fs/promises';
import path from 'node:path';
import dns from 'node:dns/promises';
import net from 'node:net';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const isProd = process.env.NODE_ENV === 'production';
const PORT = Number(process.env.PORT) || 3000;
const PUBLIC_ASSETS = path.resolve(__dirname, 'public', 'assets');
const MAX_BODY_BYTES = 512 * 1024;
const MAX_REQ_BODY_BYTES = 128 * 1024;
const REQUEST_TIMEOUT_MS = 10_000;

function isPrivateIp(ip: string): boolean {
  if (net.isIPv4(ip)) {
    const parts = ip.split('.').map(Number);
    if (parts[0] === 0 || parts[0] === 10 || parts[0] === 127) return true;
    if (parts[0] === 169 && parts[1] === 254) return true;
    if (parts[0] === 172 && parts[1] >= 16 && parts[1] <= 31) return true;
    if (parts[0] === 192 && parts[1] === 168) return true;
    if (parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127) return true;
    return false;
  }
  const lower = ip.toLowerCase();
  if (lower === '::1' || lower === '::' || lower.startsWith('fc') || lower.startsWith('fd') || lower.startsWith('fe80')) {
    return true;
  }
  if (lower.startsWith('::ffff:')) {
    return isPrivateIp(lower.slice(7));
  }
  return false;
}

async function validateExternalUrl(rawUrl: string): Promise<URL> {
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    throw new Error('Invalid URL format.');
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('Only http:// and https:// URLs are permitted.');
  }
  const host = parsed.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  if (!host || host === 'localhost' || host.endsWith('.local') || host.endsWith('.internal')) {
    throw new Error('Requests to loopback or local hosts are blocked in the web sandbox.');
  }
  if (net.isIP(host)) {
    if (isPrivateIp(host)) {
      throw new Error('Requests to private or loopback IP ranges are blocked.');
    }
    return parsed;
  }
  try {
    const records = await dns.lookup(host, { all: true });
    if (records.some((r) => isPrivateIp(r.address))) {
      throw new Error('Resolved target points to a private or loopback IP address.');
    }
  } catch (err) {
    if (err instanceof Error && err.message.includes('blocked')) throw err;
    // Allow DNS failure to surface cleanly during fetch
  }
  return parsed;
}

function validApexDomain(value: string): boolean {
  return (
    value.length >= 3 &&
    value.length <= 253 &&
    value.includes('.') &&
    !/^[0-9.]+$/.test(value) &&
    value.split('.').every((label) => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label))
  );
}

async function readT4xDir(dir: string): Promise<Record<string, unknown>[]> {
  const out: Record<string, unknown>[] = [];
  let entries: string[];
  try {
    entries = await fs.readdir(dir);
  } catch {
    return out;
  }
  for (const name of entries.sort()) {
    if (!name.endsWith('.t4x')) continue;
    try {
      const text = await fs.readFile(path.join(dir, name), 'utf8');
      const parsed = JSON.parse(text) as Record<string, unknown>;
      if (parsed && parsed.schema === 't4x-module-v1') {
        out.push({ ...parsed, builtIn: true });
      }
    } catch {
      // Skip invalid module files
    }
  }
  return out;
}

async function startServer() {
  const app = express();
  app.use(express.json({ limit: '1mb' }));

  app.get('/api/health', (_req, res) => {
    res.json({ ok: true, name: 'T4xSuite', version: '1.6.0', runtime: 'node-web' });
  });

  app.get('/api/demo-har', async (_req, res) => {
    try {
      const data = await fs.readFile(path.join(PUBLIC_ASSETS, 'demo.har'), 'utf8');
      res.type('application/json').send(data);
    } catch {
      res.status(404).json({ error: 'Demo HAR asset not found.' });
    }
  });

  app.get('/api/hub/builtin', async (_req, res) => {
    const hubRoot = path.join(PUBLIC_ASSETS, 'hub');
    const [tools, payloads, wiki] = await Promise.all([
      readT4xDir(path.join(hubRoot, 'tools')),
      readT4xDir(path.join(hubRoot, 'payloads')),
      readT4xDir(path.join(hubRoot, 'wiki')),
    ]);
    res.json({ modules: [...tools, ...payloads, ...wiki] });
  });

  app.get('/api/hub/store', async (_req, res) => {
    try {
      const text = await fs.readFile(path.join(PUBLIC_ASSETS, 'store', 'index.json'), 'utf8');
      const index = JSON.parse(text);
      res.json({ source: 'local-mirror', baseUrl: 'https://raw.githubusercontent.com/tausifzaman/T4xSuite/main/store', modules: index });
    } catch {
      res.json({ source: 'empty', modules: [] });
    }
  });

  app.get('/api/hub/store/module', async (req, res) => {
    const rel = typeof req.query.path === 'string' ? req.query.path.trim() : '';
    if (!rel || !/^[a-zA-Z0-9._/-]+\.t4x$/.test(rel) || rel.includes('..') || rel.startsWith('/')) {
      res.status(400).json({ error: 'Invalid module path.' });
      return;
    }
    const storeRoot = path.resolve(PUBLIC_ASSETS, 'store');
    const target = path.resolve(storeRoot, rel);
    if (!target.startsWith(storeRoot + path.sep)) {
      res.status(403).json({ error: 'Forbidden module path.' });
      return;
    }
    try {
      const text = await fs.readFile(target, 'utf8');
      res.type('application/json').send(text);
    } catch {
      res.status(404).json({ error: 'Store module not found.' });
    }
  });

  app.post('/api/http/send', async (req, res) => {
    const { method = 'GET', url = '', headers = {}, body = '' } = req.body ?? {};
    const safeMethod = String(method).toUpperCase().trim();
    if (!/^[A-Z]{2,12}$/.test(safeMethod) || safeMethod === 'CONNECT') {
      res.status(400).json({ error: 'Unsupported HTTP method.' });
      return;
    }
    const bodyStr = typeof body === 'string' ? body : '';
    if (Buffer.byteLength(bodyStr, 'utf8') > MAX_REQ_BODY_BYTES) {
      res.status(413).json({ error: 'Request body exceeds 128 KiB limit.' });
      return;
    }

    let target: URL;
    try {
      target = await validateExternalUrl(String(url));
    } catch (err) {
      res.status(400).json({ error: err instanceof Error ? err.message : 'Invalid target URL.' });
      return;
    }

    const reqHeaders = new Headers();
    const blocked = new Set(['host', 'content-length', 'connection', 'transfer-encoding', 'accept-encoding']);
    if (headers && typeof headers === 'object') {
      for (const [k, v] of Object.entries(headers as Record<string, unknown>)) {
        const key = String(k).trim();
        if (!key || blocked.has(key.toLowerCase())) continue;
        if (!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(key)) continue;
        reqHeaders.set(key, String(v ?? '').replace(/[\r\n]/g, ''));
      }
    }
    if (!reqHeaders.has('user-agent')) {
      reqHeaders.set('User-Agent', 'T4xSuite-Web/1.6.0');
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
    const started = Date.now();
    try {
      const hasBody = !['GET', 'HEAD'].includes(safeMethod) && bodyStr.length > 0;
      const upstream = await fetch(target.href, {
        method: safeMethod,
        headers: reqHeaders,
        body: hasBody ? bodyStr : undefined,
        redirect: 'manual',
        signal: controller.signal,
      });

      const reader = upstream.body?.getReader();
      const chunks: Uint8Array[] = [];
      let total = 0;
      let truncated = false;
      if (reader) {
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          if (!value) continue;
          if (total + value.byteLength > MAX_BODY_BYTES) {
            chunks.push(value.subarray(0, MAX_BODY_BYTES - total));
            total = MAX_BODY_BYTES;
            truncated = true;
            await reader.cancel();
            break;
          }
          chunks.push(value);
          total += value.byteLength;
        }
      }
      const rawBuf = Buffer.concat(chunks);
      const elapsedMs = Date.now() - started;
      const respHeaders: Array<{ name: string; value: string }> = [];
      upstream.headers.forEach((val, key) => {
        respHeaders.push({ name: key, value: val });
      });

      res.json({
        ok: true,
        status: upstream.status,
        statusText: upstream.statusText || '',
        url: target.href,
        elapsedMs,
        sizeBytes: total,
        truncated,
        headers: respHeaders,
        contentType: upstream.headers.get('content-type') || '',
        body: rawBuf.toString('utf8'),
        bodyBase64: rawBuf.toString('base64'),
      });
    } catch (err) {
      const msg =
        err instanceof Error && err.name === 'AbortError'
          ? 'Request timed out after 10 seconds.'
          : err instanceof Error
            ? err.message
            : 'Network request failed.';
      res.status(502).json({ ok: false, error: msg, elapsedMs: Date.now() - started });
    } finally {
      clearTimeout(timer);
    }
  });

  app.get('/api/crt', async (req, res) => {
    const domain = String(req.query.domain || '').trim().toLowerCase().replace(/\.$/, '');
    if (!validApexDomain(domain)) {
      res.status(400).json({ ok: false, error: 'Enter a valid apex domain such as example.com.' });
      return;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 12_000);
    try {
      const upstream = await fetch(`https://crt.sh/?q=%25.${encodeURIComponent(domain)}&output=json`, {
        headers: { 'User-Agent': 'T4xSuite-Web/1.6.0', Accept: 'application/json' },
        signal: controller.signal,
      });
      if (!upstream.ok) {
        res.status(502).json({ ok: false, error: `Certificate transparency source returned HTTP ${upstream.status}.` });
        return;
      }
      const rows = (await upstream.json()) as Array<{ name_value?: string; common_name?: string }>;
      const names = new Set<string>();
      for (const row of rows) {
        const candidates = [row.common_name, ...(row.name_value ? row.name_value.split(/\r?\n/) : [])];
        for (const raw of candidates) {
          if (!raw) continue;
          const clean = raw.trim().toLowerCase().replace(/^\*\./, '').replace(/\.$/, '');
          if (validApexDomain(clean) && (clean === domain || clean.endsWith('.' + domain))) {
            names.add(clean);
          }
          if (names.size >= 5000) break;
        }
        if (names.size >= 5000) break;
      }
      const subdomains = Array.from(names).sort();
      res.json({ ok: true, domain, count: subdomains.length, truncated: names.size >= 5000, subdomains });
    } catch (err) {
      res.status(502).json({
        ok: false,
        error: err instanceof Error && err.name === 'AbortError' ? 'Certificate lookup timed out.' : 'Unable to reach certificate log service.',
      });
    } finally {
      clearTimeout(timer);
    }
  });

  if (isProd) {
    const distDir = path.resolve(__dirname, 'dist');
    app.use(express.static(distDir));
    app.get('*', (_req, res) => {
      res.sendFile(path.join(distDir, 'index.html'));
    });
  } else {
    const { createServer } = await import('vite');
    const vite = await createServer({
      server: { middlewareMode: true, host: '0.0.0.0', port: PORT, hmr: false, ws: false },
      appType: 'spa',
    });
    app.get('/@vite/client', async (_req, res, next) => {
      try {
        const result = await vite.transformRequest('/@vite/client');
        if (!result) return next();
        const patched = result.code
          .replace(
            /transport\.connect\(createHMRHandler\(handleMessage\)\);?/g,
            '/* HMR WebSocket disabled in preview environment */'
          )
          .replace(
            /throw new Error\("send was called before connect"\);?/g,
            'return;'
          )
          .replace(
            /throw new Error\("invoke was called before connect"\);?/g,
            'return;'
          );
        res.setHeader('Cache-Control', 'no-store');
        res.type('application/javascript').send(patched);
      } catch (err) {
        next(err);
      }
    });
    app.use(vite.middlewares);
  }

  app.listen(PORT, '0.0.0.0', () => {
    console.log(`T4xSuite web workbench listening on http://0.0.0.0:${PORT}`);
  });
}

startServer().catch((err) => {
  console.error('Failed to start T4xSuite server:', err);
  process.exit(1);
});
