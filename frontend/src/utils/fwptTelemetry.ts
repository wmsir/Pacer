const FWPT_DEVICE_PING_URL = 'https://fwpt.cn/api/v1/inquiry/device-ping';
const DEVICE_ID_KEY = 'fwpt_device_id';
const OPTOUT_KEY = 'fwpt_telemetry_optout';
const HEARTBEAT_MS = 30 * 60 * 1000;

/**
 * 匿名使用统计默认关闭：只有构建时设置 VITE_FWPT_TELEMETRY=on 才会上报，
 * 交付给客户的私有化版本不会向外部服务发送任何数据。上报内容见 docs/PRIVACY.md。
 */
export const FWPT_TELEMETRY_ENABLED = import.meta.env.VITE_FWPT_TELEMETRY === 'on';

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

function detectOs(): string {
  const ua = typeof navigator !== 'undefined' ? navigator.userAgent : '';
  if (/OpenHarmony|HarmonyOS/i.test(ua)) return 'harmonyos';
  if (/Android/i.test(ua)) return 'android';
  if (/iPhone|iPad|iPod/i.test(ua)) return 'ios';
  if (/Windows/i.test(ua)) return 'windows';
  if (/Macintosh|Mac OS/i.test(ua)) return 'macos';
  if (/Linux/i.test(ua)) return 'linux';
  return 'web';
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
        appVersion: '1.0.5',
        os: detectOs(),
        channel: 'web',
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
  if (!FWPT_TELEMETRY_ENABLED || started || typeof window === 'undefined') return;
  started = true;
  window.setTimeout(() => void sendPing(), 2500);
  window.setInterval(() => void sendPing(), HEARTBEAT_MS);
}
