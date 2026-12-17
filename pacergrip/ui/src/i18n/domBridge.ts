const ATTRS = ['placeholder', 'title', 'aria-label'] as const;
const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'TEXTAREA', 'CODE', 'PRE', 'SVG', 'NOSCRIPT']);
const SKIP_SELECTOR =
  '.cm-editor, .cm-content, .cm-scroller, .monaco-editor, table.dg-grid-fixed tbody, .grid-cell-text, .value-viewer-code, [data-i18n-skip]';

const origTextMap = new WeakMap<Text, string>();
const origAttrMap = new WeakMap<Element, Record<string, string>>();

let activePhrases: Record<string, string> = {};
let activeLocale = 'zh-CN';
let observer: MutationObserver | null = null;
let rafId: number | null = null;

function isSkippedElement(el: Element | null): boolean {
  if (!el) return true;
  if (SKIP_TAGS.has(el.tagName)) return true;
  if (el.hasAttribute('data-i18n-skip')) return true;
  if (typeof el.closest === 'function' && el.closest(SKIP_SELECTOR)) return true;
  return false;
}

function translateString(raw: string): string {
  if (!raw || activeLocale === 'zh-CN') return raw;
  const trimmed = raw.trim();
  if (!trimmed) return raw;
  const direct = activePhrases[trimmed];
  if (direct && direct !== trimmed) {
    return raw.replace(trimmed, direct);
  }
  return raw;
}

function processTextNode(node: Text): void {
  const parent = node.parentElement;
  if (!parent || isSkippedElement(parent)) return;
  const current = node.nodeValue ?? '';
  if (!origTextMap.has(node)) {
    origTextMap.set(node, current);
  }
  const orig = origTextMap.get(node) ?? current;
  const next = activeLocale === 'zh-CN' ? orig : translateString(orig);
  if (node.nodeValue !== next) {
    node.nodeValue = next;
  }
}

function processElementAttrs(el: Element): void {
  if (isSkippedElement(el)) return;
  let stored = origAttrMap.get(el);
  for (const attr of ATTRS) {
    const val = el.getAttribute(attr);
    if (val == null) continue;
    if (!stored) {
      stored = {};
      origAttrMap.set(el, stored);
    }
    if (!(attr in stored)) {
      stored[attr] = val;
    }
    const orig = stored[attr];
    const next = activeLocale === 'zh-CN' ? orig : translateString(orig);
    if (val !== next) {
      el.setAttribute(attr, next);
    }
  }
}

export function applyDomTranslations(root: Node | null = typeof document !== 'undefined' ? document.body : null): void {
  if (!root || typeof document === 'undefined' || typeof NodeFilter === 'undefined') return;
  if (root.nodeType === Node.ELEMENT_NODE) {
    processElementAttrs(root as Element);
  }
  const elWalker = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT);
  let curEl = elWalker.nextNode();
  while (curEl) {
    processElementAttrs(curEl as Element);
    curEl = elWalker.nextNode();
  }
  const textWalker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  let curText = textWalker.nextNode();
  while (curText) {
    processTextNode(curText as Text);
    curText = textWalker.nextNode();
  }
}

function scheduleApply(): void {
  if (typeof window === 'undefined') return;
  if (rafId !== null) return;
  rafId = window.requestAnimationFrame(() => {
    rafId = null;
    applyDomTranslations();
  });
}

export function syncDomLocale(locale: string, phrases: Record<string, string>): void {
  activeLocale = locale;
  activePhrases = phrases || {};
  if (typeof document === 'undefined') return;
  applyDomTranslations();
  if (!observer && typeof MutationObserver !== 'undefined' && document.body) {
    observer = new MutationObserver(() => {
      if (activeLocale !== 'zh-CN') {
        scheduleApply();
      }
    });
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      characterData: true,
    });
  }
}
