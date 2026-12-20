import { createApp } from 'vue';
import { getCurrentWindow } from '@tauri-apps/api/window';
import App from './App.vue';
import './styles/datagrip.css';
import { startFwptTelemetry } from './utils/fwptTelemetry';

function revealDesktopWindowAfterPaint(): void {
  if (typeof window === 'undefined' || !('__TAURI_INTERNALS__' in window)) return;
  const showNow = () => {
    void getCurrentWindow()
      .show()
      .catch(() => {});
  };
  if (typeof window.requestAnimationFrame === 'function') {
    window.requestAnimationFrame(() => {
      window.requestAnimationFrame(showNow);
    });
  } else {
    showNow();
  }
}

createApp(App).mount('#app');
revealDesktopWindowAfterPaint();
startFwptTelemetry();
