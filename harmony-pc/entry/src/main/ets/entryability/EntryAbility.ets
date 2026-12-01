import { AbilityConstant, UIAbility, Want } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { display, window } from '@kit.ArkUI';
import { HarmonyRuntimeHolder } from '../bridge/HarmonyBridge';

const DOMAIN = 0x0000;
const TAG = 'PacerAbility';

export default class EntryAbility extends UIAbility {
  private isSafeExternalFileUri(uri: string): boolean {
    const trimmed = uri.trim();
    if (!trimmed || !trimmed.startsWith('file://') || /[\u0000-\u001f\u007f]/.test(trimmed)) {
      return false;
    }
    const lower = trimmed.toLowerCase();
    if (lower.includes('..') || lower.includes('/data/storage/')) {
      return false;
    }
    const filesDir = this.context.filesDir ? this.context.filesDir.toLowerCase() : '';
    const cacheDir = this.context.cacheDir ? this.context.cacheDir.toLowerCase() : '';
    if ((filesDir && lower.includes(filesDir)) || (cacheDir && lower.includes(cacheDir))) {
      return false;
    }
    return true;
  }

  private captureIncomingFile(want: Want): boolean {
    const uri = want.uri;
    if (typeof uri === 'string' && this.isSafeExternalFileUri(uri)) {
      HarmonyRuntimeHolder.setPendingFileUri(uri.trim());
      return true;
    }
    return false;
  }

  onCreate(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    HarmonyRuntimeHolder.setContext(this.context);
    this.captureIncomingFile(want);
    hilog.info(DOMAIN, TAG, 'Pacer HarmonyOS EntryAbility onCreate (deviceType=%{public}s)', deviceInfo.deviceType);
  }

  onNewWant(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    if (this.captureIncomingFile(want)) {
      HarmonyRuntimeHolder.notifyOpenFile();
    }
    hilog.info(DOMAIN, TAG, 'Pacer HarmonyOS EntryAbility onNewWant');
  }

  onDestroy(): void {
    HarmonyRuntimeHolder.clearRuntimeRefs();
    hilog.info(DOMAIN, TAG, 'Pacer HarmonyOS EntryAbility onDestroy');
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.getMainWindow().then((win: window.Window) => {
      HarmonyRuntimeHolder.setMainWindow(win);
      try {
        if (deviceInfo.deviceType === '2in1' || deviceInfo.deviceType === 'tablet') {
          win.setWindowTitle('稳骥 PacerSQL').catch(() => {});
        }
        if (deviceInfo.deviceType === '2in1') {
          let targetW = 1360;
          let targetH = 860;
          try {
            const disp = display.getDefaultDisplaySync();
            const density = disp.densityPixels > 0 ? disp.densityPixels : 1;
            const maxW = Math.floor(disp.width * 0.92);
            const maxH = Math.floor(disp.height * 0.90);
            targetW = Math.min(Math.round(1360 * density), maxW > 0 ? maxW : Math.round(1360 * density));
            targetH = Math.min(Math.round(860 * density), maxH > 0 ? maxH : Math.round(860 * density));
          } catch {
            // fallback to default pixel dimensions
          }
          win.resize(targetW, targetH).catch(() => {});
        }
      } catch {
        // 忽略受限窗口模式下的调用异常
      }
    }).catch(() => {});

    windowStage.loadContent('pages/Index', (err) => {
      if (err.code) {
        hilog.error(DOMAIN, TAG, 'Failed to load Index: %{public}d', err.code);
      }
    });
  }
}
