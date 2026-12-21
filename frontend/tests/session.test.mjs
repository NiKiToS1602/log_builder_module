import test from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../session.js'

globalThis.location = { origin: 'https://logs.test' }

test('session reads omit CSRF, writes include it and logout accepts 204', async () => {
  const requests = []
  globalThis.fetch = async (url, options) => {
    requests.push(options)
    return options.method === 'GET' ? Response.json({ csrfToken: 'session-bound' }) : new Response(null, { status: 204 })
  }
  const session = await api('/api/v1/session')
  assert.equal(requests[0].headers['X-CSRF-Token'], undefined)
  assert.equal(await api('/auth/logout', { method: 'POST', csrfToken: session.csrfToken }), null)
  assert.equal(requests[1].headers['X-CSRF-Token'], 'session-bound')
  assert.equal(requests[1].redirect, 'error')
  await assert.rejects(api('/api/v1/journals', { method: 'POST' }), { status: 403 })
  await assert.rejects(api('//external.test', { method: 'DELETE', csrfToken: 'secret' }), TypeError)
  assert.equal(requests.length, 2)
})

test('expired sessions and outages are distinct, no automatic write retries', async () => {
  let calls = 0
  for (const status of [401, 403, 503]) {
    globalThis.fetch = async () => {
      calls++
      return new Response(null, { status })
    }
    await assert.rejects(api('/api/v1/journals', { method: 'PUT', csrfToken: 'csrf' }), { status })
  }
  assert.equal(calls, 3)
})
