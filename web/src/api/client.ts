import { ApiError, type Alert } from './types.ts'

/** The only way the app reads the API. */
export async function getAlerts(day: string, limit: number, signal?: AbortSignal): Promise<Alert[]> {
  const query = new URLSearchParams({ day, limit: String(limit) })
  const response = await fetch(`/api/alerts?${query}`, { signal })
  if (!response.ok) throw new ApiError(response.status, await badField(response))
  const body = (await response.json()) as { items: Alert[] }
  return body.items
}

async function badField(response: Response): Promise<string | null> {
  try {
    const body = (await response.json()) as { field?: unknown }
    return typeof body.field === 'string' ? body.field : null
  } catch {
    return null // not JSON, for example an error page of a proxy
  }
}
