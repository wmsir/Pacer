const ATTRS = ['placeholder', 'title', 'aria-label'] as const
const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'TEXTAREA', 'CODE', 'PRE', 'SVG', 'NOSCRIPT'])
const SKIP_SELECTOR =
  '.monaco-editor, .pacer-sql-code, .el-table__body, .el-select-dropdown__item[data-i18n-skip], [data-i18n-skip]'

const origTextMap = new WeakMap<Text, string>()
const origAttrMap = new WeakMap<Element, Record<string, string>>()

let activePhrases: Record<string, string> = {}
let activeLocale = 'zh-CN'
let hasTranslatedDom = false
let observer: MutationObserver | null = null
let rafId: number | null = null
const pendingRoots = new Set<Node>()
let pendingFullScan = false

function isSkippedElement(el: Element | null): boolean {
  if (!el) return true
  if (SKIP_TAGS.has(el.tagName)) return true
  if (el.hasAttribute('data-i18n-skip')) return true
  if (typeof el.closest === 'function' && el.closest(SKIP_SELECTOR)) return true
  return false
}

function translateString(raw: string): string {
  if (!raw || activeLocale === 'zh-CN') return raw
  const trimmed = raw.trim()
  if (!trimmed) return raw
  const direct = activePhrases[trimmed]
  if (direct && direct !== trimmed) {
    return raw.replace(trimmed, direct)
  }
  return raw
}

function processTextNode(node: Text): void {
  const parent = node.parentElement
  if (!parent || isSkippedElement(parent)) return
  const current = node.nodeValue ?? ''
  if (!origTextMap.has(node)) {
    origTextMap.set(node, current)
  }
  const orig = origTextMap.get(node) ?? current
  const next = activeLocale === 'zh-CN' ? orig : translateString(orig)
  if (node.nodeValue !== next) {
    node.nodeValue = next
  }
}

function processElementAttrs(el: Element): void {
  if (isSkippedElement(el)) return
  let stored = origAttrMap.get(el)
  for (const attr of ATTRS) {
    const val = el.getAttribute(attr)
    if (val == null) continue
    if (!stored) {
      stored = {}
      origAttrMap.set(el, stored)
    }
    if (!(attr in stored)) {
      stored[attr] = val
    }
    const orig = stored[attr]
    const next = activeLocale === 'zh-CN' ? orig : translateString(orig)
    if (val !== next) {
      el.setAttribute(attr, next)
    }
  }
}

export function applyWebDomTranslations(
  root: Node | null = typeof document !== 'undefined' ? document.body : null
): void {
  if (!root || typeof document === 'undefined' || typeof NodeFilter === 'undefined') return
  if (root.nodeType === Node.TEXT_NODE) {
    processTextNode(root as Text)
    return
  }
  if (root.nodeType === Node.ELEMENT_NODE) {
    if (isSkippedElement(root as Element)) return
    processElementAttrs(root as Element)
  }
  const elWalker = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT)
  let curEl = elWalker.nextNode()
  while (curEl) {
    processElementAttrs(curEl as Element)
    curEl = elWalker.nextNode()
  }
  const textWalker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT)
  let curText = textWalker.nextNode()
  while (curText) {
    processTextNode(curText as Text)
    curText = textWalker.nextNode()
  }
}

function scheduleApply(roots?: Iterable<Node>): void {
  if (typeof window === 'undefined') return
  if (!roots) {
    pendingFullScan = true
  } else if (!pendingFullScan) {
    for (const node of roots) {
      if (node.isConnected) {
        pendingRoots.add(node)
        if (pendingRoots.size > 24) {
          pendingFullScan = true
          pendingRoots.clear()
          break
        }
      }
    }
  }
  if (rafId !== null) return
  rafId = window.requestAnimationFrame(() => {
    rafId = null
    if (pendingFullScan) {
      pendingFullScan = false
      pendingRoots.clear()
      applyWebDomTranslations()
      return
    }
    const batch = Array.from(pendingRoots)
    pendingRoots.clear()
    for (let i = 0; i < batch.length; i += 1) {
      if (batch[i].isConnected) {
        applyWebDomTranslations(batch[i])
      }
    }
  })
}

export function syncWebDomLocale(locale: string, phrases: Record<string, string>): void {
  activeLocale = locale
  activePhrases = phrases || {}
  if (typeof document === 'undefined') return

  // Fast path: default zh-CN with no prior translation needs zero DOM walking or observer overhead.
  if (activeLocale === 'zh-CN') {
    if (observer) {
      observer.disconnect()
      observer = null
    }
    if (rafId !== null && typeof window !== 'undefined') {
      window.cancelAnimationFrame(rafId)
      rafId = null
    }
    pendingFullScan = false
    pendingRoots.clear()
    if (hasTranslatedDom) {
      applyWebDomTranslations()
      hasTranslatedDom = false
    }
    return
  }

  hasTranslatedDom = true
  applyWebDomTranslations()
  if (!observer && typeof MutationObserver !== 'undefined' && document.body) {
    observer = new MutationObserver((records) => {
      if (activeLocale === 'zh-CN') return
      const dirty: Node[] = []
      for (let i = 0; i < records.length; i += 1) {
        const rec = records[i]
        if (rec.type === 'characterData') {
          dirty.push(rec.target)
        } else if (rec.type === 'childList') {
          for (let j = 0; j < rec.addedNodes.length; j += 1) {
            dirty.push(rec.addedNodes[j])
          }
        }
      }
      if (dirty.length > 0) {
        scheduleApply(dirty)
      }
    })
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      characterData: true
    })
  }
}
