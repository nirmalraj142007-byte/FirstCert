import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { describe, expect, it } from 'vitest'
import App from './App.tsx'

describe('App layout', () => {
  it('renders the header and the four nav links', () => {
    render(
      <MemoryRouter>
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
})
