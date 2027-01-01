import type { ReactNode } from 'react'
import { getResult } from '../api/client.ts'
import type { Headline, Origin, RecallRow, Results } from '../api/types.ts'
import { Card } from '../components/Card.tsx'
import { DemoLabel, StateView } from '../components/StateView.tsx'
import { StatusBadge } from '../components/StatusBadge.tsx'
import { demoLoaders, useDemoState } from '../hooks/useDemoState.ts'
import { usePolling } from '../hooks/usePolling.ts'

/** The detectors of docs/eval_rules.md; others in the results are shown after them. */
const DETECTORS = ['firstcert', 'phishing_catcher', 'pc_top500', 'dnstwist', 'null']
const NAMES: Record<string, string> = {
  firstcert: 'FirstCert',
  pc_top500: 'phishing_catcher, phished brands',
  null: 'random order',
}
const MAIN_K = 2000
const ORIGINAL_K = 500
/** Fewer domains than this say little. */
const ENOUGH = 300
const NONE = 'No evaluation yet'

type Loaded = { [N in Exclude<keyof Results, 'jmh' | 'jol' | 'predictions'>]: Results[N] | null }

async function loadAll(signal: AbortSignal): Promise<Loaded> {
  const [headline, brand_curve, precision_at_k, coverage] = await Promise.all([
    getResult('headline', signal),
    getResult('brand_curve', signal),
    getResult('precision_at_k', signal),
    getResult('coverage', signal),
  ])
  return { headline, brand_curve, precision_at_k, coverage }
}

const NOTHING: Loaded = { headline: null, brand_curve: null, precision_at_k: null, coverage: null }

/** An evaluation in which nothing has been run: no numbers, not even for a demo. */
const DEMOS = demoLoaders<Loaded>(NOTHING, {
  ...NOTHING,
  headline: { run_id: 'none', env: 'local', git_sha: 'none', rows: [], ratio: null, lead: null, notes: [] },
})

export default function ResultsPage() {
  const demo = useDemoState()
  const { data, error, loading } = usePolling(demo ? DEMOS[demo] : loadAll, 'once')
  return (
    <section>
      <h2 className="text-lg font-medium">Results</h2>
      <DemoLabel state={demo} />
      <div className="mt-3 space-y-4">
        {loading && <StateView kind="loading" />}
        {error !== null && <StateView kind="error">Could not load the results.</StateView>}
        {data && (Object.values(data).every((r) => r === null) ? <StateView kind="empty">{NONE}</StateView> : <Cards data={data} demo={demo !== null} />)}
        <Limitations />
      </div>
    </section>
  )
}

function Cards({ data, demo }: { data: Loaded; demo: boolean }) {
  const { headline, brand_curve, precision_at_k, coverage } = data
  const origin = (file: Origin | null) => (demo ? null : file)
  return (
    <>
      <Card title="Recall of newly listed phishing domains" origin={origin(headline)}>
        {headline ? <HeadlineView headline={headline} /> : <StateView kind="empty">{NONE}</StateView>}
      </Card>
      <Card title="Time between certificate and first listing" origin={origin(headline)}>
        {headline?.lead ? (
          <p>
            Half of the {headline.lead.n.toLocaleString('en')} caught domains had their certificate at least{' '}
            {headline.lead.median_h} hours before the first listing; the middle half {headline.lead.p25_h} to{' '}
            {headline.lead.p75_h} hours.
          </p>
        ) : (
          <StateView kind="empty">{NONE}</StateView>
        )}
      </Card>
      {[MAIN_K, ORIGINAL_K].map((k) => (
        <Card
          key={k}
          title={`All detectors at ${k.toLocaleString('en')} alerts a day${k === MAIN_K ? ' (main number)' : ' (original measure)'}`}
          origin={origin(headline)}
        >
          {headline ? <DetectorTable rows={headline.rows.filter((r) => r.k === k)} /> : <StateView kind="empty">{NONE}</StateView>}
        </Card>
      ))}
      <Card title="Recall by size of the watchlist" origin={origin(brand_curve)}>
        {brand_curve ? (
          <Table
            head={['Brands', 'Detector', 'Recall']}
            rows={brand_curve.rows.map((r) => [r.brands.toLocaleString('en'), name(r.detector), <Share {...r} part={r.caught} />])}
          />
        ) : (
          <StateView kind="empty">{NONE}</StateView>
        )}
      </Card>
      <Card title="Share of the first places that a feed or Safe Browsing lists" origin={origin(precision_at_k)}>
        {precision_at_k ? (
          <Table
            head={['Detector', 'First places', 'Listed']}
            rows={precision_at_k.rows.map((r) => [name(r.detector), r.k.toLocaleString('en'), <Share {...r} part={r.listed} />])}
          />
        ) : (
          <StateView kind="empty">{NONE}</StateView>
        )}
      </Card>
      <Card title="Coverage" origin={origin(coverage)}>
        {coverage ? (
          <p>
            <Share part={coverage.covered} n={coverage.n} /> of the evaluation domains have their first certificate in
            a log that FirstCert reads ({coverage.logs.join(', ')}).
          </p>
        ) : (
          <StateView kind="empty">{NONE}</StateView>
        )}
      </Card>
    </>
  )
}

function name(detector: string): string {
  return NAMES[detector] ?? detector
}

function find(rows: RecallRow[], detector: string, k: number, domains: RecallRow['domains']) {
  return rows.find((r) => r.detector === detector && r.k === k && r.domains === domains)
}

function HeadlineView({ headline: { rows, ratio, notes } }: { headline: Headline }) {
  return (
    <>
      <div className="grid gap-4 sm:grid-cols-2">
        {[MAIN_K, ORIGINAL_K].map((k) => (
          <div key={k}>
            <p className="text-sm text-slate-600">
              FirstCert at {k.toLocaleString('en')} alerts a day{k === ORIGINAL_K && ', own domains only'}
            </p>
            <p className={k === MAIN_K ? 'text-2xl' : 'text-lg'}>
              <Recall row={find(rows, 'firstcert', k, 'all')} />
            </p>
            {(['own', 'hosting'] as const).map((domains) => (
              <p key={domains} className="mt-1 text-sm">
                {domains === 'own' ? 'Own domains' : 'Hosting'}: <Recall row={find(rows, 'firstcert', k, domains)} />
              </p>
            ))}
          </div>
        ))}
      </div>
      <p className="mt-3 text-sm text-slate-600">
        The main number was changed from 500 to 2,000 alerts a day on 29 December 2026, after the rehearsal on two
        December slices had been seen.
      </p>
      {ratio && (
        <p className="mt-2 text-sm">
          At 2,000 alerts a day FirstCert catches {ratio.value.toFixed(1)} times as many domains as{' '}
          {name(ratio.best_other)}, the best other detector (95% interval {ratio.low.toFixed(1)} to{' '}
          {ratio.high?.toFixed(1) ?? 'infinity'}; the goal is 3).
        </p>
      )}
      {notes.map((note) => (
        <p key={note} className="mt-2 text-sm">
          {note}
        </p>
      ))}
    </>
  )
}

function DetectorTable({ rows }: { rows: RecallRow[] }) {
  const detectors = [...new Set([...DETECTORS, ...rows.map((r) => r.detector)])]
  const k = rows[0]?.k ?? 0
  return (
    <Table
      head={['Detector', 'All domains', 'Own domains', 'Hosting']}
      rows={detectors.map((d) => [
        name(d),
        ...(['all', 'own', 'hosting'] as const).map((domains) => <Recall row={find(rows, d, k, domains)} />),
      ])}
    />
  )
}

function Recall({ row }: { row: RecallRow | undefined }) {
  if (!row) return <span className="text-slate-500">not run</span>
  return (
    <>
      <Share part={row.caught} n={row.n} alerts_per_day={row.alerts_per_day} />
      <span className="block text-xs text-slate-500">
        without the coverage factor: {percent(row.caught_plain_k, row.n)}
      </span>
    </>
  )
}

function percent(part: number, n: number): string {
  return n === 0 ? 'no domains' : `${((100 * part) / n).toFixed(1)}%`
}

/** A percentage never stands alone: the counts and the number of alerts are beside it. */
function Share({ part, n, alerts_per_day }: { part: number; n: number; alerts_per_day?: number }) {
  return (
    <span>
      {percent(part, n)}{' '}
      <span className="text-xs text-slate-500">
        ({part.toLocaleString('en')} of {n.toLocaleString('en')}
        {alerts_per_day !== undefined && `, ${alerts_per_day.toLocaleString('en')} alerts a day`})
      </span>{' '}
      {n < ENOUGH && <StatusBadge tone="warn">N = {n}, fewer than {ENOUGH}</StatusBadge>}
    </span>
  )
}

function Table({ head, rows }: { head: string[]; rows: ReactNode[][] }) {
  return (
    <table className="w-full border-collapse text-sm">
      <thead>
        <tr className="border-b border-slate-300 text-left text-slate-500">
          {head.map((h) => (
            <th key={h} className="px-2 py-1 font-medium">
              {h}
            </th>
          ))}
        </tr>
      </thead>
      <tbody>
        {rows.map((cells, i) => (
          <tr key={i} className="border-b border-slate-100 align-top">
            {cells.map((c, j) => (
              <td key={j} className="px-2 py-1">
                {c}
              </td>
            ))}
          </tr>
        ))}
      </tbody>
    </table>
  )
}

function Limitations() {
  return (
    <Card title="Limitations">
      <ul className="list-disc space-y-1 pl-5 text-sm">
        <li>Recall counts domains that public feeds list. Phishing that no feed has seen is in no number here.</li>
        <li>FirstCert reads two Certificate Transparency logs; a certificate that is only in others is missed.</li>
        <li>Domains that only CERT Polska lists are a group of their own and not in these numbers.</li>
        <li>An alert is a suspicious name, not proof of phishing.</li>
      </ul>
    </Card>
  )
}
