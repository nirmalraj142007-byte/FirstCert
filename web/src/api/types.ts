export type MatchType = 'EXACT' | 'TYPO' | 'APPROX'

/** One item of GET /api/alerts, field for field. */
export interface Alert {
  id: number
  leaf_hash: string
  log: string
  entry_idx: number
  ct_time: string
  name: string
  /** What the name looks like; null when that is the name itself. */
  skeleton: string | null
  registrable: string
  /** Null for a name that is suspicious without a brand; then there is no match type or span. */
  brand: string | null
  match_type: MatchType | null
  /** Offsets of the matched part in `skeleton`, or in `name` when `skeleton` is null. */
  span: [number, number] | null
  score: number | null
}

export class ApiError extends Error {
  readonly status: number
  readonly field: string | null

  constructor(status: number, field: string | null) {
    super(`API request failed with HTTP ${status}`)
    this.name = 'ApiError'
    this.status = status
    this.field = field
  }
}
