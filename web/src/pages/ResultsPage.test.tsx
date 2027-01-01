import { act, render, screen, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { Headline, Jmh, Predictions, RecallRow, ResultTable } from '../api/types.ts'
import BenchPage from './BenchPage.tsx'
import ResultsPage from './ResultsPage.tsx'

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

const origin = { run_id: '20270120T000000Z-abcdef', env: 'aws', git_sha: '0'.repeat(40) } as const

const row = (over: Partial<RecallRow>): RecallRow => ({
  detector: 'firstcert',
  k: 2000,
  alerts_per_day: 2000,
  domains: 'all',
  caught: 100,
  caught_plain_k: 90,
  n: 400,
  ...over,
})

function open(files: Record<string, unknown>, page = <ResultsPage />, url = '/') {
  const stub = vi.fn<typeof fetch>(async (input) => {
    const body = files[String(input).replace('/api/results/', '')]
    return body === undefined ? new Response('{"error":"not_found"}', { status: 404 }) : new Response(JSON.stringify(body))
  })
  vi.stubGlobal('fetch', stub)
  render(<MemoryRouter initialEntries={[url]}>{page}</MemoryRouter>)
  return stub
}

describe('ResultsPage', () => {
  it('says that there is no evaluation yet, without any number, and asks only once', async () => {
    vi.useFakeTimers()
    const stub = open({})
    await act(() => vi.advanceTimersByTimeAsync(5000))
    expect(screen.getByText('No evaluation yet')).toBeInTheDocument()
    expect(document.body.textContent).not.toMatch(/[0-9]%/)
    expect(stub).toHaveBeenCalledTimes(4)
  })

  it('shows missing detectors as not run, few domains in amber and the alerts beside the percentage', async () => {
    const headline: Headline = {
      ...origin,
      rows: [row({}), row({ domains: 'own', n: 299, caught: 30 }), row({ k: 500, alerts_per_day: 480, caught: 20 })],
      ratio: null,
      lead: null,
      notes: ['2 January was a quiet day.'],
    }
    open({ headline })
    const main = (await screen.findByText('All detectors at 2,000 alerts a day (main number)')).closest('section') as HTMLElement
    const firstcert = within(main).getByRole('row', { name: /FirstCert/ })
    expect(firstcert).toHaveTextContent('25.0% (100 of 400, 2,000 alerts a day)')
    expect(within(main).getByText('N = 299, fewer than 300')).toHaveClass('bg-amber-100')
    expect(within(main).getByRole('row', { name: /dnstwist/ })).toHaveTextContent('dnstwistnot runnot runnot run')
    expect(screen.getByText(/The main number was changed from 500 to 2,000/)).toBeInTheDocument()
    expect(screen.getAllByText(/480 alerts a day/).length).toBeGreaterThan(0)
    expect(screen.getByText('2 January was a quiet day.')).toBeInTheDocument()
    expect(screen.getAllByText('No evaluation yet')).toHaveLength(4)
    expect(screen.getAllByText(/Own domains:/)[0]).toHaveTextContent('Own domains: 10.0% (30 of 299, 2,000 alerts a day)')
    expect(document.querySelector('[style]')).toBeNull()
  })

  it('has a demo without numbers', async () => {
    open({}, <ResultsPage />, '/?state=partial')
    expect((await screen.findAllByText('not run')).length).toBeGreaterThan(10)
    expect(screen.getByText('Demo state')).toBeInTheDocument()
    expect(document.body.textContent).not.toMatch(/[0-9]%|Measured on/)
  })
})

describe('BenchPage', () => {
  it('shows whatever columns and engines there are, and the origin of a chart', async () => {
    const jmh: Jmh = {
      ...origin,
      columns: ['path', 'engine', 'p99', 'run_id', 'env', 'git_sha'],
      rows: [
        { path: 'typo', engine: 'custom', p99: 1234.5, ...origin },
        { path: 'typo', engine: 'brand-new', p99: null, ...origin },
      ],
      charts: [{ ...origin, file: 'scaling.svg', title: 'Time per name' }],
    }
    open({ jmh }, <BenchPage />)
    expect((await screen.findAllByRole('columnheader')).map((h) => h.textContent)).toEqual(['Matches', 'Engine', 'p99'])
    expect(screen.getByRole('row', { name: 'exact + typo FirstCert index 1,234.5' })).toBeInTheDocument()
    expect(screen.getByRole('row', { name: 'exact + typo brand-new —' })).toBeInTheDocument()
    expect(screen.getByRole('img', { name: 'Time per name' })).toHaveAttribute('src', '/charts/scaling.svg')
    expect(screen.getByText(/Time per name\. Measured on: aws/)).toBeInTheDocument()
  })

  it('shows every prediction beside its result, also missed ones and those without a result', async () => {
    const none = { run_id: null, env: null, git_sha: null }
    const predictions: Predictions = {
      ...origin,
      rows: [
        { prediction: 'Index', predicted: 'at least 50,000 names/s', measured: '70,000 names/s', result: 'met', note: null, ...origin },
        { prediction: 'Naive search', predicted: 'at most 200 names/s', measured: '318 names/s', result: 'missed', note: 'Faster.', ...origin },
        { prediction: 'Recall', predicted: '20 to 40%', measured: null, result: 'not measured yet', note: null, ...none },
      ],
    }
    open({ predictions }, <BenchPage />)
    expect(await screen.findByRole('row', { name: /^Naive search ?Faster\. at most 200 names\/s 318 names\/s .*missed aws/ })).toBeInTheDocument()
    expect(screen.getByText('missed').className).toContain('red')
    expect(screen.getByText('met').className).toContain('green')
    expect(screen.getByRole('row', { name: /^Recall 20 to 40% — .*not measured yet —$/ })).toBeInTheDocument()
  })

  it('tells a log entry from a name, and why something was not measured', async () => {
    const columns = ['path', 'per', 'ns', 'median_ns', 'note']
    const jmh: Jmh = {
      ...origin,
      columns,
      rows: [
        { path: 'full', per: 'entry', ns: 400_000.5, median_ns: null, note: null, ...origin },
        { path: 'typo', per: null, ns: null, median_ns: null, note: 'not measured: does not fit', ...origin },
      ],
      charts: [],
    }
    const jol: ResultTable = { ...origin, columns: ['structure', 'bytes', 'compact_headers'], rows: [{ structure: 'hashmap_int_array', bytes: 1000, compact_headers: 'true', ...origin }] }
    open({ jmh, jol }, <BenchPage />)
    expect(await screen.findByRole('row', { name: 'whole pipeline log entry 400,000.5 —' })).toBeInTheDocument()
    expect(screen.getByRole('row', { name: 'exact + typo — — not measured: does not fit' })).toBeInTheDocument()
    expect(screen.queryByText('Median, ns')).toBeNull()
    expect(screen.getByRole('row', { name: 'HashMap<String,int[]> 1,000 compact' })).toBeInTheDocument()
  })

  it('says when there is no benchmark', async () => {
    open({}, <BenchPage />)
    expect(await screen.findByText('No benchmark yet')).toBeInTheDocument()
  })
})
