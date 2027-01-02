import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { Alert } from '../api/types.ts'
import AlertsPage from './AlertsPage.tsx'

afterEach(() => vi.unstubAllGlobals())

function alert(over: Partial<Alert>): Alert {
  return {
    place: 1,
    id: 1,
    detector: 'firstcert',
    leaf_hash: '00'.repeat(32),
    log: 'sycamore2027h1',
    entry_idx: 7,
    ct_time: '2026-12-23T10:00:00Z',
    name: 'paypal-login.example.com',
    skeleton: null,
    registrable: 'example.com',
    brand: 'paypal',
    match_type: 'EXACT',
    span: [0, 6],
    score: null,
    ...over,
  }
}

/** Answers every request with this status and body; returns the stub to inspect the calls. */
function stubFetch(status: number, body: unknown) {
  const stub = vi.fn<typeof fetch>(async () => new Response(JSON.stringify(body), { status }))
  vi.stubGlobal('fetch', stub)
  return stub
}

function open(url = '/alerts?day=2026-12-23') {
  return render(
    <MemoryRouter initialEntries={[url]}>
      <AlertsPage />
    </MemoryRouter>,
  )
}

/** The text around and inside the highlight. */
async function highlight(container: HTMLElement) {
  await screen.findByRole('table')
  const mark = container.querySelector('mark')
  if (!mark) throw new Error('nothing is highlighted')
  return {
    before: mark.previousSibling?.textContent ?? '',
    marked: mark.textContent,
    after: mark.nextSibling?.textContent ?? '',
  }
}

describe('AlertsPage', () => {
  it.each([
    ['start', 'paypal-login.example.com', [0, 6], '', '-login.example.com'],
    ['middle', 'my-paypal-login.example.com', [3, 9], 'my-', '-login.example.com'],
    ['end', 'secure-paypal.example.com', [7, 13], 'secure-', '.example.com'],
  ] as const)('highlights a span at the label %s', async (_, name, span, before, after) => {
    stubFetch(200, { items: [alert({ name, span: [...span] })] })
    const { container } = open()
    expect(await highlight(container)).toEqual({ before, marked: 'paypal', after })
  })

  it('shows an alert without a brand', async () => {
    stubFetch(200, {
      items: [alert({ name: 'xk3-f9.shop', brand: null, match_type: null, span: null, score: 5 })],
    })
    const { container } = open()
    expect(await screen.findByRole('cell', { name: 'no brand' })).toBeInTheDocument()
    expect(screen.getByRole('cell', { name: 'xk3-f9.shop' })).toBeInTheDocument()
    expect(screen.getByRole('cell', { name: '—' })).toBeInTheDocument()
    expect(container.querySelector('mark')).toBeNull()
  })

  it('shows the name and highlights inside what it looks like', async () => {
    stubFetch(200, {
      items: [alert({ name: 'xn--pypal-4ve.com', skeleton: 'paypal.com', span: [0, 6] })],
    })
    const { container } = open()
    expect(await highlight(container)).toEqual({ before: '', marked: 'paypal', after: '.com' })
    expect(screen.getByRole('cell', { name: /xn--pypal-4ve\.com/ })).toHaveTextContent(
      'xn--pypal-4ve.comlooks like paypal.com',
    )
  })

  it('renders HTML in a name as text, without elements or links', async () => {
    const name = '<img src=x onerror=alert(1)><a href=//evil>paypal</a>.com'
    const start = name.indexOf('paypal')
    stubFetch(200, { items: [alert({ name, span: [start, start + 6] })] })
    const { container } = open()
    await screen.findByRole('table')
    expect(container.querySelector('td')).toHaveTextContent(name)
    expect(container.querySelector('img')).toBeNull()
    expect(container.querySelector('a')).toBeNull()
    expect(container.querySelector('mark')).toHaveTextContent('paypal')
  })

  it('shows a dash for a missing score and the score otherwise', async () => {
    stubFetch(200, { items: [alert({ id: 1 }), alert({ id: 2, score: 0.5 })] })
    open()
    await screen.findByRole('table')
    expect(screen.getByRole('cell', { name: '—' })).toBeInTheDocument()
    expect(screen.getByRole('cell', { name: '0.500' })).toBeInTheDocument()
  })

  it('says when there are no alerts', async () => {
    stubFetch(200, { items: [] })
    open()
    expect(screen.getByRole('status')).toHaveTextContent('Loading')
    expect(await screen.findByText('No alerts for this day')).toBeInTheDocument()
  })

  it('says that alerts are no proof, whatever the answer is', async () => {
    stubFetch(200, { items: [alert({})] })
    open()
    expect(screen.getByText(/suspicious names, not proven phishing/)).toBeInTheDocument()
    await screen.findByRole('table')
    expect(screen.getByText(/suspicious names, not proven phishing/)).toBeInTheDocument()
  })

  it('shows the HTTP status of an error', async () => {
    stubFetch(503, { error: 'database_unavailable' })
    open()
    expect(await screen.findByRole('alert')).toHaveTextContent('HTTP 503')
  })

  it('asks for the day in the URL, or today in UTC', async () => {
    const stub = stubFetch(200, { items: [] })
    open('/alerts')
    await screen.findByText('No alerts for this day')
    const today = new Date().toISOString().slice(0, 10)
    expect(stub.mock.calls[0]?.[0]).toBe(`/api/alerts?day=${today}&limit=200`)
    expect(screen.getByLabelText('Day (UTC)')).toHaveValue(today)
  })

  it('aborts the request of the previous day', async () => {
    const signals: AbortSignal[] = []
    vi.stubGlobal(
      'fetch',
      vi.fn<typeof fetch>((_, init) => {
        if (init?.signal) signals.push(init.signal)
        return new Promise(() => {}) // never answers
      }),
    )
    open()
    fireEvent.change(screen.getByLabelText('Day (UTC)'), { target: { value: '2026-12-22' } })
    await waitFor(() => expect(signals).toHaveLength(2))
    expect(signals[0]?.aborted).toBe(true)
    expect(signals[1]?.aborted).toBe(false)
  })
})
