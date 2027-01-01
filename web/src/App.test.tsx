import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, describe, expect, it, vi } from 'vitest'
import App from './App.tsx'

afterEach(() => vi.unstubAllGlobals())

describe('App layout', () => {
  it('renders the header and the four nav links', () => {
    vi.stubGlobal('fetch', vi.fn(() => new Promise(() => {})))
    render(
      <MemoryRouter initialEntries={['/bench']}>
        <App />
      </MemoryRouter>,
    )
    expect(screen.getByRole('heading', { name: 'FirstCert' })).toBeInTheDocument()
    for (const [name, href] of [
      ['Results', '/'],
      ['Alerts', '/alerts'],
      ['Cluster', '/cluster'],
      ['Bench', '/bench'],
    ] as const) {
      expect(screen.getByRole('link', { name })).toHaveAttribute('href', href)
    }
  })

  it('shows the results at / and the alerts at /alerts', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn<typeof fetch>(async (url) =>
        String(url).startsWith('/api/alerts')
          ? new Response('{"items":[]}')
          : new Response('{"error":"not_found"}', { status: 404 }),
      ),
    )
    const page = render(
      <MemoryRouter initialEntries={['/']}>
        <App />
      </MemoryRouter>,
    )
    expect(await screen.findByText('No evaluation yet')).toBeInTheDocument()
    page.unmount()
    render(
      <MemoryRouter initialEntries={['/alerts']}>
        <App />
      </MemoryRouter>,
    )
    expect(await screen.findByText('No alerts for this day')).toBeInTheDocument()
  })
})
