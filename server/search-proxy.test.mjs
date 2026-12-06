import test from 'node:test'
import assert from 'node:assert/strict'
import { createSearchHandler } from './search-proxy.mjs'

test('clients share one upstream budget, including concurrent and cached lookups', async () => {
  let time = 0
  let calls = 0
  let finish
  const handle = createSearchHandler({
    now: () => time,
    request: () => {
      calls++
      return new Promise(resolve => { finish = resolve })
    },
  })
  async function lookup(query) {
    let status
    await handle({ method: 'GET', url: '/search?q=' + query }, {
      writeHead(code) { status = code }, end() {},
    })
    return status
  }
  time = 1000
  const first = lookup('Pala')
  const duplicate = lookup('Pala')
  assert.equal(await lookup('Kochi'), 429)
  finish(Response.json([{ place_id: 1 }]))
  assert.deepEqual(await Promise.all([first, duplicate]), [200, 200])
  assert.equal(await lookup('Pala'), 200)
  time += 999
  assert.equal(await lookup('Kochi'), 429)
  assert.equal(calls, 1)
  time++
  const second = lookup('Kochi')
  finish(new Response('', { status: 429, headers: { 'Retry-After': '10' } }))
  assert.equal(await second, 503)
  time += 9000
  assert.equal(await lookup('Kochi'), 429)
  assert.equal(calls, 2)
})
