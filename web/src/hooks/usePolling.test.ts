import { act, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { usePolling } from './usePolling.ts'

beforeEach(() => vi.useFakeTimers())
afterEach(() => {
  vi.useRealTimers()
  setHidden(false)
})

function setHidden(hidden: boolean) {
  Object.defineProperty(document, 'hidden', { value: hidden, configurable: true })
  document.dispatchEvent(new Event('visibilitychange'))
}

const pass = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))

describe('usePolling', () => {
  it('asks once a second and returns the newest answer', async () => {
    let n = 0
    const load = vi.fn(async () => ++n)
    const { result } = renderHook(() => usePolling(load))
    expect(result.current).toEqual({ data: null, error: null, loading: true, stale: false })
    await pass(0)
    expect(result.current).toEqual({ data: 1, error: null, loading: false, stale: false })
    await pass(3000)
    expect(load).toHaveBeenCalledTimes(4)
    expect(result.current.data).toBe(4)
  })

  it('never has two requests at once, and gives one up after ten seconds', async () => {
    const signals: AbortSignal[] = []
    const load = vi.fn(
      (signal: AbortSignal) =>
        new Promise<number>((_, reject) => {
          signals.push(signal)
          signal.addEventListener('abort', () => reject(signal.reason))
        }),
    )
    const { result } = renderHook(() => usePolling(load))
    await pass(9500)
    expect(load).toHaveBeenCalledTimes(1)
    expect(signals[0]?.aborted).toBe(false)
    await pass(1000)
    expect(signals[0]?.aborted).toBe(true)
    expect(result.current.error).not.toBeNull()
    await pass(1000)
    expect(load).toHaveBeenCalledTimes(2)
  })

  it('stops and aborts on unmount', async () => {
    let signal: AbortSignal | undefined
    const load = vi.fn((s: AbortSignal) => {
      signal = s
      return new Promise<number>(() => {})
    })
    const { unmount } = renderHook(() => usePolling(load))
    unmount()
    expect(signal?.aborted).toBe(true)
    await pass(5000)
    expect(load).toHaveBeenCalledTimes(1)
  })

  it('keeps the last data on an error and recovers', async () => {
    const load = vi
      .fn<() => Promise<string>>()
      .mockResolvedValueOnce('good')
      .mockRejectedValueOnce(new Error('down'))
      .mockResolvedValue('again')
    const { result } = renderHook(() => usePolling(load))
    await pass(1000)
    expect(result.current).toEqual({ data: 'good', error: new Error('down'), loading: false, stale: true })
    await pass(1000)
    expect(result.current).toEqual({ data: 'again', error: null, loading: false, stale: false })
  })

  it('pauses while the tab is hidden and goes on at once', async () => {
    const load = vi.fn(async () => 1)
    renderHook(() => usePolling(load))
    await pass(0)
    act(() => setHidden(true))
    await pass(5000)
    expect(load).toHaveBeenCalledTimes(1)
    await act(async () => setHidden(false))
    expect(load).toHaveBeenCalledTimes(2)
  })

  it('loads only once if told so', async () => {
    const load = vi.fn(async () => 1)
    const { result } = renderHook(() => usePolling(load, 'once'))
    await pass(5000)
    await act(async () => setHidden(false))
    expect(load).toHaveBeenCalledTimes(1)
    expect(result.current.data).toBe(1)
  })
})
