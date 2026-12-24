import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, describe, expect, it, vi } from 'vitest'
import App from './App.tsx'

afterEach(() => vi.unstubAllGlobals())

describe('App layout', () => {
  it('renders the header and the four nav links', () => {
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

  it('redirects / to the alerts', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"items":[]}')))
    render(
      <MemoryRouter initialEntries={['/']}>
        <App />
      </MemoryRouter>,
    )
    expect(await screen.findByRole('heading', { name: 'Alerts' })).toBeInTheDocument()
    expect(await screen.findByText('No alerts for this day')).toBeInTheDocument()
  })
})
