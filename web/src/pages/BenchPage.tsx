import { getResult } from '../api/client.ts'
import type { Jmh } from '../api/types.ts'
import { Card } from '../components/Card.tsx'
import { DemoLabel, StateView } from '../components/StateView.tsx'
import { demoLoaders, useDemoState } from '../hooks/useDemoState.ts'
import { usePolling } from '../hooks/usePolling.ts'

/** Words for the columns and values known today; anything new is shown under its own name. */
const WORDS: Record<string, string> = {
  engine: 'Engine',
  brands: 'Brands',
  ns_per_name: 'ns per name',
  ci_low: 'from (99.9%)',
  ci_high: 'to (99.9%)',
  bytes_per_name: 'Bytes per name',
  custom: 'FirstCert index',
  ahocorasick: 'Aho-Corasick (library)',
  naive: 'naive search',
}
const ORIGIN = ['run_id', 'env', 'git_sha']

const load = (signal: AbortSignal) => getResult('jmh', signal)
const DEMOS = demoLoaders<Jmh | null>(null, {
  run_id: 'none',
  env: 'local',
  git_sha: 'none',
  columns: [],
  rows: [],
  charts: [],
})

export default function BenchPage() {
  const demo = useDemoState()
  const { data, error, loading } = usePolling(demo ? DEMOS[demo] : load, 'once')
  return (
    <section>
      <h2 className="text-lg font-medium">Bench</h2>
      <DemoLabel state={demo} />
      <div className="mt-3 space-y-4">
        {loading && <StateView kind="loading" />}
        {error !== null && <StateView kind="error">Could not load the benchmarks.</StateView>}
        {!loading && error === null && data === null && <StateView kind="empty">No benchmark yet</StateView>}
        {data && <Benchmarks jmh={data} />}
      </div>
    </section>
  )
}

function Benchmarks({ jmh }: { jmh: Jmh }) {
  const columns = jmh.columns.filter((c) => !ORIGIN.includes(c))
  const runs = [...new Set(jmh.rows.map((r) => String(r.run_id)))].sort().reverse()
  return (
    <>
      {runs.length === 0 && <StateView kind="empty">No measurements in this run</StateView>}
      {runs.map((run) => {
        const rows = jmh.rows.filter((r) => String(r.run_id) === run)
        return (
          <Card key={run} title="Time to find the brands in one name (JMH)">
            <table className="w-full border-collapse text-sm">
              <thead>
                <tr className="border-b border-slate-300 text-slate-500">
                  {columns.map((c) => (
                    <th key={c} className={`px-2 py-1 font-medium ${align(rows.map((r) => r[c]))}`}>
                      {WORDS[c] ?? c}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {rows.map((r, i) => (
                  <tr key={i} className="border-b border-slate-100">
                    {columns.map((c) => (
                      <td key={c} className={`px-2 py-1 ${align([r[c]])}`}>
                        {show(r[c], rows.some((x) => isFraction(x[c])) ? 1 : 0)}
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
            <p className="mt-3 text-xs text-slate-500">
              Measured on: {show(rows[0]?.env)} · run {run} · commit {show(rows[0]?.git_sha).slice(0, 12)}
            </p>
          </Card>
        )
      })}
      {jmh.charts.length === 0 && <StateView kind="empty">No charts</StateView>}
      {jmh.charts.map((c) => (
        <figure key={c.file} className="rounded border border-slate-200 bg-white p-4">
          <img src={`/charts/${encodeURIComponent(c.file)}`} alt={c.title} className="w-full max-w-3xl" />
          <figcaption className="mt-2 text-sm text-slate-600">
            {c.title}. Measured on: {c.env} · run {c.run_id}
          </figcaption>
        </figure>
      ))}
    </>
  )
}

type Value = string | number | null | undefined

function align(values: Value[]): string {
  return values.some((v) => typeof v === 'number') ? 'text-right font-mono' : 'text-left'
}

function isFraction(value: Value): boolean {
  return typeof value === 'number' && !Number.isInteger(value)
}

/** Numbers of one column have the same number of decimals. */
function show(value: Value, decimals = 0): string {
  if (value === null || value === undefined) return '—'
  return typeof value === 'number' ? value.toLocaleString('en', { minimumFractionDigits: decimals }) : (WORDS[value] ?? value)
}
