import test from 'node:test'
import assert from 'node:assert/strict'

let counter = 0
async function freshDirectory() {
  return import('../data.js?test=' + ++counter)
}

test('loads real catalog once, shares concurrent requests and derives positions', async () => {
  let requests = 0
  globalThis.fetch = async (url, options) => {
    requests++
    assert.equal(url, '/api/v1/directory')
    assert.equal(options.cache, 'no-store')
    assert.equal(options.headers, undefined)
    return { ok: true, json: async () => ({
      employees: [{ member_uid: 'member-1', full_name: 'Тест', status: 'active', positions: [{ id: 7, name: 'Бариста' }] }],
      locations: [{ id: 3, name: 'Филиал', status: 'active' }], syncedAt: '2026-11-28T10:00:00Z',
    }) }
  }
  const { directory, journalDirectory } = await freshDirectory()
  assert.deepEqual(journalDirectory(), { employees: [], locations: [] })
  await Promise.all([directory.load(), directory.load()])
  await directory.load()
  assert.equal(requests, 1)
  assert.equal(directory.getEmployees()[0].member_uid, 'member-1')
  assert.equal(directory.getLocations()[0].id, 3)
  assert.deepEqual(directory.getPositions(), [{ id: 7, name: 'Бариста' }])
  assert.equal(journalDirectory().employees[0].member_uid, 'member-1')
})

test('preserves last good catalog on network failure and clears it on lost authorization', async () => {
  const { directory } = await freshDirectory()
  globalThis.fetch = async () => ({ ok: true, json: async () => ({ employees: [{ member_uid: 'member-1' }], locations: [] }) })
  await directory.load()
  globalThis.fetch = async () => { throw new Error('private transport details') }
  await assert.rejects(directory.load({ force: true }), /Не удалось связаться/)
  assert.equal(directory.getEmployees().length, 1)
  globalThis.fetch = async () => ({ ok: false, status: 401 })
  await assert.rejects(directory.load({ force: true }), /требуется вход/)
  assert.deepEqual(directory.getEmployees(), [])
})

test('accepts an empty real catalog without substituting demo employees', async () => {
  const { directory, journalDirectory } = await freshDirectory()
  globalThis.fetch = async () => ({ ok: true, json: async () => ({ employees: [], locations: [] }) })
  await directory.load()
  assert.deepEqual(journalDirectory(), { employees: [], locations: [] })
})

test('rejects malformed successful responses and reports pending synchronization', async () => {
  const { directory } = await freshDirectory()
  globalThis.fetch = async () => ({ ok: true, json: async () => ({ data: 'wrong shape' }) })
  await assert.rejects(directory.load(), /некорректный справочник/)
  globalThis.fetch = async () => ({ ok: false, status: 503 })
  await assert.rejects(directory.load(), /ещё загружается/)
})
