import test from 'node:test'
import assert from 'node:assert/strict'
import { SaleClient, remainingSeconds, requestScope, saleError } from '../src/sale.ts'
import { ApiError } from '../src/controller.ts'
const store = () => { const m = new Map(); return {getItem: k => m.get(k) ?? null, setItem: (k,v) => m.set(k,v), removeItem: k => m.delete(k)} }
const response = (status, value) => ({ ok: status >= 200 && status < 300, status, json: async () => value })
test('unknown response retains the request key and retries with the same key', async () => {
  const s = store(), c = new SaleClient('u', s), keys = []
  globalThis.fetch = async (_url, options) => { keys.push(options.headers['Idempotency-Key']); if (keys.length === 1) throw new Error('lost'); return response(200, {attemptId: keys[0], status:'QUEUED'}) }
  await assert.rejects(c.submit('campaign'))
  const original = c.attemptId('campaign'); assert.ok(original)
  assert.equal((await c.submit('campaign')).attemptId, original)
  assert.deepEqual(keys, [original, original])
  assert.equal(new SaleClient('other', s).attemptId('campaign'), null)
})
test('rate limit preserves key, business refusal clears it, conflict preserves it', async () => {
  const s = store(), c = new SaleClient('u', s)
  globalThis.fetch = async () => response(429, {code:'RATE_LIMITED'})
  await assert.rejects(c.submit('x')); const id = c.attemptId('x'); assert.ok(id)
  globalThis.fetch = async () => response(409, {code:'IDEMPOTENCY_CONFLICT'})
  await assert.rejects(c.submit('x')); assert.equal(c.attemptId('x'), id)
  globalThis.fetch = async () => response(409, {code:'SOLD_OUT'})
  await assert.rejects(c.submit('x')); assert.equal(c.attemptId('x'), null)
  assert.match(saleError(new ApiError('PURCHASE_LIMIT_REACHED', '', 409)), /资格/)
})
test('countdown follows server time and stops at deadline', () => {
  assert.equal(remainingSeconds('2026-01-01T00:00:10Z','2026-01-01T00:00:00Z', 1000, 5500), 6)
  assert.equal(remainingSeconds('2026-01-01T00:00:10Z','2026-01-01T00:00:00Z', 1000, 11000), 0)
})

test('late account response cannot update a replacement panel or start a follow-up', async () => {
  const oldScope = requestScope()
  const newScope = requestScope()
  let releaseOld
  const delayed = new Promise(resolve => { releaseOld = resolve })
  const visible = { campaigns: [], ops: [] }
  let followUps = 0
  const oldRequest = (async () => {
    const result = await delayed
    oldScope.apply(() => { visible.ops = result })
    if (oldScope.isActive()) followUps++
  })()
  oldScope.close()
  newScope.apply(() => { visible.ops = ['new account'] })
  releaseOld(['old account'])
  await oldRequest
  assert.deepEqual(visible.ops, ['new account'])
  assert.equal(followUps, 0)
})
