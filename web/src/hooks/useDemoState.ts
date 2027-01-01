import { useSearchParams } from 'react-router'
import { ApiError } from '../api/types.ts'

const STATES = ['empty', 'loading', 'error', 'partial'] as const
export type DemoState = (typeof STATES)[number]

/** The state that `?state=` asks for, so that each one can be shown; null for the real page. */
export function useDemoState(): DemoState | null {
  const wanted = useSearchParams()[0].get('state')
  return STATES.find((s) => s === wanted) ?? null
}

/** Loaders that end in the demo states, so that a demo takes the same way through the page. */
export function demoLoaders<T>(empty: T, partial: T): Record<DemoState, () => Promise<T>> {
  return {
    empty: () => Promise.resolve(empty),
    loading: () => new Promise(() => {}),
    error: () => Promise.reject(new ApiError(503, null)),
    partial: () => Promise.resolve(partial),
  }
}
