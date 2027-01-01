import type { UnitState } from '../api/types.ts'

export interface UnitStateStyle {
  /** The state in words. */
  label: string
  /** Stands in every square, so that the colour is never alone. */
  mark: string
  /** Tailwind classes for background and text. */
  className: string
}

/** How each state of a unit looks: the only place for this, used by the grid and by its legend. */
export const UNIT_STATES: Record<UnitState, UnitStateStyle> = {
  pending: { label: 'pending', mark: '·', className: 'bg-slate-200 text-slate-700' },
  leased: { label: 'leased', mark: 'L', className: 'bg-blue-600 text-white' },
  done: { label: 'done', mark: '✓', className: 'bg-green-700 text-white' },
  expired: { label: 'expired', mark: '!', className: 'bg-amber-400 text-black' },
  inconsistent: { label: 'inconsistent', mark: '✗', className: 'bg-red-700 text-white' },
}
