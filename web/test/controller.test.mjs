import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { gzipSync } from 'node:zlib'
import { RoomController } from '../src/controller.ts'
const fixtures = JSON.parse(
  fs.readFileSync(
    new URL('../../contracts/fixtures.json', import.meta.url),
    'utf8',
  ),
)
const http = (name) => fixtures.http.find((x) => x.case === name).response
const frames = (name) =>
  fixtures.websocket.find((x) => x.case === name).frames.map((x) => x.frame)
const tick = () => new Promise((resolve) => setTimeout(resolve, 0))
let current
class MockSocket {
  static OPEN = 1
  readyState = 0
  sent = []
  constructor() {
    current = this
  }
  send(raw) {
    this.sent.push(JSON.parse(raw))
  }
  open() {
    this.readyState = 1
    this.onopen?.()
  }
  frame(frame) {
    this.onmessage?.({ data: JSON.stringify(frame) })
  }
  close() {
    this.readyState = 3
    this.onclose?.()
  }
}
globalThis.WebSocket = MockSocket
globalThis.location = { protocol: 'http:', host: 'localhost:5173' }
let snapshots
globalThis.fetch = async (url) => ({
  ok: true,
  status: 200,
  json: async () => snapshots[url.split('/').pop()],
})
function ack(socket, type, request) {
  socket.frame({
    type,
    requestId: request.requestId,
    roomId: request.roomId,
    sessionId: request.sessionId,
  })
}
test('TC-01: switch waits for unsubscribe and ignores old-room messages', async () => {
  snapshots = { R1: http('enter R1'), R2: http('switch R2') }
  const c = new RoomController(() => {})
  await c.open('R1')
  current.open()
  await tick()
  let sub = current.sent.at(-1)
  assert.equal(sub.type, 'subscribe')
  ack(current, 'subscribed', sub)
  await tick()
  const message = frames('TC-01 switch').find((x) => x.type === 'chat.message')
  current.frame(message)
  assert.equal(c.messages.length, 1)
  const switching = c.open('R2')
  await tick()
  const unsub = current.sent.at(-1)
  assert.equal(unsub.type, 'unsubscribe')
  assert.equal(current.sent.filter((x) => x.type === 'subscribe').length, 1)
  current.frame({ ...message, messageId: 'old' })
  assert.equal(c.messages.length, 0)
  ack(current, 'unsubscribed', unsub)
  await tick()
  sub = current.sent.at(-1)
  assert.deepEqual(
    [sub.type, sub.roomId, sub.sessionId],
    ['subscribe', 'R2', 'S2'],
  )
  ack(current, 'subscribed', sub)
  await switching
  current.frame({ ...message, messageId: 'late' })
  assert.equal(c.messages.length, 0)
  c.exit()
})
test('TC-02/03/04: close clears playback, denial and rate limit are visible', async () => {
  snapshots = { R1: http('enter R1') }
  const c = new RoomController(() => {})
  await c.open('R1')
  current.open()
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await tick()
  current.frame(frames('TC-03 denial').find((x) => x.code === 'MUTED'))
  assert.match(c.notice, /禁言/)
  current.frame(
    frames('TC-04 2 per second; length limit 5').find(
      (x) => x.code === 'RATE_LIMITED',
    ),
  )
  assert.match(c.notice, /太快/)
  snapshots.R1 = http('stopped')
  current.frame(
    frames('TC-02 reconnect and stopped').find((x) => x.type === 'room.closed'),
  )
  assert.equal(c.snapshot.playbackUrl, null)
  await tick()
  assert.equal(c.snapshot.room.status, 'OFFLINE')
  c.exit()
})

test('compressed chat batches retain room and session filtering', async () => {
  snapshots = { R1: http('enter R1') }
  const c = new RoomController(() => {})
  await c.open('R1')
  current.open()
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await tick()
  const message = frames('TC-01 switch').find((x) => x.type === 'chat.message')
  const payload = gzipSync(JSON.stringify({ type: 'chat.batch', items: [
    { ...message, messageId: 'first-batched' },
    { ...message, messageId: 'other-session', sessionId: 'old' },
    { ...message, messageId: 'following-batched' },
  ] }))
  current.onmessage({ data: new Uint8Array(payload).buffer })
  try {
    for (let i = 0; i < 100 && c.messages.length < 2; i++) await tick()
    assert.deepEqual(c.messages.map(item => item.messageId), ['first-batched', 'following-batched'])
  } finally { c.exit() }
})
test('online count refresh updates current room and stops after exit', async () => {
  snapshots = { R1: { ...http('enter R1'), onlineCount: 1 } }
  const c = new RoomController(() => {})
  await c.open('R1')
  current.open()
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await tick()
  snapshots.R1 = { ...snapshots.R1, onlineCount: 2 }
  await c.refreshCount()
  assert.equal(c.snapshot.onlineCount, 2)
  c.exit()
  await c.refreshCount()
  assert.equal(c.snapshot, null)
})
test('browser offline closes the socket and online probes session before resubscribing', async () => {
  const browser = new EventTarget()
  globalThis.window = browser
  snapshots = { R1: http('enter R1') }
  const originalFetch = globalThis.fetch
  let probes = 0
  globalThis.fetch = async (url) => {
    if (url.endsWith('/auth/session')) {
      probes++
      return {
        ok: true,
        status: 200,
        json: async () => ({
          userId: 'A',
          username: 'alice',
          roles: ['VIEWER'],
        }),
      }
    }
    return originalFetch(url)
  }
  const c = new RoomController(() => {})
  c.user = { userId: 'A', username: 'alice', roles: ['VIEWER'] }
  await c.open('R1')
  const old = current
  old.open()
  await tick()
  ack(old, 'subscribed', old.sent.at(-1))
  await tick()
  browser.dispatchEvent(new Event('offline'))
  assert.equal(old.readyState, 3)
  assert.equal(c.socket, null)
  assert.equal(c.status, '网络已断开')
  c.retry()
  assert.equal(c.socket, null)
  browser.dispatchEvent(new Event('online'))
  await tick()
  assert.equal(probes, 1)
  assert.notEqual(current, old)
  current.open()
  await tick()
  const sub = current.sent.at(-1)
  assert.equal(sub.type, 'subscribe')
  assert.equal(sub.sessionId, 'S1')
  ack(current, 'subscribed', sub)
  await tick()
  c.dispose()
  globalThis.fetch = originalFetch
  delete globalThis.window
})
test('gift display is deduplicated and fenced by room and live session', async () => {
  snapshots = { R1: http('enter R1'), R2: http('switch R2') }
  const c = new RoomController(() => {})
  await c.open('R1')
  current.open()
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await tick()
  const gift = {
    type: 'gift.display',
    eventId: 'event-1',
    roomId: 'R1',
    sessionId: c.snapshot.sessionId,
    giftId: 'rose',
    orderId: 'order-1',
    senderId: 'viewer',
    quantity: 1,
    totalCoins: 80,
    occurredAt: '2026-11-22T06:05:00Z',
  }
  current.frame(gift)
  current.frame(gift)
  assert.equal(c.gifts.length, 1)
  current.frame({ ...gift, eventId: 'bad-frame', quantity: -1 })
  current.frame({ ...gift, eventId: 'wrong-session', sessionId: 'old' })
  assert.equal(c.gifts.length, 1)
  const switching = c.open('R2')
  await tick()
  current.frame({ ...gift, eventId: 'late' })
  assert.equal(c.gifts.length, 0)
  ack(current, 'unsubscribed', current.sent.at(-1))
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await switching
  current.frame({ ...gift, eventId: 'later' })
  assert.equal(c.gifts.length, 0)
  c.exit()
})
test('gift replay cache survives same-session resubscription and remains bounded', async () => {
  snapshots = { R1: http('enter R1') }
  const c = new RoomController(() => {})
  await c.open('R1')
  current.open()
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await tick()
  const gift = {
    type: 'gift.display',
    eventId: 'same',
    roomId: 'R1',
    sessionId: c.snapshot.sessionId,
    giftId: 'rose',
    orderId: 'order',
    senderId: 'viewer',
    quantity: 1,
    totalCoins: 80,
    occurredAt: '2026-11-22T06:05:00Z',
  }
  current.frame(gift)
  const reopening = c.open('R1')
  await tick()
  ack(current, 'unsubscribed', current.sent.at(-1))
  await tick()
  ack(current, 'subscribed', current.sent.at(-1))
  await reopening
  current.frame(gift)
  assert.equal(c.gifts.length, 1)
  for (let i = 0; i < 1100; i++)
    current.frame({ ...gift, eventId: `event-${i}` })
  assert.equal(c.gifts.length, 100)
  assert.equal(c.giftEvents.size, 1000)
  current.frame({ ...gift, eventId: 'event-1099' })
  assert.equal(c.gifts.length, 100)
  c.exit()
})
