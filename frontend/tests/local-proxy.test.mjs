import test from 'node:test'
import assert from 'node:assert/strict'
import { isLocalRequest } from '../local-proxy.mjs'

test('allows only local hosts and same-origin browser requests', () => {
  const request = (headers) => ({ headers: { host: '127.0.0.1:5173', ...headers } })
  assert.equal(isLocalRequest(request({}), 5173), true)
  assert.equal(isLocalRequest(request({ origin: 'http://127.0.0.1:5173', 'sec-fetch-site': 'same-origin' }), 5173), true)
  assert.equal(isLocalRequest(request({ host: 'attacker.example:5173' }), 5173), false)
  assert.equal(isLocalRequest(request({ origin: 'https://attacker.example' }), 5173), false)
  assert.equal(isLocalRequest(request({ 'sec-fetch-site': 'cross-site' }), 5173), false)
  assert.equal(isLocalRequest(request({ 'sec-fetch-site': 'same-site' }), 5173), false)
})
