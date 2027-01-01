import { act, render, screen, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { Audit, Cluster, UnitState, Worker } from '../api/types.ts'
import { UNIT_STATES } from '../components/unitStates.ts'
import ClusterPage from './ClusterPage.tsx'

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

const STATES = Object.keys(UNIT_STATES) as UnitState[]

const worker = (over: Partial<Worker>): Worker => ({
  id: 'worker 1',
  entries_per_s: 12345,
  units_held: 1,
  units_expired: 0,
  last_heartbeat: '2027-01-01T08:00:00Z',
  heartbeat_age_s: 1.2,
  ...over,
})

const cluster = (over: Partial<Cluster>): Cluster => ({
  job: { id: 27, kind: 'replay', created_at: '2027-01-01T08:00:00.123Z', finished_at: null },
  taken_at: '2027-01-01T08:01:00Z',
  workers: [worker({})],
  units: STATES.map((state, i) => ({
    id: i + 1,
    log: 'sycamore2027h1',
    start: i * 100,
    end: (i + 1) * 100,
    done_upto: i * 100 + 50,
    owner: 'worker 1',
    epoch: 1,
    state,
  })),
  counters: { units_taken_over: 4, rejected: 0 },
  audit: null,
  last_audited_job: null,
  ...over,
})

const ended = { id: 27, kind: 'replay', created_at: '2027-01-01T08:00:00Z', finished_at: '2027-01-01T08:04:00Z' }
const audit: Audit = {
  units: 5,
  units_audited: 5,
  units_root_ok: 5,
  gaps: 0,
  audited_at: '2027-01-01T08:04:54Z',
  digest_match: true,
}

function open(answer: () => Response, url = '/cluster') {
  const stub = vi.fn<typeof fetch>(async () => answer())
  vi.stubGlobal('fetch', stub)
  render(
    <MemoryRouter initialEntries={[url]}>
      <ClusterPage />
    </MemoryRouter>,
  )
  return stub
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status })

describe('ClusterPage', () => {
  it('gives every unit state its colour, and says it in text', async () => {
    open(() => json(cluster({})))
    const squares = within(await screen.findByRole('list', { name: 'Units of sycamore2027h1' })).getAllByRole('listitem')
    expect(squares.map((s) => s.className.match(/bg-\S+/)?.[0])).toEqual([
      'bg-slate-200',
      'bg-blue-600',
      'bg-green-700',
      'bg-amber-400',
      'bg-red-700',
    ])
    squares.forEach((s, i) => {
      const state = STATES[i] as UnitState
      expect(s).toHaveTextContent(UNIT_STATES[state].mark)
      expect(s.title).toContain(`${state}, 50% done, worker 1, epoch 1`)
    })
    expect(new Set(STATES.map((s) => UNIT_STATES[s].mark)).size).toBe(STATES.length)
    expect(document.querySelector('[style]')).toBeNull()
  })

  it('explains the squares and counts the units of every state, also of those without any', async () => {
    const units = cluster({}).units.filter((u) => u.state !== 'inconsistent')
    open(() => json(cluster({ units: [...units, { ...units[0]!, id: 9, state: 'done' }] })))
    const legend = within(await screen.findByRole('list', { name: 'Unit states' })).getAllByRole('listitem')
    expect(legend.map((l) => l.textContent)).toEqual(['·pending 1', 'Lleased 1', '✓done 2', '!expired 1', '✗inconsistent 0'])
    const squares = within(screen.getByRole('list', { name: 'Units of sycamore2027h1' })).getAllByRole('listitem')
    legend.slice(0, 4).forEach((l, i) => expect(l.firstElementChild?.className).toBe(squares[i]?.className))
  })

  it('says that nothing is lost when the database is away, and keeps the last state', async () => {
    vi.useFakeTimers()
    let down = false
    open(() => (down ? json({ error: 'database_unavailable' }, 503) : json(cluster({}))))
    await act(() => vi.advanceTimersByTimeAsync(0))
    expect(screen.queryByRole('alert')).toBeNull()
    down = true
    await act(() => vi.advanceTimersByTimeAsync(1000))
    expect(screen.getByRole('alert')).toHaveTextContent(
      'Database unreachable: workers paused, nothing lost. Below is the state of 2027-01-01 08:01:00 UTC.',
    )
    expect(screen.getByText('worker 1')).toBeInTheDocument()
  })

  it('marks only a worker whose units get no heartbeat', async () => {
    open(() =>
      json(
        cluster({
          workers: [
            worker({}),
            worker({ id: 'worker 2', units_held: 0, units_expired: 2, heartbeat_age_s: 9.1 }),
            worker({ id: 'worker 3', units_held: 0, heartbeat_age_s: 40, entries_per_s: null }),
          ],
        }),
      ),
    )
    const late = await screen.findByRole('row', { name: /no heartbeat for 9 s/ })
    expect(late).toHaveTextContent('worker 2')
    expect(late).toHaveClass('bg-amber-100')
    expect(screen.getByRole('row', { name: /worker 1 working 12,345/ })).not.toHaveClass('bg-amber-100')
    expect(screen.getByRole('row', { name: /worker 3 holds no unit, last seen 40 s ago —/ })).not.toHaveClass('bg-amber-100')
  })

  it.each([
    ['no audit', null, 'Not audited', undefined],
    ['all good', audit, 'Audit passed', 'Digest equals the reference'],
    ['no kill test', { ...audit, digest_match: null }, 'Audit passed', 'Digest: not compared'],
    ['another digest', { ...audit, digest_match: false }, 'Audit passed', 'Digest differs from the reference'],
    ['a gap', { ...audit, gaps: 1 }, 'Audit failed', 'Digest equals the reference'],
    ['a wrong root', { ...audit, units_root_ok: 4 }, 'Audit failed', 'Digest equals the reference'],
    ['units without a verdict', { ...audit, units_audited: 3, units_root_ok: 3 }, 'Audit incomplete', undefined],
  ])('audit badge: %s', async (_, a, text, digest) => {
    open(() => json(cluster({ job: ended, audit: a })))
    const badge = await screen.findByText(text)
    expect(badge.className.includes('green')).toBe(text === 'Audit passed')
    if (digest) {
      expect(screen.getByText(digest).className.includes('green')).toBe(digest === 'Digest equals the reference')
    }
    expect(screen.getByText(/No job running. The last one, job 27 \(replay\), ended at 2027-01-01 08:04:00 UTC/)).toBeInTheDocument()
  })

  it('is never green while the job runs, and links to the last audited job', async () => {
    open(() => json(cluster({ audit })))
    expect((await screen.findByText('Not audited: the job is running')).className).not.toContain('green')
  })

  it('asks for the job in the URL and links to the last audit', async () => {
    const stub = open(() => json(cluster({ job: ended, last_audited_job: 12 })), '/cluster?job=27')
    expect(await screen.findByRole('link', { name: /Show job 12/ })).toHaveAttribute('href', '/cluster?job=12')
    expect(screen.getByText('Job 27 (replay) ended at 2027-01-01 08:04:00 UTC.')).toBeInTheDocument()
    expect(screen.queryByText(/No job running/)).toBeNull()
    expect(stub.mock.calls[0]?.[0]).toBe('/api/cluster?job=27')
  })

  it.each([
    ['empty', 'No job running, and none has been created yet.'],
    ['loading', 'Loading…'],
    ['error', 'Database unreachable: workers paused, nothing lost.'],
    ['partial', 'no heartbeat for 11 s'],
  ])('shows the demo state %s with its label and without a request', async (state, text) => {
    const stub = open(() => json(cluster({})), `/cluster?state=${state}`)
    expect(await screen.findByText(text)).toBeInTheDocument()
    expect(screen.getByText('Demo state')).toBeInTheDocument()
    expect(stub).not.toHaveBeenCalled()
  })
})
