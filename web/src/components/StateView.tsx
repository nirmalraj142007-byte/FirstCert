import type { ReactNode } from 'react'
import type { DemoState } from '../hooks/useDemoState.ts'

/** What a page shows instead of data, or above data that is no longer fresh. */
export function StateView({ kind, children }: { kind: 'empty' | 'loading' | 'error'; children?: ReactNode }) {
  if (kind === 'loading') {
    return (
      <p role="status" className="text-slate-600">
        {children ?? 'Loading…'}
      </p>
    )
  }
  if (kind === 'error') {
    return (
      <p role="alert" className="rounded border border-red-300 bg-red-50 px-3 py-2 text-red-800">
        {children}
      </p>
    )
  }
  return <p className="text-slate-600">{children}</p>
}

/** Above every page that `?state=` has put into a state. */
export function DemoLabel({ state }: { state: DemoState | null }) {
  if (state === null) return null
  return (
    <p className="my-3 rounded border-2 border-dashed border-purple-700 bg-purple-50 px-3 py-2 text-purple-900">
      <strong>Demo state</strong>: {state}. This is an example, nothing here is measured.
    </p>
  )
}
