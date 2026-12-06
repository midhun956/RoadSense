import { createServer } from 'node:http'
import { pathToFileURL } from 'node:url'
import { performance } from 'node:perf_hooks'

// Run one instance behind HTTPS so every installation uses the same upstream budget.
export function createSearchHandler({
  endpoint = 'https://nominatim.openstreetmap.org/search',
  request = fetch,
  now = () => performance.now(),
} = {}) {
  const cache = new Map()
  let inFlight
  let nextRequest = now() + 1000
  return async function search(req, res) {
    function send(status, value, headers = {}) {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', ...headers })
      res.end(JSON.stringify(value))
    }
    if (!req.url.startsWith('/search?')) return send(404, {})
    const url = new URL(req.url, 'http://localhost')
    if (req.method !== 'GET' || url.pathname !== '/search') return send(404, {})
    const query = (url.searchParams.get('q') ?? '').trim().replace(/\s+/g, ' ')
    if (query.length < 2 || query.length > 256) return send(400, { error: 'Invalid query' })
    const upstream = new URL(endpoint)
    upstream.searchParams.set('q', query)
    upstream.searchParams.set('format', 'jsonv2')
    upstream.searchParams.set('limit', '6')
    const box = url.searchParams.get('viewbox')
    if (box !== null) {
      const coords = box.split(',')
      if (coords.length !== 4 || coords.some((v, i) =>
        !/^-?\d+(\.\d+)?$/.test(v) || Math.abs(Number(v)) > (i % 2 === 0 ? 180 : 90)
      )) return send(400, { error: 'Invalid viewbox' })
      upstream.searchParams.set('viewbox', coords.map(v => Number(v).toFixed(2)).join(','))
    }
    const key = upstream.href
    const hit = cache.get(key)
    if (hit && hit.expires > now()) return send(200, hit.places)
    if (inFlight?.key !== key) {
      if (inFlight || now() < nextRequest) {
        const seconds = Math.max(1, Math.ceil((nextRequest - now()) / 1000))
        return send(429, { error: 'Search busy' }, { 'Retry-After': String(seconds) })
      }
      async function load() {
        const response = await request(upstream, {
          headers: { 'User-Agent': 'RoadSense-PlaceSearch/1.0', Accept: 'application/json' },
          redirect: 'error', signal: AbortSignal.timeout(9000),
        })
        if (!response.ok) {
          if (response.status === 429 || response.status === 503) {
            const retry = response.headers.get('Retry-After')
            const seconds = retry && /^\d+$/.test(retry) ? Number(retry) : (Date.parse(retry) - Date.now()) / 1000
            nextRequest = now() + 1000 * (Number.isFinite(seconds) ? Math.max(seconds, 1) : 60)
          }
          throw Error('Upstream unavailable')
        }
        const places = await response.json()
        if (!Array.isArray(places)) throw Error('Invalid response')
        cache.delete(key)
        if (cache.size >= 1024) cache.delete(cache.keys().next().value)
        cache.set(key, { places, expires: now() + 3600000 })
        return places
      }
      inFlight = { key, result: load().finally(() => {
        nextRequest = Math.max(nextRequest, now() + 1000)
        inFlight = undefined
      }) }
    }
    try {
      send(200, await inFlight.result)
    } catch {
      send(503, { error: 'Search unavailable' })
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  createServer(createSearchHandler({ endpoint: process.env.NOMINATIM_SEARCH_URL }))
    .listen(Number(process.env.PORT ?? 8080), '127.0.0.1')
}
