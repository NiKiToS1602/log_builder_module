import test from 'node:test'
import assert from 'node:assert/strict'
import { prepareImage } from '../image.js'
import { api } from '../session.js'

test('large uploads shrink proportionally until below the server limit', async () => {
  const renders = []
  let closed = 0
  globalThis.createImageBitmap = async () => ({ width: 4000, height: 3000, close() { closed++ } })
  globalThis.document = { createElement: () => ({
    getContext: () => ({ fillRect() {}, drawImage() {} }),
    toBlob(done, type) {
      renders.push([this.width, this.height])
      done(new Blob([new Uint8Array(renders.length === 1 ? 1048577 : 100)], { type }))
    },
  }) }
  const file = new File([new Uint8Array(2000000)], 'Страница.png', { type: 'image/png' })
  const result = await prepareImage(file)
  assert.deepEqual(renders, [[2400, 1800], [1800, 1350]])
  assert.equal(result.type, 'image/jpeg')
  assert.equal(result.name, 'Страница.jpg')
  assert.equal(result.size, 100)
  assert.equal(await prepareImage(result), result)
  assert.equal(closed, 2)
  await assert.rejects(prepareImage(new File(['x'], 'x.svg', { type: 'image/svg+xml' })))
})

test('multipart uses the browser boundary and keeps the operation key on retry', async () => {
  globalThis.location = { origin: 'https://logs.test' }
  const body = new FormData()
  body.append('entry', '{}')
  globalThis.fetch = async (url, options) => {
    assert.equal(options.body, body)
    assert.equal(options.headers['Content-Type'], undefined)
    assert.equal(options.headers['Idempotency-Key'], 'repeat')
    assert.equal(options.headers['X-CSRF-Token'], 'session')
    return Response.json({ number: 1 })
  }
  for (let i = 0; i < 2; i++) {
    await api('/entries', { method: 'POST', csrfToken: 'session', body, idempotencyKey: 'repeat' })
  }
})
