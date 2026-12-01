import { AbilityConstant, UIAbility, Want } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { window } from '@kit.ArkUI';
import { HarmonyRuntimeHolder } from '../bridge/HarmonyBridge';

const DOMAIN = 0x0000;
const TAG = 'PacerAbility';

export default class EntryAbility extends UIAbility {
  private captureIncomingFile(want: Want): void {
    const uri = want.uri;
    if (typeof uri === 'string' && uri.trim().length > 0) {
      HarmonyRuntimeHolder.setPendingFileUri(uri.trim());
    }
  }

  onCreate(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    HarmonyRuntimeHolder.setContext(this.context);
    this.captureIncomingFile(want);
    hilog.info(DOMAIN, TAG, 'Pacer HarmonyOS EntryAbility onCreate (deviceType=%{public}s)', deviceInfo.deviceType);
  }

  onNewWant(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    this.captureIncomingFile(want);
    HarmonyRuntimeHolder.notifyOpenFile();
    hilog.info(DOMAIN, TAG, 'Pacer HarmonyOS EntryAbility onNewWant');
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.getMainWindow().then((win: window.Window) => {
      HarmonyRuntimeHolder.setMainWindow(win);
      try {
        if (deviceInfo.deviceType === '2in1' || deviceInfo.deviceType === 'tablet') {
          win.setWindowTitle('稳骥 PacerSQL').catch(() => {});
        }
        if (deviceInfo.deviceType === '2in1') {
          win.resize(1360, 860).catch(() => {});
        }
      } catch {
        // 忽略受限窗口模式下的调用异常
      }
    }).catch(() => {});

    windowStage.loadContent('pages/Index', (err) => {
      if (err.code) {
        hilog.error(DOMAIN, TAG, 'Failed to load Index: %{public}s', JSON.stringify(err));
      }
    });
  }
}
