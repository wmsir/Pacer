/**
 * 动态实名水印指令 (可配置显隐与透明度)
 *
 * 用于在页面元素上铺满防删除的斜向半透明水印。
 * 水印内容通过解析 localStorage 中的 JWT Token 获取（格式：真实姓名_身份证后四位）。
 * 支持从 localStorage 读取透明度/显隐配置，并支持全局事件即时热更新。
 */
import type { Directive, DirectiveBinding } from 'vue';
import { jwtDecode } from 'jwt-decode';

/**
 * 解析后的 JWT Token 数据结构
 */
interface DecodedToken {
  sub: string; // 身份证号码
  realName: string; // 真实姓名
  exp: number; // 过期时间
}

/**
 * 获取当前水印配置
 */
export const getWatermarkConfig = () => {
  const enabledStr = localStorage.getItem('wm_watermark_enabled');
  const enabled = enabledStr === null ? true : enabledStr === 'true';
  const opacityStr = localStorage.getItem('wm_watermark_opacity');
  const opacity = opacityStr ? parseFloat(opacityStr) : 0.16;
  const customText = localStorage.getItem('wm_watermark_custom_text') || '';
  return { enabled, opacity, customText };
};

/**
 * 核心水印绘制和挂载逻辑
 *
 * @param el 挂载水印的目标 DOM 元素
 * @param _binding Vue 指令绑定对象
 */
const addWatermark = (el: HTMLElement, _binding?: DirectiveBinding) => {
  const config = getWatermarkConfig();
  // 每次重绘前断开上一次的防篡改监听，避免切页重绘后监听器越积越多
  (el as any).__wmdbObserver__?.disconnect();
  (el as any).__wmdbObserver__ = null;
  (el as any).__updateWatermark__ = () => addWatermark(el, _binding);

  const token = localStorage.getItem('wmdb_token');

  // 未登录时没有可追溯的身份，不铺水印（登录页保持干净）
  if (!config.enabled || config.opacity <= 0 || !token) {
    el.style.backgroundImage = 'none';
    el.style.display = 'none';
    return;
  }

  let watermarkText = '稳骥 PacerSQL 安全审计';

  if (token) {
    try {
      const decoded = jwtDecode<DecodedToken>(token);
      const realName = decoded.realName || '未知用户';
      const idCard = decoded.sub || '000000000000000000';
      const lastFour = idCard.slice(-4);
      watermarkText = `${realName}_${lastFour}`;
    } catch (e) {
      console.error('Failed to decode JWT for watermark', e);
    }
  }

  if (config.customText && config.customText.trim()) {
    watermarkText = `${watermarkText} · ${config.customText.trim()}`;
  }

  // Create canvas to draw text
  const canvas = document.createElement('canvas');
  canvas.width = 280;
  canvas.height = 160;

  const ctx = canvas.getContext('2d');
  if (ctx) {
    ctx.rotate((-20 * Math.PI) / 180);
    ctx.font = '15px "PingFang SC", "Microsoft YaHei", sans-serif';
    ctx.fillStyle = `rgba(160, 160, 160, ${config.opacity})`;
    ctx.textAlign = 'left';
    ctx.textBaseline = 'middle';
    ctx.fillText(watermarkText, canvas.width / 8, canvas.height / 2);
  }

  // Set as background
  const base64Url = canvas.toDataURL('image/png');
  const expectedBg = `url("${base64Url}")`;
  const observerOptions: MutationObserverInit = { attributes: true, attributeFilter: ['style', 'class'] };

  const applyWatermarkStyles = () => {
    if (!el.style.backgroundImage || !el.style.backgroundImage.includes(base64Url)) {
      el.style.backgroundImage = expectedBg;
    }
    if (el.style.backgroundRepeat !== 'repeat') el.style.backgroundRepeat = 'repeat';
    if (el.style.pointerEvents !== 'none') el.style.pointerEvents = 'none';
    if (el.style.position !== 'absolute') el.style.position = 'absolute';
    if (el.style.top !== '0px') el.style.top = '0';
    if (el.style.left !== '0px') el.style.left = '0';
    if (el.style.width !== '100%') el.style.width = '100%';
    if (el.style.height !== '100%') el.style.height = '100%';
    if (el.style.zIndex !== '9999') el.style.zIndex = '9999';
    if (el.style.display !== 'block') el.style.display = 'block';
    if (el.style.visibility !== 'visible') el.style.visibility = 'visible';
    if (el.style.opacity !== '1') el.style.opacity = '1';
  };

  applyWatermarkStyles();

  // Anti-tamper using MutationObserver (disconnect before mutating to prevent infinite self-trigger loops)
  let reapplying = false;
  const observer = new MutationObserver((mutations) => {
    if (reapplying) return;
    const hasAttrChange = mutations.some(
      (m) => m.type === 'attributes' && (m.attributeName === 'style' || m.attributeName === 'class'),
    );
    if (!hasAttrChange) return;

    const curConfig = getWatermarkConfig();
    if (!curConfig.enabled || curConfig.opacity <= 0) return;

    const styleTampered =
      !el.style.backgroundImage ||
      !el.style.backgroundImage.includes(base64Url) ||
      el.style.display !== 'block' ||
      el.style.visibility !== 'visible' ||
      el.style.opacity !== '1' ||
      el.style.zIndex !== '9999' ||
      el.style.pointerEvents !== 'none' ||
      !el.classList.contains('wmdb-watermark-layer');

    if (!styleTampered) return;

    reapplying = true;
    observer.disconnect();
    try {
      if (!el.classList.contains('wmdb-watermark-layer')) {
        el.classList.add('wmdb-watermark-layer');
      }
      applyWatermarkStyles();
    } finally {
      reapplying = false;
      if ((el as any).__wmdbObserver__ === observer && el.isConnected) {
        observer.observe(el, observerOptions);
      }
    }
  });

  observer.observe(el, observerOptions);
  (el as any).__wmdbObserver__ = observer;
};

// 全局监听水印配置变更事件
if (typeof window !== 'undefined') {
  window.addEventListener('wm-watermark-update', () => {
    const list = document.querySelectorAll('.wmdb-watermark-layer');
    list.forEach((layer) => {
      const updateFn = (layer as any).__updateWatermark__;
      if (typeof updateFn === 'function') {
        updateFn();
      }
    });
  });
}

/**
 * 暴露给 Vue 的自定义指令对象
 */
export const watermark: Directive = {
  mounted(el, binding) {
    const container = el as HTMLElement;
    container.style.position = container.style.position || 'relative';

    const watermarkDiv = document.createElement('div');
    watermarkDiv.className = 'wmdb-watermark-layer';
    addWatermark(watermarkDiv, binding);
    container.appendChild(watermarkDiv);

    (container as any).__watermarkDiv__ = watermarkDiv;
  },
  unmounted(el) {
    const container = el as any;
    const wmDiv = container.__watermarkDiv__;
    if (wmDiv) {
      const observer = wmDiv.__wmdbObserver__;
      if (observer) {
        observer.disconnect();
        wmDiv.__wmdbObserver__ = null;
      }
      wmDiv.__updateWatermark__ = null;
      if (wmDiv.parentNode) {
        wmDiv.parentNode.removeChild(wmDiv);
      }
      container.__watermarkDiv__ = null;
    }
  }
};
