import { NavLink, Route, Routes } from 'react-router'
import AlertsPage from './pages/AlertsPage.tsx'
import BenchPage from './pages/BenchPage.tsx'
import ClusterPage from './pages/ClusterPage.tsx'
import ResultsPage from './pages/ResultsPage.tsx'

const links = [
  { to: '/', label: 'Results', end: true },
  { to: '/alerts', label: 'Alerts', end: false },
  { to: '/cluster', label: 'Cluster', end: false },
  { to: '/bench', label: 'Bench', end: false },
] as const

export default function App() {
  return (
    <div className="min-h-screen bg-slate-50 text-slate-900">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-5xl items-center gap-8 px-4 py-3">
          <h1 className="text-xl font-semibold">FirstCert</h1>
          <nav className="flex gap-4">
            {links.map((l) => (
              <NavLink
                key={l.to}
                to={l.to}
                end={l.end}
                className={({ isActive }) =>
                  isActive ? 'font-medium text-slate-900' : 'text-slate-500 hover:text-slate-900'
                }
              >
                {l.label}
              </NavLink>
            ))}
          </nav>
        </div>
      </header>
      <main className="mx-auto max-w-5xl px-4 py-6">
        <Routes>
          <Route path="/" element={<ResultsPage />} />
          <Route path="/alerts" element={<AlertsPage />} />
          <Route path="/cluster" element={<ClusterPage />} />
          <Route path="/bench" element={<BenchPage />} />
        </Routes>
      </main>
    </div>
  )
}
