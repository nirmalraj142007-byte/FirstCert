import { ApiError, type Alert, type Cluster, type Results } from './types.ts'

/** The only way the app reads the API. */
export async function getAlerts(day: string, limit: number, signal?: AbortSignal): Promise<Alert[]> {
  const query = new URLSearchParams({ day, limit: String(limit) })
  const response = await fetch(`/api/alerts?${query}`, { signal })
  if (!response.ok) throw new ApiError(response.status, await badField(response))
  const body = (await response.json()) as { items: Alert[] }
  return body.items
}

/** The newest job, or the one with this number. */
export async function getCluster(job: string | null, signal?: AbortSignal): Promise<Cluster> {
  const query = job === null ? '' : `?${new URLSearchParams({ job })}`
  const response = await fetch(`/api/cluster${query}`, { signal })
  if (!response.ok) throw new ApiError(response.status, await badField(response))
  return (await response.json()) as Cluster
}

/** A published results file; null if that has not been run yet. */
export async function getResult<N extends keyof Results>(
  name: N,
  signal?: AbortSignal,
): Promise<Results[N] | null> {
  const response = await fetch(`/api/results/${name}`, { signal })
  if (response.status === 404) return null
  if (!response.ok) throw new ApiError(response.status, null)
  return (await response.json()) as Results[N]
}

async function badField(response: Response): Promise<string | null> {
  try {
    const body = (await response.json()) as { field?: unknown }
    return typeof body.field === 'string' ? body.field : null
  } catch {
    return null // not JSON, for example an error page of a proxy
  }
}
