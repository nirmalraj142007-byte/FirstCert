// 50 open cluster pages: each asks /api/cluster once a second. Run it with load/run.sh.
//   BASE_URL  the server, which must have no rate limit for this client (FC_RATE_ALLOWLIST)
//   DURATION  5m by default
import { check, sleep } from 'k6'
import http from 'k6/http'

const BASE = __ENV.BASE_URL || 'http://localhost:8080'

export const options = {
  vus: 50,
  duration: __ENV.DURATION || '5m',
  thresholds: { http_req_failed: ['rate<0.001'], checks: ['rate==1'] },
  summaryTrendStats: ['min', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
}

export default function () {
  const response = http.get(`${BASE}/api/cluster`)
  check(response, { 'the state of a job': (r) => r.status === 200 && Array.isArray(r.json('units')) })
  sleep(Math.max(0, 1 - response.timings.duration / 1000))
}
