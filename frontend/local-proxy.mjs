import { readFile } from 'node:fs/promises'

function property(contents, name) {
  return contents.match(new RegExp('^' + name + '=(.*)$', 'm'))?.[1].trim() ?? ''
}

export function isLocalRequest(request, port) {
  const origins = new Set(['http://127.0.0.1:' + port, 'http://localhost:' + port])
  return origins.has('http://' + request.headers.host)
    && (!request.headers.origin || origins.has(request.headers.origin))
    && (!request.headers['sec-fetch-site'] || ['same-origin', 'none'].includes(request.headers['sec-fetch-site']))
}

export async function proxyDirectory(request, response) {
  const headers = {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Pragma': 'no-cache',
    'X-Content-Type-Options': 'nosniff',
    'Cross-Origin-Resource-Policy': 'same-origin',
  }
  try {
    const contents = await readFile(new URL('../backend/.env', import.meta.url), 'utf8')
    const token = property(contents, 'CLEARBARN_LOCAL_PREVIEW_TOKEN')
    const enabled = property(contents, 'CLEARBARN_LOCAL_PREVIEW_ENABLED') === 'true'
    const origin = new URL(property(contents, 'CLEARBARN_LOCAL_BACKEND_URL') || 'http://127.0.0.1:18081')
    if (!enabled || token.length < 32 || origin.protocol !== 'http:' || origin.hostname !== '127.0.0.1'
      || origin.username || origin.password || origin.search || origin.hash || origin.pathname !== '/') {
      response.writeHead(503, headers).end(JSON.stringify({ error: 'Local preview is not configured' }))
      return
    }
    const upstream = await fetch(new URL('/api/v1/directory', origin), {
      headers: { Authorization: 'Bearer ' + token, Accept: 'application/json' },
      redirect: 'error', signal: AbortSignal.timeout(15000),
    })
    let body = JSON.stringify({ error: 'Directory unavailable' })
    if (upstream.ok) {
      const data = await upstream.json()
      const legalEntities = JSON.parse(property(contents, 'CLEARBARN_LOCAL_LOCATION_LEGAL_ENTITIES') || '{}')
      for (const location of data.locations) {
        const name = legalEntities[String(location.id)]
        if (!location.legal_entity?.name?.trim() && typeof name === 'string' && name.trim()) {
          location.legal_entity = { ...location.legal_entity, name: name.trim() }
        }
      }
      body = JSON.stringify(data)
    }
    response.writeHead(upstream.status, headers).end(request.method === 'HEAD' ? undefined : body)
  } catch {
    response.writeHead(503, headers).end(JSON.stringify({ error: 'Directory unavailable' }))
  }
}
