import type { ReactNode } from 'react'
import { getResult } from '../api/client.ts'
import type { Jmh, Predictions, ResultTable } from '../api/types.ts'
import { Card } from '../components/Card.tsx'
import { DemoLabel, StateView } from '../components/StateView.tsx'
import { StatusBadge } from '../components/StatusBadge.tsx'
import { demoLoaders, useDemoState } from '../hooks/useDemoState.ts'
import { usePolling } from '../hooks/usePolling.ts'

/** Words for the columns and values known today; anything new is shown under its own name. */
const WORDS: Record<string, string> = {
  path: 'Matches',
  engine: 'Engine',
  brands: 'Brands',
  actual_brands: 'Brands in the list',
  per: 'Time per',
  sample: 'Sample',
  ns: 'ns',
  ci_low: 'from (99.9%)',
  ci_high: 'to (99.9%)',
  per_second: 'Per second',
  median_ns: 'Median, ns',
  bytes: 'Bytes',
  note: 'Note',
  exact: 'exact',
  typo: 'exact + typo',
  approx: 'exact + typo + approximate',
  full: 'whole pipeline',
  entry: 'log entry',
  custom: 'FirstCert index',
  ahocorasick: 'Aho-Corasick (library)',
  naive: 'naive search',
  structure: 'Structure',
  bytes_per_brand: 'Bytes per brand',
  objects: 'Objects',
  compact_headers: 'Object headers',
  true: 'compact',
  false: 'normal',
  brand_index: 'FirstCert index',
  hashmap_int_array: 'HashMap<String,int[]>',
  hashmap_list: 'HashMap<String,List<Integer>>',
}
const ORIGIN = ['run_id', 'env', 'git_sha']
const TONES: Record<string, 'good' | 'bad'> = { met: 'good', missed: 'bad' }

interface Loaded {
  jmh: Jmh | null
  jol: ResultTable | null
  predictions: Predictions | null
}

async function load(signal: AbortSignal): Promise<Loaded> {
  const [jmh, jol, predictions] = await Promise.all([
    getResult('jmh', signal),
    getResult('jol', signal),
    getResult('predictions', signal),
  ])
  return { jmh, jol, predictions }
}

const NOTHING: Loaded = { jmh: null, jol: null, predictions: null }
const DEMOS = demoLoaders<Loaded>(NOTHING, {
  ...NOTHING,
  jmh: { run_id: 'none', env: 'local', git_sha: 'none', columns: [], rows: [], charts: [] },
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
        {data && Object.values(data).every((r) => r === null) && <StateView kind="empty">No benchmark yet</StateView>}
        {data?.predictions && <PredictionCard rows={data.predictions.rows} />}
        {data?.jmh && <Benchmarks jmh={data.jmh} />}
        {data?.jol && (
          <Runs table={data.jol} title="Memory of the index and of hash maps with the same keys (JOL)">
            The index includes its watchlist and the filter for popular domains, the maps hold the keys alone.
          </Runs>
        )}
      </div>
    </section>
  )
}

/** What was predicted before anything was measured, also where it was wrong. */
function PredictionCard({ rows }: { rows: Predictions['rows'] }) {
  return (
    <Card title="Predictions of 21 December 2026 and results">
      <div className="overflow-x-auto">
        <table className="w-full border-collapse text-sm">
          <thead>
            <tr className="border-b border-slate-300 text-left text-slate-500">
              {['Prediction', 'Predicted', 'Measured', 'Result', 'Run'].map((h) => (
                <th key={h} className="px-2 py-1 font-medium">
                  {h}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.prediction} className="border-b border-slate-100 align-top">
                <td className="px-2 py-1">
                  {r.prediction}
                  {r.note && <span className="block text-xs text-slate-500">{r.note}</span>}
                </td>
                <td className="px-2 py-1">{r.predicted}</td>
                <td className="px-2 py-1">{r.measured ?? '—'}</td>
                <td className="px-2 py-1 whitespace-nowrap">
                  <StatusBadge tone={TONES[r.result] ?? 'neutral'}>{r.result}</StatusBadge>
                </td>
                <td className="px-2 py-1 text-xs text-slate-500">{r.run_id ? `${r.env} · ${r.run_id}` : '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </Card>
  )
}

function Benchmarks({ jmh }: { jmh: Jmh }) {
  return (
    <>
      {jmh.rows.length === 0 && <StateView kind="empty">No measurements in this run</StateView>}
      {jmh.charts.length === 0 && <StateView kind="empty">No charts</StateView>}
      {jmh.charts.map((c) => (
        <figure key={c.file} className="rounded border border-slate-200 bg-white p-4">
          <img src={`/charts/${encodeURIComponent(c.file)}`} alt={c.title} className="w-full max-w-3xl" />
          <figcaption className="mt-2 text-sm text-slate-600">
            {c.title}. Measured on: {c.env} · run {c.run_id}
          </figcaption>
        </figure>
      ))}
      <Runs table={jmh} title="Time to match one name or one log entry (JMH)">
        One thread. “Whole pipeline” is the work on a log entry: decode, extract the names, normalize, match, score.
      </Runs>
    </>
  )
}

/** A card for each run, the newest first, without the columns that it leaves empty. */
function Runs({ table, title, children }: { table: ResultTable; title: string; children: ReactNode }) {
  const runs = [...new Set(table.rows.map((r) => String(r.run_id)))].sort().reverse()
  return runs.map((run) => {
    const rows = table.rows.filter((r) => String(r.run_id) === run)
    const columns = table.columns.filter((c) => !ORIGIN.includes(c) && rows.some((r) => r[c] !== null))
    return (
      <Card key={run} title={title}>
        <p className="mb-2 text-sm text-slate-600">{children}</p>
        <div className="overflow-x-auto">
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
        </div>
        <p className="mt-3 text-xs text-slate-500">
          Measured on: {show(rows[0]?.env)} · run {run} · commit {show(rows[0]?.git_sha).slice(0, 12)}
        </p>
      </Card>
    )
  })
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
