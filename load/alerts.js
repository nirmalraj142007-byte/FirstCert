// Requests to /api/alerts at a constant rate, for a random replay day and detector; 30% with a
// brand, 20% for the next page of an earlier answer. Run it with load/run.sh.
//   BASE_URL     the server, which must have no rate limit for this client (FC_RATE_ALLOWLIST)
//   K6_SCENARIO  smoke (default), rate_10, rate_50, rate_100 or all
//   DURATION     of each rate, 5m by default
import { check, fail } from 'k6'
import http from 'k6/http'

const BASE = __ENV.BASE_URL || 'http://localhost:8080'
const CHOSEN = __ENV.K6_SCENARIO || 'smoke'
const DURATION = __ENV.DURATION || '5m'

function rate(perSecond, duration) {
  return {
    executor: 'constant-arrival-rate',
    rate: perSecond,
    timeUnit: '1s',
    duration,
    preAllocatedVUs: perSecond * 2,
    maxVUs: perSecond * 10,
  }
}

const SCENARIOS = {
  smoke: rate(5, '30s'),
  rate_10: rate(10, DURATION),
  rate_50: rate(50, DURATION),
  rate_100: rate(100, DURATION),
}
if (CHOSEN !== 'all' && !SCENARIOS[CHOSEN]) throw new Error(`unknown K6_SCENARIO ${CHOSEN}`)

function chosen() {
  if (CHOSEN !== 'all') return { [CHOSEN]: SCENARIOS[CHOSEN] }
  // One after another.
  const seconds = { m: 60, s: 1 }[DURATION.slice(-1)] * Number(DURATION.slice(0, -1))
  return Object.fromEntries(
    ['rate_10', 'rate_50', 'rate_100'].map((name, i) => [
      name,
      { ...SCENARIOS[name], startTime: `${i * (seconds + 10)}s` },
    ]),
  )
}

const scenarios = chosen()
const thresholds = { http_req_failed: ['rate<0.001'], checks: ['rate==1'], dropped_iterations: ['count==0'] }
if (scenarios.rate_50) thresholds['http_req_duration{scenario:rate_50}'] = ['p(99)<300']

export const options = {
  scenarios,
  thresholds,
  summaryTrendStats: ['min', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
}

const pick = (list) => list[Math.floor(Math.random() * list.length)]

/** The days that have alerts, and brands that occur among them. */
export function setup() {
  const stats = http.get(`${BASE}/api/stats${__ENV.DAYS ? `?${__ENV.DAYS}` : ''}`)
  const days = stats.status === 200 ? stats.json('items') : []
  if (days.length === 0) fail(`no day with alerts: HTTP ${stats.status}`)
  const brands = new Set()
  for (const d of days.filter((d) => d.detector === 'firstcert')) {
    const page = http.get(`${BASE}/api/alerts?day=${d.day}&k=2000&limit=200`)
    for (const a of page.json('items')) if (a.brand) brands.add(a.brand)
  }
  return { days: days.map(({ day, detector }) => ({ day, detector })), brands: [...brands] }
}

let next = null // the address of a next page, one for each virtual user

export default function (data) {
  let url
  if (next !== null && Math.random() < 0.2) {
    url = next
    next = null
  } else {
    const { day, detector } = pick(data.days)
    url = `${BASE}/api/alerts?day=${day}&detector=${detector}&k=2000`
    if (data.brands.length > 0 && Math.random() < 0.3) url += `&brand=${encodeURIComponent(pick(data.brands))}`
  }
  const response = http.get(url, { tags: { name: '/api/alerts' } })
  const ok = check(response, { 'a page of alerts': (r) => r.status === 200 && Array.isArray(r.json('items')) })
  const cursor = ok ? response.json('next_cursor') : null
  if (cursor) next = `${url.replace(/&cursor=.*/, '')}&cursor=${cursor}`
}
