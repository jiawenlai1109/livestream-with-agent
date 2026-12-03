import { fork } from 'node:child_process'
import { readFileSync, writeFileSync } from 'node:fs'
import { availableParallelism, hostname, totalmem } from 'node:os'
import { fileURLToPath } from 'node:url'
import { gunzipSync } from 'node:zlib'

const phase = process.argv[2]
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))

if (phase === 'worker') {
  process.once('disconnect', () => process.exit(process.exitCode ?? 0))
  process.on('message', command => {
    if (command.type === 'open') openWorker(command).catch(error => {
      process.send({ type: 'failure', message: error.message })
      process.exitCode = 1
      process.disconnect()
    })
  })
} else if (phase === 'run') {
  await run()
} else {
  console.error('Usage: node scripts/p50-sockets.mjs run <fixture.json> <report.json>')
  process.exitCode = 2
}

async function openWorker({ index, workers, fixture, connectionCount, rate }) {
  const data = JSON.parse(readFileSync(fixture, 'utf8'))
  const sockets = []
  const byRoom = data.rooms.map(() => [])
  const attempted = Array(data.rooms.length).fill(0)
  const accepted = Array(data.rooms.length).fill(0)
  const samples = Array(data.rooms.length).fill(null)
  const rates = new Map()
  const counters = { active: 0, opened: 0, failed: 0, closed: 0, sampleCloses: 0,
    received: 0, duplicate: 0, generatorMisses: 0 }
  const intervals = []
  let sequence = 0
  let heartbeatBucket = 0
  let chatEnd = 0
  let chatStart = 0

  function open(number) {
    return new Promise(resolve => {
      // Preserve the fixture's 50% hot-room distribution during smaller ramps.
      const hotCount = Math.ceil(connectionCount / 2)
      const userIndex = data.users.length === 10000 && data.rooms.length === 51
        ? (number < hotCount ? Math.floor(number * 5000 / hotCount)
          : 5000 + Math.floor((number - hotCount) * 5000 / (connectionCount - hotCount))) : number
      const row = data.users[userIndex]
      const room = data.rooms[row.room]
      const address = data.nodes[number % data.nodes.length]
      const ws = new WebSocket(address.replace(/^http/, 'ws') + '/ws/v1', {
        protocols: ['ls.chat-batch.v1'],
        headers: { Origin: data.origin, Cookie: `LS_SESSION=${row.token}` },
      })
      ws.binaryType = 'arraybuffer'
      const connection = { ws, room: row.room, ready: false, sample: false, pending: 0 }
      let done = false
      const fail = () => {
        if (done) return
        done = true
        counters.failed++
        ws.close()
        resolve()
      }
      const deadline = setTimeout(fail, 12000)
      ws.addEventListener('error', fail, { once: true })
      ws.addEventListener('open', () => ws.send(JSON.stringify({ type: 'subscribe', requestId: 'subscribe',
        roomId: room.id, sessionId: room.session })))
      ws.addEventListener('close', () => {
        clearTimeout(deadline)
        if (!connection.ready) { fail(); return }
        counters.closed++
        counters.active--
        if (connection.sample) {
          connection.sample.closedAt = Date.now()
          counters.sampleCloses++
        }
      }, { once: true })
      ws.addEventListener('message', event => {
        if (connection.ready && !connection.sample && connection.pending === 0) return
        if (typeof event.data !== 'string' && !connection.sample) return
        const frame = JSON.parse(typeof event.data === 'string' ? event.data : gunzipSync(Buffer.from(event.data)).toString('utf8'))
        if (frame.type === 'subscribed' && !connection.ready) {
          if (done) return
          done = true
          clearTimeout(deadline)
          connection.ready = true
          if (!samples[row.room]) {
            // Last histogram bucket also holds latencies above 5 seconds.
            connection.sample = { latency: Array(5001).fill(0), received: 0, duplicate: 0, closedAt: null,
              seen: new Set() }
            samples[row.room] = connection.sample
          }
          sockets.push(connection)
          byRoom[row.room].push(connection)
          counters.active++
          counters.opened++
          return resolve()
        }
        if (frame.type === 'chat.accepted') {
          connection.pending = Math.max(0, connection.pending - 1)
          accepted[row.room]++
        } else if (frame.type === 'error' && frame.clientMessageId) {
          connection.pending = Math.max(0, connection.pending - 1)
          rates.set(frame.code, (rates.get(frame.code) ?? 0) + 1)
        } else if (connection.sample && frame.type === 'chat.batch') {
          for (const message of frame.items) record(connection, message)
        } else if (connection.sample && frame.type === 'chat.message') {
          record(connection, frame)
        }
      })
    })
  }

  function record(connection, message) {
    const serverTime = Date.parse(message.sentAt)
    if (!Number.isFinite(serverTime) || serverTime < chatStart || serverTime >= chatEnd) return
    const timestamp = Number(message.clientMessageId?.split('-').at(-1))
    if (!Number.isFinite(timestamp)) return
    const sample = connection.sample
    if (sample.seen.has(message.messageId)) { sample.duplicate++; return }
    sample.seen.add(message.messageId)
    connection.sample.received++
    connection.sample.latency[Math.max(0, Math.min(5000, Date.now() - timestamp))]++
  }

  function startChat(startAt, seconds) {
    const end = startAt + seconds * 1000
    chatEnd = end
    chatStart = startAt
    let sent = 0
    const rotation = Array(data.rooms.length).fill(0)
    const timer = setInterval(() => {
      const now = Date.now()
      if (now < startAt) return
      const target = Math.floor((Math.min(now, end) - startAt) * rate / 1000)
      if (now >= end) {
        counters.generatorMisses += Math.max(0, target - sent)
        clearInterval(timer)
        return
      }
      const burst = Math.min(100, target - sent)
      for (let i = 0; i < burst; i++) {
        const n = sent++
        const roomIndex = byRoom.length === 1 || n % 10 === 0 ? 0 : 1 + (Math.floor(n / 10) * 9 + n % 10 - 1) % (byRoom.length - 1)
        const room = data.rooms[roomIndex]
        const group = byRoom[roomIndex]
        const connection = group[rotation[roomIndex]++ % group.length]
        if (!connection || connection.ws.readyState !== WebSocket.OPEN) { counters.generatorMisses++; continue }
        const requestId = `${index}-${n}-${Date.now()}`
        connection.pending++
        attempted[roomIndex]++
        connection.ws.send(JSON.stringify({ type: 'chat.send', requestId, clientMessageId: requestId,
          roomId: room.id, sessionId: room.session, text: 'P50 steady chat' }))
      }
    }, 20)
    intervals.push(timer)
  }

  process.on('message', message => {
    if (message.type === 'open') return
    if (message.type === 'chat') startChat(message.startAt, message.seconds)
    if (message.type === 'stop') {
      for (const timer of intervals) clearInterval(timer)
      const stableSamples = samples.map(sample => sample && (sample.closedAt === null || sample.closedAt >= chatEnd + 5000) ? 1 : 0)
      const latency = Array(5001).fill(0)
      samples.forEach((sample, room) => {
        if (!stableSamples[room]) return
        counters.received += sample.received
        counters.duplicate += sample.duplicate
        sample.latency.forEach((count, ms) => { latency[ms] += count })
      })
      const receivedByRoom = samples.map((sample, room) => stableSamples[room] ? sample.received : 0)
      process.send({ type: 'final', counters, attempted, accepted, samples: stableSamples, receivedByRoom, latency, errors: Object.fromEntries(rates) }, () => {
        for (const connection of sockets) connection.ws.close()
        process.disconnect()
      })
    }
  })

  intervals.push(setInterval(() => {
    // Spread heartbeats for the entire run, including initial reconnect and shutdown edges.
    const bucket = heartbeatBucket++ % 50
    for (let i = bucket; i < sockets.length; i += 50) {
      const ws = sockets[i].ws
      if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: 'ping', requestId: `p${sequence++}` }))
    }
  }, 500))
  intervals.push(setInterval(() => process.send({ type: 'checkpoint', counters }), 2000))
  let next = index
  await Promise.all(Array.from({ length: 24 }, async () => {
    while (next < connectionCount) {
      const number = next
      next += workers
      await open(number)
    }
  }))
  process.send({ type: 'ready', counters })
}

async function run() {
  const [fixture, report] = process.argv.slice(3)
  if (!fixture || !report) throw new Error('fixture and report required')
  const data = JSON.parse(readFileSync(fixture, 'utf8'))
  const connectionCount = Number(process.env.P50_CONNECTIONS || data.users.length)
  const duration = Number(process.env.P50_HOLD_SECONDS || 1800)
  const chatSeconds = Number(process.env.P50_CHAT_SECONDS || 600)
  const chatRate = Number(process.env.P50_CHAT_RATE || 1000)
  const workers = Number(process.env.P50_SOCKET_WORKERS || 4)
  const started = Date.now()
  if (chatSeconds + 15 > duration) throw new Error('Hold duration must include chat plus a drain window')
  if (connectionCount > data.users.length) throw new Error('Not enough fixture accounts')
  const children = []
  const states = []
  const sums = (rows, key) => rows.reduce((total, state) => total + (state?.counters[key] || 0), 0)
  let runFailure
  const operator = await operatorSession(data)
  const ramp = setInterval(() => console.log(JSON.stringify({ phase: 'ramp', active: sums(states, 'active'),
    opened: sums(states, 'opened'), failed: sums(states, 'failed'), closed: sums(states, 'closed') })), 10000)
  try {
    const finished = []
    await Promise.all(Array.from({ length: workers }, (_, index) => new Promise((resolve, reject) => {
      const child = fork(fileURLToPath(import.meta.url), ['worker'], { execArgv: ['--max-old-space-size=512'] })
      children.push(child)
      finished[index] = new Promise(done => {
        child.on('message', message => {
          if (message.type === 'final') done(message)
        })
        child.once('exit', () => done(null))
      })
      child.once('error', reject)
      child.once('exit', code => { if (code) runFailure = new Error(`Socket worker exited ${code}`); reject(runFailure) })
      child.on('message', message => {
        if (message.type === 'failure') reject(new Error(message.message))
        if (message.counters) states[index] = message
        if (message.type === 'ready') resolve()
      })
      child.send({ type: 'open', index, workers, connectionCount, fixture,
        rate: Math.floor(chatRate / workers) + (index < chatRate % workers ? 1 : 0) })
    })))
    clearInterval(ramp)
    if (sums(states, 'active') !== connectionCount) {
      writeFileSync(report, JSON.stringify({ phase: 'ramp', connectionCount, active: sums(states, 'active'),
        opened: sums(states, 'opened'), failed: sums(states, 'failed'), closed: sums(states, 'closed') }) + '\n')
      throw new Error('Did not reach the requested connections')
    }
    const holdStart = Date.now()
    const checkpoints = []
    const chatStart = Math.ceil((holdStart + 10000) / 1000) * 1000
    const chatEnd = chatStart + chatSeconds * 1000
    let authoritative = null
    const baselineEnd = Math.floor(Date.now() / 1000) * 1000 - 1000
    const baseline = operator ? await chatMetrics({ ...data, rooms: data.rooms.slice(0, 1) }, operator, baselineEnd - 1000, baselineEnd) : null
    children.forEach(child => child.send({ type: 'chat', startAt: chatStart, seconds: chatSeconds }))
    for (;;) {
      if (runFailure) throw runFailure
      const row = { seconds: Math.round((Date.now() - holdStart) / 1000), active: sums(states, 'active'),
        opened: sums(states, 'opened'), failed: sums(states, 'failed'), closed: sums(states, 'closed') }
      if (operator) row.servers = await serverMetrics(data.nodes, operator)
      if (!authoritative && operator && Date.now() >= chatEnd + 5000) {
        authoritative = await chatMetrics(data, operator, chatStart, chatEnd)
      }
      checkpoints.push(row)
      console.log(JSON.stringify({ phase: 'connections', ...row }))
      const remaining = holdStart + duration * 1000 - Date.now()
      if (remaining <= 0) break
      const untilMetrics = operator && !authoritative ? Math.max(1, chatEnd + 5000 - Date.now()) : 30000
      await sleep(Math.min(remaining, 30000, untilMetrics))
    }
    children.forEach(child => child.send({ type: 'stop' }))
    const results = await Promise.all(finished)
    if (results.includes(null)) throw new Error('A socket worker failed to report')
    const byRoom = data.rooms.map(({ id: roomId, session: sessionId }, room) => ({ room, roomId, sessionId,
      attempted: results.reduce((sum, x) => sum + x.attempted[room], 0),
      accepted: results.reduce((sum, x) => sum + x.accepted[room], 0),
      serverAccepted: authoritative?.[room]?.accepted ?? null,
      serverComplete: authoritative?.[room]?.complete ?? false,
      samples: results.reduce((sum, x) => sum + x.samples[room], 0),
      received: results.reduce((sum, x) => sum + x.receivedByRoom[room], 0) }))
    const counts = Array(5001).fill(0)
    const errors = {}
    for (const result of results) {
      result.latency.forEach((count, ms) => { counts[ms] += count })
      for (const [key, value] of Object.entries(result.errors)) errors[key] = (errors[key] ?? 0) + value
    }
    const received = sums(results, 'received')
    const expected = byRoom.reduce((sum, row) => sum + (row.serverAccepted ?? 0) * row.samples, 0)
    const roomsWithoutStableSamples = byRoom.filter(row => row.serverAccepted > 0 && row.samples === 0).map(row => row.room)
    const roomsWithReceiptMismatch = byRoom.filter(row => row.serverComplete && row.received > row.serverAccepted * row.samples).map(row => row.room)
    const receiptCountMismatch = roomsWithReceiptMismatch.length > 0
    const metricsComplete = byRoom.every(row => row.serverComplete) && baseline?.[0]?.complete === true &&
      authoritative?.every(row => row.instances.join('|') === baseline[0].instances.join('|'))
    const sampledRate = expected && metricsComplete && !receiptCountMismatch && roomsWithoutStableSamples.length === 0
      ? received / expected : null
    const measurement = { date: new Date().toISOString(), fixtureTag: data.tag, generatorHost: hostname(), node: process.version,
      processors: availableParallelism(), totalMemoryBytes: totalmem(),
      connectionCount, duration, chatSeconds, chatRate, rampSeconds: (holdStart - started) / 1000,
      minimumActive: Math.min(sums(results, 'active'), ...checkpoints.map(x => x.active)), checkpoints, byRoom,
      chatStart, chatEnd, requestedChats: chatRate * chatSeconds,
      sentChats: byRoom.reduce((sum, row) => sum + row.attempted, 0),
      clientAcknowledgedChats: byRoom.reduce((sum, row) => sum + row.accepted, 0),
      serverAcceptedChats: metricsComplete ? byRoom.reduce((sum, row) => sum + row.serverAccepted, 0) : null,
      metricsComplete, metricsBaseline: baseline?.[0] ?? null, metricsInstances: authoritative?.[0]?.instances ?? null,
      sampledReceived: received, sampledExpected: metricsComplete ? expected : null, sampledRate, receiptCountMismatch, roomsWithReceiptMismatch, roomsWithoutStableSamples,
      p50Ms: percentile(counts, received, .5), p95Ms: percentile(counts, received, .95), p99Ms: percentile(counts, received, .99),
      generatorMisses: sums(results, 'generatorMisses'), sampleCloses: sums(results, 'sampleCloses'),
      duplicateSampleFrames: sums(results, 'duplicate'), errors,
    }
    writeFileSync(report, JSON.stringify(measurement, null, 2) + '\n')
    console.log(JSON.stringify({ ...measurement, checkpoints: undefined, byRoom: undefined }))
  } catch (error) {
    writeFileSync(report, JSON.stringify({ status: 'invalid', reason: error.message, date: new Date().toISOString(),
      connectionCount, duration, chatSeconds, chatRate, active: sums(states, 'active'), opened: sums(states, 'opened'),
      failed: sums(states, 'failed'), closed: sums(states, 'closed') }, null, 2) + '\n')
    throw error
  } finally {
    clearInterval(ramp)
    for (const child of children) if (child.exitCode === null && child.signalCode === null) child.kill()
  }
}

async function operatorSession(data) {
  if (!process.env.LS_SEED_OPERATOR_USERNAME || !process.env.LS_SEED_OPERATOR_PASSWORD) return null
  const response = await fetch(data.nodes[0] + '/api/v1/auth/login', { method: 'POST',
    headers: { Origin: data.origin, 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: process.env.LS_SEED_OPERATOR_USERNAME,
      password: process.env.LS_SEED_OPERATOR_PASSWORD }), signal: AbortSignal.timeout(5000) }).catch(() => null)
  return response?.ok ? response.headers.getSetCookie()[0]?.split(';')[0] : null
}

async function serverMetrics(nodes, operator) {
  return Promise.all(nodes.map(async origin => {
    const response = await fetch(origin + '/api/v1/ops/load-metrics', { headers: { Cookie: operator },
      signal: AbortSignal.timeout(3500) }).catch(() => null)
    if (!response?.ok) return null
    const result = await response.json()
    return { socket: result.socket, relayErrors: result.socketRelayErrors }
  }))
}

async function chatMetrics(data, operator, startMs, endMs) {
  return Promise.all(data.rooms.map(async room => {
    const rows = await Promise.all(data.nodes.map(async origin => {
      const query = new URLSearchParams({ roomId: room.id, sessionId: room.session,
        startMs: String(startMs), endMs: String(endMs) })
      try {
        const response = await fetch(`${origin}/api/v1/ops/chat-metrics?${query}`, {
          headers: { Cookie: operator }, signal: AbortSignal.timeout(10000),
        })
        return response.ok ? await response.json() : null
      } catch { return null }
    }))
    const complete = rows.every(row => row?.complete === true && row.startMs === startMs &&
      row.endMs === endMs && Number.isSafeInteger(row.acceptedChat) && row.acceptedChat >= 0) &&
      new Set(rows.map(row => row?.instanceId)).size === data.nodes.length
    return { complete, instances: rows.map(row => row?.instanceId ?? null),
      accepted: complete ? rows.reduce((sum, row) => sum + row.acceptedChat, 0) : null }
  }))
}

function percentile(histogram, count, quantile) {
  if (count === 0) return null
  const target = Math.ceil(count * quantile)
  let seen = 0
  return histogram.findIndex(value => (seen += value) >= target)
}
