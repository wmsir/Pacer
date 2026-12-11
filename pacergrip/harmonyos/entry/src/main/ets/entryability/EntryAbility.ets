import { AbilityConstant, UIAbility, Want } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { display, window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import {
  applyWindowTheme,
  clearRuntimeRefs,
  isSafeExternalFileUri,
  ohosHostState,
  readPrivacyAccepted,
  stageIncomingWantUri
} from '../common/OhosHostState';

const DOMAIN = 0x0000;
const TAG = 'PacerAbility';

export default class EntryAbility extends UIAbility {
  private captureIncomingFile(want: Want): void {
    const uri: string | undefined = want.uri;
    if (typeof uri !== 'string' || !isSafeExternalFileUri(this.context, uri)) {
      return;
    }
    const cleanUri: string = uri.trim();
    if (readPrivacyAccepted(this.context)) {
      stageIncomingWantUri(this.context, cleanUri);
    } else {
      ohosHostState.pendingWantUri = cleanUri;
    }
  }

  onCreate(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    ohosHostState.mainContext = this.context;
    this.captureIncomingFile(want);
    hilog.info(DOMAIN, TAG, 'Pacer EntryAbility onCreate (deviceType=%{public}s)', deviceInfo.deviceType);
  }

  onNewWant(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    ohosHostState.mainContext = this.context;
    this.captureIncomingFile(want);
    hilog.info(DOMAIN, TAG, 'Pacer EntryAbility onNewWant');
  }

  onDestroy(): void {
    clearRuntimeRefs();
    hilog.info(DOMAIN, TAG, 'Pacer EntryAbility onDestroy');
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    ohosHostState.mainContext = this.context;
    windowStage.getMainWindow().then((win: window.Window) => {
      ohosHostState.mainWindow = win;
      try {
        win.setWindowLayoutFullScreen(false).catch(() => {});
        applyWindowTheme(win, ohosHostState.currentTheme);
        if (deviceInfo.deviceType === '2in1' || deviceInfo.deviceType === 'tablet') {
          win.setWindowTitle('Pacer — 原生数据库 IDE').catch(() => {});
        }
        if (deviceInfo.deviceType === '2in1') {
          let targetW: number = 1380;
          let targetH: number = 880;
          try {
            const disp: display.Display = display.getDefaultDisplaySync();
            const density: number = disp.densityPixels > 0 ? disp.densityPixels : 1;
            const maxW: number = Math.floor(disp.width * 0.92);
            const maxH: number = Math.floor(disp.height * 0.90);
            const scaledW: number = Math.round(1380 * density);
            const scaledH: number = Math.round(880 * density);
            targetW = maxW > 0 ? Math.min(scaledW, maxW) : scaledW;
            targetH = maxH > 0 ? Math.min(scaledH, maxH) : scaledH;
          } catch {
            // Fallback to default dimensions
          }
          win.resize(targetW, targetH).catch(() => {});
        }
      } catch {
        // Ignore on devices restricting window customization
      }
    }).catch(() => {});

    windowStage.loadContent('pages/Index', (err) => {
      if (err && err.code) {
        hilog.error(DOMAIN, TAG, 'Failed to load Index: %{public}d', err.code);
      }
    });
  }
}
