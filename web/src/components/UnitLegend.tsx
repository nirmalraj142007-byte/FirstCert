import type { Unit, UnitState } from '../api/types.ts'
import { UNIT_STATES } from './unitStates.ts'

const STATES = Object.keys(UNIT_STATES) as UnitState[]

/** What the squares of the grid mean, and how many units are in each state, also if none is. */
export function UnitLegend({ units }: { units: Unit[] }) {
  return (
    <ul aria-label="Unit states" className="flex flex-wrap gap-x-4 gap-y-1 text-sm">
      {STATES.map((state) => {
        const { label, mark, className } = UNIT_STATES[state]
        return (
          <li key={state} className="flex items-center gap-1.5">
            <span aria-hidden="true" className={`h-4 w-4 text-center text-[10px] leading-4 select-none ${className}`}>
              {mark}
            </span>
            {label} <span className="font-mono">{units.filter((u) => u.state === state).length.toLocaleString('en')}</span>
          </li>
        )
      })}
    </ul>
  )
}
