import type { ReactNode } from 'react'
import type { Origin } from '../api/types.ts'

/** A titled box. With `origin` it says which run its numbers are from. */
export function Card({ title, origin, children }: { title: string; origin?: Origin | null; children: ReactNode }) {
  return (
    <section className="rounded border border-slate-200 bg-white p-4">
      <h3 className="font-medium">{title}</h3>
      <div className="mt-2">{children}</div>
      {origin && (
        <p className="mt-3 text-xs text-slate-500">
          Measured on: {origin.env} · run {origin.run_id} · commit {origin.git_sha.slice(0, 12)}
        </p>
      )}
    </section>
  )
}
