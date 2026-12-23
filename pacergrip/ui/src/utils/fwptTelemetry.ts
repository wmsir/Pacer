import pkg from '../../package.json';

const FWPT_DEVICE_PING_URL = 'https://fwpt.cn/api/v1/inquiry/device-ping';
const APP_VERSION = pkg.version || '0.10.15';
const DEVICE_ID_KEY = 'fwpt_device_id';
const OPTOUT_KEY = 'fwpt_telemetry_optout';
const HEARTBEAT_MS = 30 * 60 * 1000;

function randomHex32(): string {
  const bytes = new Uint8Array(16);
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(bytes);
  } else {
    for (let i = 0; i < bytes.length; i++) bytes[i] = Math.floor(Math.random() * 256);
  }
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

function getOrCreateDeviceId(): string {
  try {
    const existing = localStorage.getItem(DEVICE_ID_KEY);
    if (existing && /^[a-zA-Z0-9._:-]{8,64}$/.test(existing)) return existing;
    const fresh = randomHex32();
    localStorage.setItem(DEVICE_ID_KEY, fresh);
    return fresh;
  } catch {
    return randomHex32();
  }
}

function isHarmony(): boolean {
  const ua = typeof navigator !== 'undefined' ? navigator.userAgent : '';
  return /OpenHarmony|HarmonyOS/i.test(ua) || Boolean((window as unknown as Record<string, unknown>).__PACER_OHOS__);
}

function detectOs(): string {
  if (isHarmony()) return 'harmonyos';
  const ua = typeof navigator !== 'undefined' ? navigator.userAgent : '';
  if (/Windows/i.test(ua)) return 'windows';
  if (/Macintosh|Mac OS/i.test(ua)) return 'macos';
  if (/Linux/i.test(ua)) return 'linux';
  return 'desktop';
}

function detectChannel(): string {
  if (isHarmony()) return 'harmonyos-ide';
  if (typeof window !== 'undefined' && '__TAURI_INTERNALS__' in window) return 'desktop-ide';
  return 'web-ide';
}

async function sendPing(): Promise<void> {
  try {
    if (localStorage.getItem(OPTOUT_KEY) === '1') return;
  } catch {
    // ignore
  }
  if (typeof fetch !== 'function') return;
  const ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
  const timer = ctrl ? window.setTimeout(() => ctrl.abort(), 5000) : null;
  try {
    await fetch(FWPT_DEVICE_PING_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        appKey: 'pacer',
        deviceId: getOrCreateDeviceId(),
        appVersion: APP_VERSION,
        os: detectOs(),
        channel: detectChannel(),
        locale: (typeof navigator !== 'undefined' ? navigator.language : '').slice(0, 24),
        screen:
          typeof window !== 'undefined' && window.screen
            ? `${window.screen.width}x${window.screen.height}`
            : '',
      }),
      keepalive: true,
      signal: ctrl?.signal,
    });
  } catch {
    // fail-open
  } finally {
    if (timer !== null) window.clearTimeout(timer);
  }
}

let started = false;

export function startFwptTelemetry(): void {
  if (started || typeof window === 'undefined') return;
  started = true;
  window.setTimeout(() => void sendPing(), 3000);
  window.setInterval(() => void sendPing(), HEARTBEAT_MS);
}
