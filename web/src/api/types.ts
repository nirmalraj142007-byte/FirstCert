export type MatchType = 'EXACT' | 'TYPO' | 'APPROX'

/** One item of GET /api/alerts, field for field: a registrable domain with its best alert. */
export interface Alert {
  /** In the ranking of the day, from 1 on. */
  place: number
  id: number
  detector: 'firstcert' | 'pc' | 'pc_top500' | 'dnstwist'
  leaf_hash: string
  log: string
  entry_idx: number
  /** Null if the log gave an impossible time. */
  ct_time: string | null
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

/** `expired`: leased, but the lease has run out and another worker may take the unit. */
export type UnitState = 'pending' | 'leased' | 'done' | 'expired' | 'inconsistent'

/** GET /api/cluster, field for field. Workers have numbers; their host names stay on the server. */
export interface Cluster {
  job: { id: number; kind: string; created_at: string; finished_at: string | null } | null
  /** By the clock of the database, like every time here. */
  taken_at: string
  workers: Worker[]
  units: Unit[]
  counters: { units_taken_over: number; rejected: number }
  /** Null without an audit. */
  audit: Audit | null
  /** Only looked up when the job has ended. */
  last_audited_job: number | null
}

export interface Worker {
  id: string
  /** Mean of about 5 seconds; null after the first reading. */
  entries_per_s: number | null
  units_held: number
  units_expired: number
  /** The last heartbeat or commit; null for a tail, which has no leases. */
  last_heartbeat: string | null
  heartbeat_age_s: number | null
}

export interface Unit {
  id: number
  log: string
  start: number
  end: number
  done_upto: number
  owner: string | null
  epoch: number
  state: UnitState
}

export interface Audit {
  units: number
  units_audited: number
  units_root_ok: number
  gaps: number
  audited_at: string
  /** Null if no published kill test has compared this job with its reference. */
  digest_match: boolean | null
}

/** In every results file: where its numbers come from. */
export interface Origin {
  run_id: string
  env: 'aws' | 'local'
  git_sha: string
}

/** A table of results, GET /api/results/jol for example. The columns are whatever its file has. */
export interface ResultTable extends Origin {
  columns: string[]
  rows: Record<string, string | number | null>[]
}

/** GET /api/results/predictions: each one of preregistration.md beside its result, met or not. */
export interface Predictions extends Origin {
  rows: {
    prediction: string
    predicted: string | number
    measured: string | number | null
    result: 'met' | 'missed' | 'not measured yet'
    note: string | null
    /** Of the measurement, null if there is none. */
    run_id: string | null
    env: string | null
    git_sha: string | null
  }[]
}

/** GET /api/results/jmh. */
export interface Jmh extends ResultTable {
  charts: (Origin & { file: string; title: string })[]
}

/**
 * The recall of one detector for one group of domains (docs/eval_rules.md, amendment 5). Which rows
 * there are is open: one that is missing is shown as "not run".
 */
export interface RecallRow {
  detector: string
  /** Alerts a day that the detector may give: 2,000 for the main number, 500 beside it. */
  k: number
  /** Alerts a day it really gave, as an alert is one registrable domain a day. */
  alerts_per_day: number
  domains: 'all' | 'own' | 'hosting'
  /** Caught with the cut K x coverage. */
  caught: number
  /** Caught with the cut at plain K. */
  caught_plain_k: number
  n: number
}

/** GET /api/results/headline: the main group of domains. */
export interface Headline extends Origin {
  rows: RecallRow[]
  /** FirstCert against the best other detector at 2,000 a day; null if the others catch nothing. */
  ratio: { value: number; low: number; high: number | null; best_other: string } | null
  /** Hours from the certificate to the first listing, of the domains that were caught. */
  lead: { p25_h: number; median_h: number; p75_h: number; n: number } | null
  /** What has to be said beside the numbers, such as a quiet replay day. */
  notes: string[]
}

/** GET /api/results/brand_curve: recall by the size of the watchlist. */
export interface BrandCurve extends Origin {
  rows: (Omit<RecallRow, 'domains' | 'caught_plain_k'> & { brands: number })[]
}

/** GET /api/results/precision_at_k: how many of the first places a feed or Safe Browsing lists. */
export interface PrecisionAtK extends Origin {
  rows: { detector: string; k: number; alerts_per_day: number; listed: number; n: number }[]
}

/** GET /api/results/coverage: domains whose certificate is in a log that FirstCert reads. */
export interface Coverage extends Origin {
  logs: string[]
  covered: number
  n: number
}

export interface Results {
  headline: Headline
  brand_curve: BrandCurve
  precision_at_k: PrecisionAtK
  coverage: Coverage
  jmh: Jmh
  jol: ResultTable
  predictions: Predictions
}
