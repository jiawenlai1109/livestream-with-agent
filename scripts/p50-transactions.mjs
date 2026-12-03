import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { spawnSync } from 'node:child_process'
import { availableParallelism, hostname, totalmem } from 'node:os'
import http from 'node:http'
import { gunzipSync } from 'node:zlib'
import { database, dockerContext, safeId } from './p50-fixture.mjs'

const [fixturePath, evidence, mode = 'all'] = process.argv.slice(2)
if (!fixturePath || !evidence) throw new Error('Usage: node scripts/p50-transactions.mjs <fixture.json> <evidence-dir> [mode]')
assert(['all', 'capacity', 'followup', 'remaining', 'gift-traffic', 'sale-prepare', 'sale-traffic', 'sale-settle', 'faults'].includes(mode), `Unknown mode: ${mode}`)
const fixture = JSON.parse(readFileSync(fixturePath, 'utf8'))
const targets = fixture.nodes.map(origin => new URL(origin))
const saleConcurrency = Number(process.env.P50_SALE_IN_FLIGHT || 640)
assert(Number.isInteger(saleConcurrency) && saleConcurrency > 0 && saleConcurrency <= 10000, 'Invalid P50_SALE_IN_FLIGHT')
const agents = targets.map(() => new http.Agent({ keepAlive: true, maxSockets: Math.max(320, Math.ceil(saleConcurrency / targets.length)) }))
const generator = { host: hostname(), processors: availableParallelism(), totalMemoryBytes: totalmem(), node: process.version }
const run = randomUUID().slice(0, 8)
const sleep = (ms) => new Promise(resolve => setTimeout(resolve, ms))
const write = (name, result) => {
  writeFileSync(join(evidence, name + '.json'), JSON.stringify(result, null, 2) + '\n')
  console.log(JSON.stringify({ phase: name, ...result }))
}

function request(node, path, { method = 'GET', token, body, key, onSent } = {}) {
  return new Promise(resolve => {
    const started = performance.now()
    const payload = body === undefined ? null : JSON.stringify(body)
    const ask = http.request(new URL('/api/v1' + path, targets[node]), {
      agent: agents[node], method, timeout: 8000,
      headers: { Origin: fixture.origin, ...(token && { Cookie: `LS_SESSION=${token}` }),
        ...(key && { 'Idempotency-Key': key }), ...(payload !== null && {
          'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload),
        }) },
    }, reply => {
      const chunks = []
      reply.setEncoding('utf8')
      reply.on('data', chunk => chunks.push(chunk))
      reply.on('error', error => resolve({ status: 0, code: error.code, ms: performance.now() - started }))
      reply.on('end', () => {
        let body
        try { body = chunks.length ? JSON.parse(chunks.join('')) : null } catch {}
        resolve({ status: reply.statusCode, body, ms: performance.now() - started,
          cookie: reply.headers['set-cookie']?.[0]?.split(';')[0]?.split('=')[1] })
      })
    })
    if (onSent) ask.once('finish', onSent)
    ask.on('timeout', () => ask.destroy(Object.assign(new Error('Timeout'), { code: 'TIMEOUT' })))
    ask.on('error', error => resolve({ status: 0, code: error.code, ms: performance.now() - started }))
    ask.end(payload ?? undefined)
  })
}

async function checked(node, path, options, expected = 200) {
  const response = await request(node, path, options)
  assert.equal(response.status, expected, `${path}: ${JSON.stringify(response.body ?? response.code)}`)
  return response
}

class Measurements {
  constructor() {
    this.statuses = {}
    this.reasons = {}
    this.histogram = Array(30001).fill(0)
    this.completed = 0
    this.technical = 0
  }

  consume(result) {
    this.completed++
    this.statuses[result.status] = (this.statuses[result.status] ?? 0) + 1
    if (result.status === 0 || result.status >= 500) this.technical++
    const code = result.body?.code ?? result.code
    if (code) this.reasons[code] = (this.reasons[code] ?? 0) + 1
    this.histogram[Math.min(30000, Math.ceil(result.ms))]++
  }

  summary() {
    const percentile = quantile => {
      if (!this.completed) return null
      const goal = Math.ceil(this.completed * quantile)
      let cumulative = 0
      return this.histogram.findIndex(count => (cumulative += count) >= goal)
    }
    return { completed: this.completed, statuses: this.statuses, reasons: this.reasons, technical: this.technical,
      technicalRate: this.completed ? this.technical / this.completed : 0,
      p50Ms: percentile(.5), p95Ms: percentile(.95), p99Ms: percentile(.99) }
  }
}

async function paced(rate, seconds, cap, send) {
  const start = performance.now()
  const planned = rate * seconds
  let issued = 0
  let sentInWindow = 0
  let sentAfterWindow = 0
  const inFlight = new Set()
  const bins = Array(seconds).fill(0)
  const sentBySecond = Array(seconds).fill(0)
  const onSent = () => {
    const second = Math.floor((performance.now() - start) / 1000)
    if (second < seconds) {
      sentInWindow++
      sentBySecond[second]++
    } else sentAfterWindow++
  }
  while (performance.now() - start < seconds * 1000) {
    const elapsed = performance.now() - start
    const due = Math.min(planned, Math.floor(elapsed * rate / 1000) + 1)
    while (issued < due && inFlight.size < cap) {
      const second = Math.floor((performance.now() - start) / 1000)
      if (second >= seconds) break
      const task = Promise.resolve(send(issued++, onSent))
      bins[second]++
      inFlight.add(task)
      task.finally(() => inFlight.delete(task))
    }
    await sleep(8)
  }
  await Promise.all(inFlight)
  return { seconds, targetRate: rate, planned, issued, actualRate: issued / seconds,
    notIssued: planned - issued, minSecond: Math.min(...bins), maxSecond: Math.max(...bins), issuedBySecond: bins,
    sentInWindow, sentAfterWindow, sentRate: sentInWindow / seconds, sentBySecond }
}

async function wait(read, condition, timeoutMs = 45000) {
  const deadline = Date.now() + timeoutMs
  do {
    const value = await read()
    if (condition(value)) return value
    await sleep(500)
  } while (Date.now() < deadline)
  throw new Error('Verification deadline expired')
}

const userAt = index => fixture.users[index % fixture.users.length]
function giftSpec(index, runId) {
  const user = userAt(index)
  const room = fixture.rooms[(index % (fixture.rooms.length - 1)) + 1]
  return { token: user.token, key: `${runId}-${index}`, method: 'POST',
    body: { roomId: room.id, sessionId: room.session, giftId: 'rose', quantity: 1, priceVersion: 'v1' } }
}

async function drainGifts(timeoutMs) {
  const started = Date.now()
  const count = () => Number(database("select count(*) from gift_orders o where not exists(select 1 from anchor_income a where a.order_id=o.id);"))
  const before = count()
  if (before === 0) return { before: 0, durationMs: 0 }
  await wait(count, pending => pending === 0, timeoutMs)
  return { before, durationMs: Date.now() - started }
}

async function gifts(operator) {
  const writes = new Measurements()
  const queries = new Measurements()
  const snapshots = []
  const began = new Date().toISOString()
  const heartbeat = setInterval(async () => {
    const rows = await Promise.all(targets.map((_, i) => request(i, '/ops/load-metrics', { token: operator })))
    snapshots.push(rows.map(row => row.body))
    console.log(JSON.stringify({ phase: 'gifts-progress', writes: writes.completed,
      outboxPending: rows[0]?.body?.outboxPending, outboxOldestMs: rows[0]?.body?.outboxOldestMs }))
  }, 30000)
  try {
    const receipt = await paced(Number(process.env.P50_GIFT_RATE || 200), Number(process.env.P50_GIFT_SECONDS || 600), 480, async (index, onSent) => {
      const spec = { ...giftSpec(index, `p50-gift-${run}`), onSent }
      const response = await request(index % targets.length, '/gifts', spec)
      writes.consume(response)
      if (index % 10 === 0 && response.status === 201) {
        queries.consume(await request((index + 1) % targets.length, `/gifts/${response.body.orderId}`, { token: spec.token }))
      }
    })
    write('gift-load', { fixtureTag: fixture.tag, generator, began, receipt, writes: writes.summary(), queries: queries.summary(), snapshots })
  } finally { clearInterval(heartbeat) }
}

async function prepareSale(operator) {
  const begun = Date.now()
  const windowSeconds = mode === 'sale-prepare' ? 120 : 75
  const endsAt = new Date(begun + windowSeconds * 1000).toISOString()
  const draft = await checked(0, '/ops/campaigns', { token: operator, method: 'POST', body: {
    title: `P50 burst ${run}`, entitlementName: 'P50', amountFen: 100, totalStock: 100,
    startsAt: new Date(begun - 1000).toISOString(), endsAt,
  } }, 201)
  const campaignId = draft.body.campaignId
  await checked(1, `/ops/campaigns/${campaignId}/publish`, { token: operator, method: 'POST', body: {} })
  const prepared = { fixtureTag: fixture.tag, campaignId, endsAt }
  write('sale-campaign', prepared)
  return prepared
}

function readSaleEvidence(name) {
  const result = JSON.parse(readFileSync(join(evidence, name + '.json'), 'utf8'))
  assert.equal(result.fixtureTag, fixture.tag, 'Sale evidence belongs to another fixture')
  safeId(result.campaignId)
  return result
}

async function saleTraffic({ campaignId, endsAt }) {
  const stats = new Measurements()
  const accepted = new Set()
  const seconds = Number(process.env.P50_SALE_SECONDS || 10)
  assert(Date.parse(endsAt) > Date.now() + seconds * 1000, 'Insufficient time for the prepared campaign')
  const receipt = await paced(Number(process.env.P50_SALE_RATE || 5000), seconds, saleConcurrency, async (n, onSent) => {
    const replay = n >= 400 && n % 4 === 0
    const index = replay ? (Math.floor(n / 4) % 100) : n
    const user = userAt(index)
    const key = `p50-${run}-${replay ? index : n}`
    const result = await request(n % targets.length, `/campaigns/${campaignId}/attempts`, { method: 'POST', token: user.token, body: {}, key, onSent })
    stats.consume(result)
    if ([200, 202].includes(result.status) && result.body?.reservationId) accepted.add(result.body.reservationId)
  })
  const entry = { fixtureTag: fixture.tag, campaignId, generator, receipt, requests: stats.summary(), acknowledgements: accepted.size }
  write('sale-entry', entry)
  return entry
}

async function settleSale(entry) {
  const { campaignId, acknowledgements } = entry
  const acceptedCount = await wait(() => Number(database(`select count(*) from campaign_reservations where campaign_id=${safeId(campaignId)};`)), value => value === 100)
  const orders = await wait(() => database(`select o.id,o.user_id,timestampdiff(microsecond,r.reserved_at,o.created_at) from seckill_orders o join campaign_reservations r on r.id=o.reservation_id where o.campaign_id=${safeId(campaignId)};`).split('\n').filter(Boolean).map(row => row.split('\t')), rows => rows.length === 100)
  const offsets = orders.map(([, , micros]) => Number(micros) / 1000).sort((a, b) => a - b)
  const tokens = new Map(fixture.users.map(row => [row.id, row.token]))
  const paying = orders.slice(0, 50)
  await Promise.all(paying.map(([id, user], n) => checked(n % targets.length, `/seckill/orders/${id}/simulate-payment`, { token: tokens.get(user), method: 'POST', body: {} })))
  const [paidId, paidUser] = paying[0]
  await Promise.all(Array.from({ length: 6 }, (_, n) => checked(n % targets.length, `/seckill/orders/${paidId}/simulate-payment`, { token: tokens.get(paidUser), method: 'POST', body: {} })))
  await wait(() => Number(database(`select count(*) from seckill_entitlements where campaign_id=${safeId(campaignId)};`)), count => count === 50)
  const stock = await wait(() => database(`select concat_ws('|',available_stock,total_stock,(select count(*) from campaign_reservations where campaign_id=${safeId(campaignId)} and state='CONSUMED'),(select count(*) from campaign_reservations where campaign_id=${safeId(campaignId)} and state='RELEASED')) from campaigns where id=${safeId(campaignId)};`), value => value === '50|100|50|50', 180000)
  const campaign = { campaignId, reservations: acceptedCount, acknowledgements, orders: orders.length,
    reservationToOrderP95Ms: offsets[94], paid: 50, expiredReleased: 50, stock }
  write('sale-load', { fixtureTag: fixture.tag, generator: entry.generator, receipt: entry.receipt, requests: entry.requests, campaign })
}

async function seckill(operator) {
  await settleSale(await saleTraffic(await prepareSale(operator)))
}

function broker(command) {
  const result = spawnSync('docker', ['--context', dockerContext, command,
    'livestream-p50-review-rabbitmq-1'], { windowsHide: true, timeout: 40000 })
  if (result.status !== 0) throw new Error(`Could not ${command} isolated RabbitMQ`)
}

async function recover(operator) {
  const count = Number(process.env.P50_BACKLOG || 200)
  let gifts
  let snapshot
  let ids
  let reconnectedAt
  try {
    broker('stop')
    gifts = []
    for (let start = 0; start < count; start += 20) {
      const batch = await Promise.all(Array.from({ length: Math.min(20, count - start) }, (_, offset) => {
        const index = start + offset
        return checked(index % targets.length, '/gifts', giftSpec(index, `p50-outage-${run}`), 201)
      }))
      gifts.push(...batch.map(result => result.body.orderId))
    }
    ids = gifts.map(safeId).join(',')
    const pending = Number(database(`select count(*) from outbox_events where event_type='gift.sent' and aggregate_id in (${ids}) and status='PENDING';`))
    assert.equal(pending, count)
    snapshot = (await checked(1, '/ops/load-metrics', { token: operator })).body
  } finally {
    reconnectedAt = Date.now()
    broker('start')
  }
  const settled = await wait(() => Number(database(`select count(*) from anchor_income where order_id in (${ids});`)), amount => amount === count, 300000)
  await wait(() => Number(database(`select count(*) from outbox_events where event_type='gift.sent' and aggregate_id in (${ids}) and status='SENT';`)), amount => amount === count, 300000)
  const durationMs = Date.now() - reconnectedAt
  const after = (await checked(0, '/ops/load-metrics', { token: operator })).body
  write('recovery', { backlog: count, settled, durationMs, before: snapshot, after })
}

async function replayTransactions() {
  const gift = giftSpec(0, `p50-gift-retry-${run}`)
  const receipts = await Promise.all(Array.from({ length: 8 }, (_, n) => checked(n % 2, '/gifts', gift, 201)))
  const giftId = receipts[0].body.orderId
  assert(receipts.every(response => response.body.orderId === giftId))
  assert.equal(database(`select count(*) from wallet_ledger where entry_type='GIFT' and business_id=${safeId(giftId)};`), '1')
  const owner = userAt(0).token
  const recharge = await checked(0, '/recharges', { token: owner, method: 'POST', key: `p50-topup-${run}`,
    body: { originalAmountFen: 10000 } }, 201)
  const rechargeId = recharge.body.orderId
  const results = await Promise.all(Array.from({ length: 8 }, (_, n) => checked(n % 2,
    `/recharges/${rechargeId}/simulate-payment`, { token: owner, method: 'POST', body: {} })))
  assert(results.every(response => response.body.status === 'PAID'))
  assert.equal(database(`select count(*) from wallet_ledger where entry_type='RECHARGE' and business_id=${safeId(rechargeId)};`), '1')
  await wait(() => Number(database(`select count(*) from anchor_income where order_id=${safeId(giftId)};`)), count => count === 1)
  write('transaction-retries', { giftId, rechargeId, giftRequests: 8, giftDebits: 1, payments: 8, rechargeCredits: 1 })
}

function invariantChecks() {
  const statements = {
    negativeWallet: 'select count(*) from wallets where balance_coins<0',
    doubleDebit: "select count(*) from (select business_id from wallet_ledger where entry_type='GIFT' group by business_id having count(*)>1) d",
    duplicateTopup: "select count(*) from (select business_id from wallet_ledger where entry_type='RECHARGE' group by business_id having count(*)>1) d",
    stockMismatch: "select count(*) from campaigns c left join (select campaign_id,count(*) held from campaign_reservations where state in ('RESERVED','ORDERED','CONSUMED') group by campaign_id) r on r.campaign_id=c.id where c.available_stock<0 or c.total_stock<>c.available_stock+coalesce(r.held,0)",
    duplicateQualification: 'select count(*) from (select campaign_id,user_id from campaign_reservations group by campaign_id,user_id having count(*)>1) d',
    duplicateEntitlement: 'select count(*) from (select order_id from seckill_entitlements group by order_id having count(*)>1) d',
    incorrectRelease: "select count(*) from campaign_reservations r left join seckill_orders o on r.id=o.reservation_id where (r.state='RELEASED' and o.status='PAID') or (r.state='CONSUMED' and (o.id is null or o.status<>'PAID'))",
    walletMismatch: 'select count(*) from wallets w left join (select user_id,sum(delta_coins) net from wallet_ledger group by user_id) l on w.user_id=l.user_id where w.balance_coins<>coalesce(l.net,0)',
    missingGiftDebit: "select count(*) from gift_orders o left join wallet_ledger l on o.id=l.business_id and l.user_id=o.user_id and l.entry_type='GIFT' where l.id is null or l.delta_coins<>-o.total_coins",
    missingIncome: "select count(*) from gift_orders o left join anchor_income a on o.id=a.order_id where a.order_id is null or a.amount_coins<>o.total_coins",
    paidWithoutEntitlement: "select count(*) from seckill_orders o left join seckill_entitlements e on o.id=e.order_id where (o.status='PAID' and e.id is null) or (o.status<>'PAID' and e.id is not null)",
  }
  const checks = Object.fromEntries(Object.entries(statements).map(([id, query]) => [id, Number(database(query))]))
  assert(Object.values(checks).every(x => x === 0), JSON.stringify(checks))
  return checks
}

function socketFrame(socket, predicate) {
  return new Promise((resolve, reject) => {
    const deadline = setTimeout(() => {
      socket.removeEventListener('message', listener)
      reject(new Error('Expected WebSocket frame was not received'))
    }, 10000)
    function listener(event) {
      const wire = typeof event.data === 'string' ? event.data : gunzipSync(Buffer.from(event.data)).toString('utf8')
      const frame = JSON.parse(wire)
      const match = (frame.type === 'chat.batch' ? frame.items : [frame]).find(predicate)
      if (!match) return
      clearTimeout(deadline)
      socket.removeEventListener('message', listener)
      resolve(match)
    }
    socket.addEventListener('message', listener)
  })
}

async function failover() {
  const pid = Number(process.env.P50_APP_A_PID)
  if (!Number.isInteger(pid) || pid < 1) return
  const user = userAt(0)
  const other = userAt(1)
  const room = fixture.rooms.at(-1)
  const session = { roomId: room.id, sessionId: room.session }
  const sockets = []
  async function open(node, owner) {
    const socket = new WebSocket(fixture.nodes[node].replace(/^http/, 'ws') + '/ws/v1', {
      protocols: ['ls.chat-batch.v1'], headers: { Origin: fixture.origin, Cookie: `LS_SESSION=${owner.token}` },
    })
    socket.binaryType = 'arraybuffer'
    sockets.push(socket)
    const subscribed = socketFrame(socket, frame => frame.type === 'subscribed')
    socket.addEventListener('open', () => socket.send(JSON.stringify({ type: 'subscribe', requestId: 'sub', ...session })), { once: true })
    await subscribed
    return socket
  }
  const send = (socket, key) => socket.send(JSON.stringify({ type: 'chat.send', requestId: key,
    clientMessageId: key, ...session, text: 'P50 cross-node proof' }))
  try {
    const a = await open(0, user)
    const b = await open(1, other)
    const crossKey = randomUUID()
    const cross = socketFrame(b, frame => frame.clientMessageId === crossKey && frame.type === 'chat.message')
    send(a, crossKey)
    await cross
    const gift = await checked(0, '/gifts', giftSpec(0, `p50-failover-${run}`), 201)
    const time = Date.now()
    process.kill(pid)
    await wait(() => request(0, '/health/ready'), result => result.status === 0, 15000)
    await checked(1, '/health/ready')
    const restored = await open(1, user)
    const recoveryKey = randomUUID()
    const recovered = socketFrame(restored, frame => frame.clientMessageId === recoveryKey && frame.type === 'chat.message')
    send(restored, recoveryKey)
    await recovered
    await checked(1, `/gifts/${gift.body.orderId}`, { token: user.token })
    await wait(() => Number(database(`select count(*) from anchor_income where order_id=${safeId(gift.body.orderId)};`)), count => count === 1, 90000)
    write('failover', { durationMs: Date.now() - time, crossNodeFrame: true, reusedSession: true,
      readCommittedGift: gift.body.orderId, incomeRows: 1 })
  } finally { sockets.forEach(socket => socket.close()) }
}

async function operatorLogin() {
  const login = await checked(0, '/auth/login', { method: 'POST', body: {
    username: process.env.LS_SEED_OPERATOR_USERNAME, password: process.env.LS_SEED_OPERATOR_PASSWORD,
  } })
  assert(login.cookie)
  return login.cookie
}

async function runFaults(operator) {
  await recover(operator)
  await replayTransactions()
  await failover()
  const reconciliation = (await checked(1, '/ops/reconciliation/run', { method: 'POST', token: operator,
    body: { reason: 'P50 合成数据压测复核' } })).body
  assert.equal(reconciliation.open, 0)
  write('invariants', { checks: invariantChecks(), reconciliation })
}

async function runSuite(operator) {
  const capacityPath = join(evidence, `capacity-${fixture.tag}.json`)
  if (mode === 'followup') {
    const initial = await drainGifts(900000)
    write('carryover-drain', initial)
  }
  if (mode === 'remaining' && !existsSync(capacityPath)) {
    const drain = await drainGifts(900000)
    write('gift-drain-resumed', drain)
    if (!existsSync(join(evidence, 'sale-load.json'))) await seckill(operator)
    writeFileSync(capacityPath, JSON.stringify({ completedAt: new Date().toISOString() }) + '\n')
  }
  if (mode === 'capacity' || !existsSync(capacityPath)) {
    const nodes = await Promise.all(targets.map(async (_, index) => {
      const hot = await checked(index, `/rooms/${fixture.rooms[0].id}`)
      const metrics = await checked(index, '/ops/load-metrics', { token: operator })
      return { hotRoomOnline: hot.body.onlineCount, socket: metrics.body.socket }
    }))
    write('commerce-start', { nodes })
    await gifts(operator)
    const drain = await drainGifts(600000)
    write('gift-drain', drain)
    await seckill(operator)
    writeFileSync(capacityPath, JSON.stringify({ completedAt: new Date().toISOString() }) + '\n')
  }
  if (mode !== 'capacity') await runFaults(operator)
}

try {
  switch (mode) {
    case 'gift-traffic': await gifts(await operatorLogin()); break
    case 'sale-prepare': await prepareSale(await operatorLogin()); break
    case 'sale-traffic': await saleTraffic(readSaleEvidence('sale-campaign')); break
    case 'sale-settle': {
      const entry = readSaleEvidence('sale-entry')
      assert.equal(entry.campaignId, readSaleEvidence('sale-campaign').campaignId, 'Sale evidence belongs to another campaign')
      await settleSale(entry)
      break
    }
    case 'faults': {
      const operator = await operatorLogin()
      assert(Number.isInteger(Number(process.env.P50_APP_A_PID)) && Number(process.env.P50_APP_A_PID) > 1,
        'Set P50_APP_A_PID on the application host for the failover test')
      write('gift-drain', await drainGifts(900000))
      await runFaults(operator)
      break
    }
    default: await runSuite(await operatorLogin())
  }
} finally {
  agents.forEach(agent => agent.destroy())
}
