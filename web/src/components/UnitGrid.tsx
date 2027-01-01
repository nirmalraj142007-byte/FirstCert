import { memo } from 'react'
import type { Unit, UnitState } from '../api/types.ts'
import { UNIT_STATES } from './unitStates.ts'

/** One square for each unit, by log and in the order of the entries. */
export function UnitGrid({ units }: { units: Unit[] }) {
  const logs = [...new Set(units.map((u) => u.log))].map((log) => ({
    log,
    ofLog: units.filter((u) => u.log === log),
  }))
  return logs.map(({ log, ofLog }) => (
    <div key={log} className="mt-3">
      <h4 className="text-sm text-slate-600">
        {log}: {ofLog.length.toLocaleString('en')} units
      </h4>
      <ul aria-label={`Units of ${log}`} className="mt-1 flex flex-wrap gap-px">
        {ofLog.map((u) => (
          <Square
            key={u.id}
            id={u.id}
            state={u.state}
            owner={u.owner}
            epoch={u.epoch}
            percent={Math.floor((100 * (u.done_upto - u.start)) / (u.end - u.start))}
          />
        ))}
      </ul>
    </div>
  ))
}

interface SquareProps {
  id: number
  state: UnitState
  owner: string | null
  epoch: number
  percent: number
}

// A day of both logs has 2,600 units, and only a few change in a second. With plain values as
// props, memo leaves all the others alone.
const Square = memo(function Square({ id, state, owner, epoch, percent }: SquareProps) {
  const { label, mark, className } = UNIT_STATES[state]
  return (
    <li
      title={`Unit ${id}: ${label}, ${percent}% done, ${owner ?? 'no worker'}, epoch ${epoch}`}
      className={`h-4 w-4 text-center text-[10px] leading-4 select-none ${className}`}
    >
      {mark}
    </li>
  )
})
