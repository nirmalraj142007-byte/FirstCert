import { useMemo } from 'react'
import { Link, useSearchParams } from 'react-router'
import { getCluster } from '../api/client.ts'
import { ApiError, type Audit, type Cluster, type Unit, type UnitState, type Worker } from '../api/types.ts'
import { Card } from '../components/Card.tsx'
import { DemoLabel, StateView } from '../components/StateView.tsx'
import { StatusBadge } from '../components/StatusBadge.tsx'
import { UnitGrid } from '../components/UnitGrid.tsx'
import { UNIT_STATES } from '../components/unitStates.ts'
import { demoLoaders, useDemoState } from '../hooks/useDemoState.ts'
import { usePolling } from '../hooks/usePolling.ts'

/** Workers send a heartbeat every 3 seconds. */
const LATE_S = 3

export default function ClusterPage() {
  const demo = useDemoState()
  const job = useSearchParams()[0].get('job')
  const load = useMemo(
    () => (demo ? DEMOS[demo] : (signal: AbortSignal) => getCluster(job, signal)),
    [demo, job],
  )
  const { data, error, loading, stale } = usePolling(load)

  return (
    <section>
      <h2 className="text-lg font-medium">Cluster</h2>
      <DemoLabel state={demo} />
      <div className="mt-3 space-y-4">
        {loading && <StateView kind="loading" />}
        {error !== null && (
          <StateView kind="error">
            {describe(error)}
            {stale && data && ` Below is the state of ${time(data.taken_at)}.`}
          </StateView>
        )}
        {data && <JobView cluster={data} chosen={job !== null} />}
      </div>
    </section>
  )
}

function describe(error: unknown): string {
  if (!(error instanceof ApiError)) return 'The API does not answer.'
  if (error.status === 404) return 'There is no such job.'
  if (error.status === 503) return 'Database unreachable: workers paused, nothing lost.'
  return `Could not load the cluster (HTTP ${error.status}).`
}

function time(iso: string): string {
  return `${iso.slice(0, 19).replace('T', ' ')} UTC`
}

/** `chosen`: a job from the URL, which says nothing about whether another one is running. */
function JobView({ cluster, chosen }: { cluster: Cluster; chosen: boolean }) {
  const { job, workers, units, counters, audit, last_audited_job } = cluster
  if (job === null) return <StateView kind="empty">No job running, and none has been created yet.</StateView>
  const running = job.finished_at === null
  return (
    <>
      {running ? (
        <p>
          Job {job.id} ({job.kind}) is running since {time(job.created_at)}.
        </p>
      ) : (
        <StateView kind="empty">
          {chosen ? `Job ${job.id} (${job.kind})` : `No job running. The last one, job ${job.id} (${job.kind}),`} ended at{' '}
          {time(job.finished_at ?? '')}.
        </StateView>
      )}
      <Card title="Audit">
        <AuditView audit={audit} running={running} />
        {audit === null && last_audited_job !== null && last_audited_job !== job.id && (
          <p className="mt-2 text-sm">
            <Link className="text-blue-700 underline" to={`/cluster?job=${last_audited_job}`}>
              Show job {last_audited_job}, the last one with an audit
            </Link>
          </p>
        )}
      </Card>
      <Card title="Workers">
        {workers.length === 0 ? (
          <StateView kind="empty">No worker has taken a unit yet.</StateView>
        ) : (
          <WorkerTable workers={workers} running={running} />
        )}
      </Card>
      <Card title="Counters">
        <dl className="grid max-w-md grid-cols-[1fr_auto] gap-x-6 gap-y-1 text-sm">
          <dt>Units taken over (claimed again after their first lease)</dt>
          <dd className="text-right font-mono">{counters.units_taken_over.toLocaleString('en')}</dd>
          <dt>Entries rejected as malformed</dt>
          <dd className="text-right font-mono">{counters.rejected.toLocaleString('en')}</dd>
        </dl>
      </Card>
      <Card title="Units">
        <UnitSummary units={units} />
        {/* The legend goes here: <UnitLegend />. */}
        <UnitGrid units={units} />
      </Card>
    </>
  )
}

function AuditView({ audit, running }: { audit: Audit | null; running: boolean }) {
  if (audit === null || running) {
    return <StatusBadge tone="neutral">{running ? 'Not audited: the job is running' : 'Not audited'}</StatusBadge>
  }
  const { units, units_audited, units_root_ok, gaps, digest_match } = audit
  const complete = units_audited === units
  const passed = complete && units_root_ok === units && gaps === 0
  return (
    <>
      <div className="flex flex-wrap gap-2">
        {passed ? (
          <StatusBadge tone="good">Audit passed</StatusBadge>
        ) : units_root_ok < units_audited || gaps > 0 ? (
          <StatusBadge tone="bad">Audit failed</StatusBadge>
        ) : (
          <StatusBadge tone="warn">Audit incomplete</StatusBadge>
        )}
        {digest_match === null ? (
          <StatusBadge tone="neutral">Digest: not compared</StatusBadge>
        ) : digest_match ? (
          <StatusBadge tone="good">Digest equals the reference</StatusBadge>
        ) : (
          <StatusBadge tone="bad">Digest differs from the reference</StatusBadge>
        )}
      </div>
      <p className="mt-2 text-sm text-slate-600">
        {units_root_ok} of {units} units proven with the log&apos;s signed checkpoint, gaps: {gaps}. Audited at{' '}
        {time(audit.audited_at)}.
      </p>
    </>
  )
}

function WorkerTable({ workers, running }: { workers: Worker[]; running: boolean }) {
  return (
    <table className="w-full border-collapse text-sm">
      <thead>
        <tr className="border-b border-slate-300 text-left text-slate-500">
          <th className="py-1 pr-3 font-medium">Worker</th>
          <th className="px-3 py-1 font-medium">Status</th>
          <th className="px-3 py-1 text-right font-medium">Entries/s</th>
          <th className="px-3 py-1 text-right font-medium">Units held</th>
          <th className="px-3 py-1 text-right font-medium">Leases expired</th>
        </tr>
      </thead>
      <tbody>
        {workers.map((w) => {
          const late = isLate(w, running)
          return (
            <tr key={w.id} className={`border-b border-slate-100 ${late ? 'bg-amber-100' : ''}`}>
              <td className="py-1 pr-3">{w.id}</td>
              <td className="px-3 py-1">{status(w, running, late)}</td>
              <td className="px-3 py-1 text-right font-mono">
                {running && w.entries_per_s !== null ? w.entries_per_s.toLocaleString('en') : '—'}
              </td>
              <td className="px-3 py-1 text-right font-mono">{w.units_held}</td>
              <td className="px-3 py-1 text-right font-mono">{w.units_expired}</td>
            </tr>
          )
        })}
      </tbody>
    </table>
  )
}

/** A worker without units sends no heartbeats, so only one that has some can be late. */
function isLate(w: Worker, running: boolean): boolean {
  return running && w.units_held + w.units_expired > 0 && (w.heartbeat_age_s ?? 0) > LATE_S
}

function status(w: Worker, running: boolean, late: boolean): string {
  if (!running) return 'job ended'
  if (w.heartbeat_age_s === null) return 'works without leases'
  const age = `${Math.round(w.heartbeat_age_s)} s`
  if (late) return `no heartbeat for ${age}`
  return w.units_held + w.units_expired === 0 ? `holds no unit, last seen ${age} ago` : 'working'
}

function UnitSummary({ units }: { units: Unit[] }) {
  if (units.length === 0) return <StateView kind="empty">This job has no units.</StateView>
  const counts = new Map<UnitState, number>()
  let done = 0
  let all = 0
  for (const u of units) {
    counts.set(u.state, (counts.get(u.state) ?? 0) + 1)
    done += u.done_upto - u.start
    all += u.end - u.start
  }
  return (
    <p className="text-sm">
      {[...counts].map(([state, n]) => `${n.toLocaleString('en')} ${UNIT_STATES[state].label}`).join(', ')}.{' '}
      {done.toLocaleString('en')} of {all.toLocaleString('en')} entries committed.
    </p>
  )
}

const DEMO_START = '2000-01-01T00:00:00Z'

/** One unit in each state, and a worker whose heartbeats have stopped. */
const DEMO_PARTIAL: Cluster = {
  job: { id: 0, kind: 'demo', created_at: DEMO_START, finished_at: null },
  taken_at: DEMO_START,
  workers: [
    { id: 'worker 1', entries_per_s: null, units_held: 1, units_expired: 0, last_heartbeat: DEMO_START, heartbeat_age_s: 0 },
    { id: 'worker 2', entries_per_s: null, units_held: 0, units_expired: 1, last_heartbeat: DEMO_START, heartbeat_age_s: 11 },
  ],
  units: (['done', 'leased', 'expired', 'inconsistent', 'pending'] as const).map((state, i) => ({
    id: i + 1,
    log: 'demo-log',
    start: i,
    end: i + 1,
    done_upto: state === 'done' ? i + 1 : i,
    owner: state === 'pending' ? null : state === 'expired' ? 'worker 2' : 'worker 1',
    epoch: state === 'pending' ? 0 : 1,
    state,
  })),
  counters: { units_taken_over: 0, rejected: 0 },
  audit: null,
  last_audited_job: null,
}

const DEMOS = demoLoaders<Cluster>(
  { ...DEMO_PARTIAL, job: null, workers: [], units: [] },
  DEMO_PARTIAL,
)
