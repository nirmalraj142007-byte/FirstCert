import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router'
import { getAlerts } from '../api/client.ts'
import { ApiError, type Alert } from '../api/types.ts'

/** The most the API returns in one request. */
const LIMIT = 200

type Result = { day: string; items: Alert[] } | { day: string; error: string }

export default function AlertsPage() {
  const [params, setParams] = useSearchParams()
  const day = params.get('day') || new Date().toISOString().slice(0, 10)
  const [result, setResult] = useState<Result | null>(null)

  useEffect(() => {
    const request = new AbortController()
    getAlerts(day, LIMIT, request.signal).then(
      (items) => {
        if (!request.signal.aborted) setResult({ day, items })
      },
      (error: unknown) => {
        if (!request.signal.aborted) setResult({ day, error: describe(error) })
      },
    )
    return () => request.abort()
  }, [day])

  // A result of another day is out of date: the request for this day is still running.
  const current = result?.day === day ? result : null

  return (
    <section>
      <h2 className="text-lg font-medium">Alerts</h2>
      <p className="mt-2 max-w-2xl text-sm text-slate-600">
        Alerts are suspicious names, not proven phishing. FirstCert sees only the names in new certificates, not the
        websites, and harmless sites are among them.
      </p>
      <label className="mt-3 flex items-center gap-2 text-sm text-slate-600">
        Day (UTC)
        <input
          type="date"
          value={day}
          onChange={(e) =>
            setParams(e.target.value ? { day: e.target.value } : {}, { replace: true })
          }
          className="rounded border border-slate-300 bg-white px-2 py-1 text-slate-900"
        />
      </label>
      <div className="mt-4">
        {current === null ? (
          <p role="status" className="text-slate-600">
            Loading…
          </p>
        ) : 'error' in current ? (
          <p role="alert" className="text-red-700">
            {current.error}
          </p>
        ) : current.items.length === 0 ? (
          <p className="text-slate-600">No alerts for this day</p>
        ) : (
          <AlertTable items={current.items} />
        )}
      </div>
    </section>
  )
}

function describe(error: unknown): string {
  return error instanceof ApiError
    ? `Could not load alerts (HTTP ${error.status})`
    : 'Could not load alerts (no response)'
}

function AlertTable({ items }: { items: Alert[] }) {
  return (
    <>
      <p className="mb-2 text-sm text-slate-500">
        {items.length === LIMIT ? `First ${LIMIT} domains` : `Domains: ${items.length}`}, each with its best alert
      </p>
      <table className="w-full border-collapse bg-white text-sm">
        <thead>
          <tr className="border-b border-slate-300 text-left text-slate-500">
            <th className="px-3 py-2 font-medium">Name</th>
            <th className="px-3 py-2 font-medium">Brand</th>
            <th className="px-3 py-2 font-medium">Type</th>
            <th className="px-3 py-2 text-right font-medium">Score</th>
          </tr>
        </thead>
        <tbody>
          {items.map((a) => (
            <tr key={a.id} className="border-b border-slate-100 align-top">
              <td className="px-3 py-2 font-mono break-all">
                <Name alert={a} />
              </td>
              <td className="px-3 py-2">
                {a.brand ?? <span className="text-slate-500">no brand</span>}
              </td>
              <td className="px-3 py-2">{a.match_type ?? '—'}</td>
              <td className="px-3 py-2 text-right">{a.score === null ? '—' : a.score.toFixed(3)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  )
}

// Names come from whoever requested the certificate: they are rendered as text only, never as
// HTML and never as a link.
function Name({ alert }: { alert: Alert }) {
  if (alert.skeleton === null) return <Highlight text={alert.name} span={alert.span} />
  return (
    <>
      {alert.name}
      <span className="block text-slate-500">
        looks like <Highlight text={alert.skeleton} span={alert.span} />
      </span>
    </>
  )
}

function Highlight({ text, span }: { text: string; span: [number, number] | null }) {
  if (span === null) return <span>{text}</span>
  const [start, end] = span
  return (
    <span>
      {text.slice(0, start)}
      <mark className="rounded-sm bg-amber-200">{text.slice(start, end)}</mark>
      {text.slice(end)}
    </span>
  )
}
