import { useEffect, useState } from 'react'

const SECOND = 1000
/** A request that takes longer is given up, so that a dead connection does not end the polling. */
const MAX_SECONDS = 10

export interface Polled<T> {
  /** The last good answer; it stays when a later request fails. */
  data: T | null
  /** What went wrong with the last request; null if it was answered. */
  error: unknown
  /** Nothing has been answered yet, neither well nor badly. */
  loading: boolean
  /** `data` is older than it should be, because the last request failed. */
  stale: boolean
}

type Loader<T> = (signal: AbortSignal) => Promise<T>

/**
 * Calls `load` now and then every second, or only once. There is never more than one request at a
 * time, and none while the tab is hidden. `load` must stay the same function between renders; a new
 * one starts from the beginning.
 */
export function usePolling<T>(load: Loader<T>, repeat: 'every second' | 'once' = 'every second'): Polled<T> {
  const [state, setState] = useState<{ load: Loader<T>; data: T | null; error: unknown } | null>(null)

  useEffect(() => {
    let running: AbortController | null = null
    let waited = 0
    let answered = false
    let stopped = false

    const finish = (data: T | null, error: unknown) => {
      running = null
      if (stopped) return
      answered = error === null
      setState((old) => ({ load, data: data ?? (old?.load === load ? old.data : null), error }))
    }
    const tick = () => {
      if (document.hidden || (repeat === 'once' && answered)) return
      if (running) {
        waited += 1
        if (repeat === 'every second' && waited >= MAX_SECONDS) running.abort()
        return
      }
      waited = 0
      running = new AbortController()
      load(running.signal).then(
        (data) => finish(data, null),
        (error: unknown) => finish(null, error ?? new Error('failed')),
      )
    }

    tick()
    const timer = repeat === 'every second' ? setInterval(tick, SECOND) : undefined
    document.addEventListener('visibilitychange', tick)
    return () => {
      stopped = true
      clearInterval(timer)
      document.removeEventListener('visibilitychange', tick)
      running?.abort()
    }
  }, [load, repeat])

  const current = state?.load === load ? state : null
  return {
    data: current?.data ?? null,
    error: current?.error ?? null,
    loading: current === null,
    stale: current !== null && current.error !== null && current.data !== null,
  }
}
