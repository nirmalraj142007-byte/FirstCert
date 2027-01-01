import type { ReactNode } from 'react'

const TONES = {
  good: 'border-green-700 bg-green-50 text-green-800',
  warn: 'border-amber-600 bg-amber-100 text-amber-900',
  bad: 'border-red-700 bg-red-50 text-red-800',
  neutral: 'border-slate-300 bg-slate-100 text-slate-700',
} as const

export type Tone = keyof typeof TONES

/** The colour only repeats what the text says. */
export function StatusBadge({ tone, children }: { tone: Tone; children: ReactNode }) {
  return <span className={`inline-block rounded border px-2 py-0.5 text-sm ${TONES[tone]}`}>{children}</span>
}
