import { getCurrentInstance, onUnmounted, ref } from 'vue'
import type { Ref } from 'vue'

export type SseConnectionStatus = 'connecting' | 'connected' | 'reconnecting' | 'fallback' | 'closed'

export interface ParsedSseEvent {
  event: string
  data: string
  id?: string
  retry?: number
}

export interface ParseSseChunkResult {
  events: ParsedSseEvent[]
  remainder: string
}

export interface UseRealtimeSseOptions {
  url: string | (() => string)
  getToken: () => string | null | undefined
  onEvent: (event: ParsedSseEvent) => void
  onStatusChange?: (status: SseConnectionStatus) => void
  fallbackPollFn?: () => void | Promise<void>
  fallbackIntervalMs?: number
  maxRetriesBeforeFallback?: number
  initialBackoffMs?: number
  maxBackoffMs?: number
  autoStart?: boolean
}

export interface UseRealtimeSseReturn {
  status: Ref<SseConnectionStatus>
  retryCount: Ref<number>
  lastEventId: Ref<string | null>
  start: () => void
  stop: () => void
  reconnectNow: () => void
}

/**
 * Pure SSE chunk parser supporting arbitrary network chunk boundaries,
 * CRLF/LF line endings, comment/heartbeat lines, multi-line data blocks,
 * event types, ids, and retry directives.
 */
export function parseSseChunk(buffer: string): ParseSseChunkResult {
  if (!buffer) {
    return { events: [], remainder: '' }
  }

  // Keep a trailing standalone '\r' in remainder so split '\r' + '\n' pairs across chunks stay intact
  let working = buffer
  let trailingCr = ''
  if (working.endsWith('\r')) {
    working = working.slice(0, -1)
    trailingCr = '\r'
  }

  const normalized = working.replace(/\r\n/g, '\n').replace(/\r/g, '\n')
  const blocks = normalized.split('\n\n')
  const remainder = (blocks.pop() ?? '') + trailingCr
  const events: ParsedSseEvent[] = []

  for (const rawBlock of blocks) {
    if (!rawBlock.trim()) continue
    const lines = rawBlock.split('\n')
    let eventName = 'message'
    const dataLines: string[] = []
    let eventId: string | undefined
    let retryMs: number | undefined

    for (const line of lines) {
      if (!line || line.startsWith(':')) {
        // Comment / keepalive heartbeat
        continue
      }
      const colonIdx = line.indexOf(':')
      const field = colonIdx === -1 ? line : line.slice(0, colonIdx)
      let value = colonIdx === -1 ? '' : line.slice(colonIdx + 1)
      if (value.startsWith(' ')) {
        value = value.slice(1)
      }

      switch (field) {
        case 'event':
          eventName = value || 'message'
          break
        case 'data':
          dataLines.push(value)
          break
        case 'id':
          if (!value.includes('\0')) {
            eventId = value
          }
          break
        case 'retry':
          if (/^\d+$/.test(value)) {
            retryMs = Number(value)
          }
          break
        default:
          break
      }
    }

    if (dataLines.length > 0) {
      const parsed: ParsedSseEvent = {
        event: eventName,
        data: dataLines.join('\n')
      }
      if (eventId !== undefined) parsed.id = eventId
      if (retryMs !== undefined) parsed.retry = retryMs
      events.push(parsed)
    }
  }

  return { events, remainder }
}

/**
 * Real-time SSE streaming composable powered by fetch() + ReadableStream so
 * Bearer authorization stays strictly in HTTP headers (never leaked in query strings).
 * Features exponential backoff reconnect and automatic polling fallback.
 */
export function useRealtimeSse(options: UseRealtimeSseOptions): UseRealtimeSseReturn {
  const status = ref<SseConnectionStatus>('closed')
  const retryCount = ref(0)
  const lastEventId = ref<string | null>(null)

  const maxRetriesBeforeFallback = options.maxRetriesBeforeFallback ?? 3
  const initialBackoffMs = options.initialBackoffMs ?? 1000
  const maxBackoffMs = options.maxBackoffMs ?? 30000
  const fallbackIntervalMs = options.fallbackIntervalMs ?? 15000

  let active = false
  let abortController: AbortController | null = null
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null
  let fallbackTimer: ReturnType<typeof setInterval> | null = null
  let serverRetryOverrideMs: number | null = null

  const setStatus = (next: SseConnectionStatus) => {
    if (status.value !== next) {
      status.value = next
      options.onStatusChange?.(next)
    }
  }

  const clearReconnectTimer = () => {
    if (reconnectTimer !== null) {
      clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
  }

  const stopFallbackPolling = () => {
    if (fallbackTimer !== null) {
      clearInterval(fallbackTimer)
      fallbackTimer = null
    }
  }

  const startFallbackPolling = () => {
    if (!options.fallbackPollFn || fallbackTimer !== null) return
    const runPoll = () => {
      if (!active) return
      try {
        const maybePromise = options.fallbackPollFn?.()
        if (maybePromise && typeof (maybePromise as Promise<void>).catch === 'function') {
          ;(maybePromise as Promise<void>).catch(() => {
            // Swallow fallback poll failures; next interval will retry
          })
        }
      } catch {
        // Ignore synchronous polling error
      }
    }
    runPoll()
    fallbackTimer = setInterval(runPoll, fallbackIntervalMs)
  }

  const scheduleReconnect = () => {
    if (!active) return
    clearReconnectTimer()
    retryCount.value += 1

    const inFallback = retryCount.value > maxRetriesBeforeFallback
    if (inFallback) {
      setStatus('fallback')
      startFallbackPolling()
    } else {
      setStatus('reconnecting')
    }

    const expDelay = Math.min(
      maxBackoffMs,
      initialBackoffMs * Math.pow(2, Math.max(0, retryCount.value - 1))
    )
    const delayMs = inFallback
      ? maxBackoffMs
      : serverRetryOverrideMs !== null
        ? Math.min(maxBackoffMs, Math.max(500, serverRetryOverrideMs))
        : expDelay

    reconnectTimer = setTimeout(() => {
      reconnectTimer = null
      if (active) {
        void connectStream()
      }
    }, delayMs)
  }

  const resolveUrl = (): string => {
    return typeof options.url === 'function' ? options.url() : options.url
  }

  const connectStream = async () => {
    if (!active) return
    clearReconnectTimer()

    if (abortController) {
      abortController.abort()
      abortController = null
    }

    const controller = new AbortController()
    abortController = controller

    if (retryCount.value === 0) {
      setStatus('connecting')
    }

    const headers: Record<string, string> = {
      Accept: 'text/event-stream',
      'Cache-Control': 'no-cache'
    }
    const token = options.getToken()
    if (token && token.trim().length > 0) {
      headers.Authorization = `Bearer ${token.trim()}`
    }
    if (lastEventId.value) {
      headers['Last-Event-ID'] = lastEventId.value
    }

    try {
      const response = await fetch(resolveUrl(), {
        method: 'GET',
        headers,
        credentials: 'include',
        signal: controller.signal
      })

      if (!response.ok || !response.body) {
        throw new Error(`SSE stream failed with HTTP ${response.status}`)
      }

      retryCount.value = 0
      stopFallbackPolling()
      setStatus('connected')

      const reader = response.body.getReader()
      const decoder = new TextDecoder('utf-8')
      let buffer = ''

      while (active && !controller.signal.aborted) {
        const { done, value } = await reader.read()
        if (done) {
          break
        }
        if (value) {
          buffer += decoder.decode(value, { stream: true })
          const parsed = parseSseChunk(buffer)
          buffer = parsed.remainder
          for (const evt of parsed.events) {
            if (evt.id !== undefined) {
              lastEventId.value = evt.id
            }
            if (evt.retry !== undefined) {
              serverRetryOverrideMs = evt.retry
            }
            try {
              options.onEvent(evt)
            } catch {
              // Prevent consumer callback errors from killing the stream loop
            }
          }
        }
      }

      // Flush final buffered chunk if stream closed gracefully after a trailing event
      const tail = decoder.decode()
      if (tail || buffer) {
        const finalParsed = parseSseChunk(`${buffer}${tail}\n\n`)
        for (const evt of finalParsed.events) {
          if (evt.id !== undefined) lastEventId.value = evt.id
          try {
            options.onEvent(evt)
          } catch {
            // ignore
          }
        }
      }

      if (active && !controller.signal.aborted) {
        scheduleReconnect()
      }
    } catch {
      if (active && !controller.signal.aborted) {
        scheduleReconnect()
      }
    }
  }

  const start = () => {
    if (active) return
    active = true
    retryCount.value = 0
    void connectStream()
  }

  const stop = () => {
    active = false
    clearReconnectTimer()
    stopFallbackPolling()
    if (abortController) {
      abortController.abort()
      abortController = null
    }
    setStatus('closed')
  }

  const reconnectNow = () => {
    if (!active) {
      start()
      return
    }
    retryCount.value = 0
    clearReconnectTimer()
    void connectStream()
  }

  if (options.autoStart !== false) {
    start()
  }

  if (getCurrentInstance()) {
    onUnmounted(() => {
      stop()
    })
  }

  return {
    status,
    retryCount,
    lastEventId,
    start,
    stop,
    reconnectNow
  }
}
