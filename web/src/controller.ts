export interface User {
  userId: string
  username: string
  roles: string[]
}
export interface Snapshot {
  room: {
    roomId: string
    hostId: string
    title: string
    coverUrl: string | null
    status: 'LIVE' | 'OFFLINE' | 'SUSPENDED'
  }
  sessionId: string | null
  playbackUrl: string | null
  onlineCount: number
  asOf: string
}
export interface Chat {
  messageId: string
  userId: string
  text: string
  sentAt: string
  roomId: string
  sessionId: string
  reportProof?: string
}
export interface GiftFrame {
  type: 'gift.display'
  eventId: string
  roomId: string
  sessionId: string
  orderId: string
  senderId: string
  giftId: string
  quantity: number
  totalCoins: number
  occurredAt: string
}
function isGiftFrame(frame: Frame): frame is GiftFrame {
  return (
    frame.type === 'gift.display' &&
    [
      'eventId',
      'roomId',
      'sessionId',
      'orderId',
      'senderId',
      'giftId',
      'occurredAt',
    ].every(
      (field) => typeof frame[field] === 'string' && frame[field].length > 0,
    ) &&
    Number.isSafeInteger(frame.quantity) &&
    frame.quantity >= 1 &&
    frame.quantity <= 100 &&
    Number.isSafeInteger(frame.totalCoins) &&
    frame.totalCoins > 0 &&
    Number.isFinite(Date.parse(frame.occurredAt))
  )
}
export class ApiError extends Error {
  code: string
  status: number
  constructor(code: string, message: string, status: number) {
    super(message)
    this.code = code
    this.status = status
  }
}
export async function api<T>(
  path: string,
  method = 'GET',
  body?: unknown,
  idempotencyKey?: string,
): Promise<T> {
  const response = await fetch('/api/v1' + path, {
    method,
    credentials: 'same-origin',
    headers: {
      ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      ...(idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (!response.ok) {
    const data = await response.json().catch(() => ({}))
    throw new ApiError(
      data.code || 'NETWORK_ERROR',
      data.message || `请求失败 (${response.status})`,
      response.status,
    )
  }
  return response.status === 204 ? (undefined as T) : response.json()
}
export const feedback: Record<string, string> = {
  UNAUTHENTICATED: '请先登录后发言',
  FORBIDDEN: '没有执行此操作的权限',
  MUTED: '你在此房间已被禁言',
  RATE_LIMITED: '发送太快，请稍后再试',
  INVALID_MESSAGE: '消息为空或超过长度限制',
  STALE_SESSION: '直播已结束或已重新开始，请刷新房间',
  NOT_SUBSCRIBED: '尚未连接到直播间',
  ALREADY_SUBSCRIBED: '房间订阅冲突，请重试',
  STATE_CONFLICT: '直播状态已变化，请刷新房间',
  INVALID_REQUEST: '请求内容无效',
  NOT_FOUND: '房间不存在',
  NETWORK_ERROR: '网络连接失败，请稍后重试',
  ACCOUNT_DISABLED: '该账号已停用，请联系管理员',
}
type Frame = Record<string, any>
export class RoomController {
  socket: WebSocket | null = null
  snapshot: Snapshot | null = null
  desired = ''
  subscribed: { roomId: string; sessionId: string } | null = null
  messages: Chat[] = []
  gifts: GiftFrame[] = []
  private giftEvents = new Set<string>()
  private acceptingGifts = false
  status = '未连接'
  notice = ''
  user: User | null = null
  private seq = 0
  private generation = 0
  private attempt = 0
  private timer: ReturnType<typeof setTimeout> | null = null
  private heartbeat: ReturnType<typeof setInterval> | null = null
  private countTimer: ReturnType<typeof setInterval> | null = null
  private countInFlight = false
  private pending = new Map<
    string,
    {
      resolve: (f: Frame) => void
      reject: (e: Error) => void
      timer: ReturnType<typeof setTimeout>
    }
  >()
  private changed: () => void
  private online =
    typeof navigator === 'undefined' || navigator.onLine !== false
  private offlineHandler = () => {
    this.online = false
    this.generation++
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.resetSocket()
    this.status = '网络已断开'
    this.update()
  }
  private onlineHandler = () => {
    this.online = true
    this.attempt = 0
    if (!this.desired) return
    void this.resumeOnline()
  }
  constructor(changed: () => void) {
    this.changed = changed
    if (typeof window !== 'undefined') {
      window.addEventListener('offline', this.offlineHandler)
      window.addEventListener('online', this.onlineHandler)
    }
  }
  private async resumeOnline() {
    if (this.user) {
      try {
        await this.probe()
      } catch {
        this.reconnect()
        return
      }
    }
    if (this.online && this.desired) this.connect()
  }
  private resetSocket() {
    const socket = this.socket
    this.socket = null
    this.acceptingGifts = false
    this.subscribed = null
    if (this.heartbeat) clearInterval(this.heartbeat)
    this.heartbeat = null
    if (this.countTimer) clearInterval(this.countTimer)
    this.countTimer = null
    for (const p of this.pending.values()) {
      clearTimeout(p.timer)
      p.reject(new Error('连接已断开，发送结果未知'))
    }
    this.pending.clear()
    socket?.close()
  }
  dispose() {
    this.exit()
    if (typeof window !== 'undefined') {
      window.removeEventListener('offline', this.offlineHandler)
      window.removeEventListener('online', this.onlineHandler)
    }
  }
  private update() {
    this.changed()
  }
  private id() {
    return `web-${++this.seq}`
  }
  private send(frame: Frame) {
    if (!this.online || this.socket?.readyState !== WebSocket.OPEN)
      throw new Error('连接尚未就绪')
    this.socket.send(JSON.stringify(frame))
  }
  private command(frame: Frame): Promise<Frame> {
    const requestId = this.id()
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(requestId)
        reject(new Error('服务器响应超时'))
        this.socket?.close()
      }, 8000)
      this.pending.set(requestId, { resolve, reject, timer })
      try {
        this.send({ ...frame, requestId })
      } catch (e) {
        clearTimeout(timer)
        this.pending.delete(requestId)
        reject(e)
      }
    })
  }
  async probe() {
    try {
      this.user = await api<User>('/auth/session')
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) this.user = null
      else throw e
    }
    this.update()
  }
  connect() {
    if (!this.online || this.socket || !this.desired) return
    this.status = this.attempt ? '正在重新连接' : '正在连接'
    this.update()
    const url = `${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws/v1`
    const canReadBatches = typeof DecompressionStream === 'function'
    const socket = new WebSocket(url, canReadBatches ? ['ls.chat-batch.v1'] : [])
    socket.binaryType = 'arraybuffer'
    let batches = Promise.resolve()
    this.socket = socket
    socket.onopen = () => {
      if (socket !== this.socket) return
      this.status = '已连接'
      this.heartbeat = setInterval(() => {
        try {
          this.send({ type: 'ping', requestId: this.id() })
        } catch {}
      }, 25000)
      this.countTimer = setInterval(() => {
        void this.refreshCount()
      }, 15000)
      this.update()
      void this.sync()
    }
    socket.onmessage = (e) => {
      if (socket !== this.socket) return
      if (typeof e.data === 'string') {
        this.receiveWireFrame(e.data)
        return
      }
      if (!canReadBatches || !(e.data instanceof ArrayBuffer)) return
      const subscription = this.subscribed
      const data = e.data
      batches = batches.then(async () => {
        if (socket !== this.socket || subscription !== this.subscribed) return
        const stream = new Blob([data]).stream().pipeThrough(new DecompressionStream('gzip'))
        const text = await new Response(stream).text()
        if (socket === this.socket && subscription === this.subscribed) this.receiveWireFrame(text)
      }).catch(() => {})
    }
    socket.onclose = () => {
      if (socket !== this.socket) return
      this.resetSocket()
      this.status = '连接已断开'
      this.update()
      this.reconnect()
    }
    socket.onerror = () => socket.close()
  }

  private receiveWireFrame(raw: string) {
    try {
      const frame = JSON.parse(raw)
      if (frame?.type !== 'chat.batch') {
        this.receive(frame)
        return
      }
      if (!Array.isArray(frame.items) || frame.items.length > 64) return
      for (const item of frame.items)
        if (item?.type === 'chat.message') this.receive(item)
    } catch {}
  }
  private reconnect() {
    if (!this.online || !this.desired || this.timer || this.attempt >= 8) {
      if (this.attempt >= 8) {
        this.status = '连接失败，请手动重试'
        this.update()
      }
      return
    }
    const delay =
      Math.min(30000, 1000 * 2 ** this.attempt++) * (0.8 + Math.random() * 0.4)
    this.timer = setTimeout(async () => {
      this.timer = null
      if (!this.online || !this.desired) return
      if (this.user) {
        try {
          await this.probe()
        } catch {
          this.reconnect()
          return
        }
      }
      this.connect()
    }, delay)
  }
  retry() {
    this.attempt = 0
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.connect()
  }
  async open(roomId: string) {
    roomId = roomId.trim()
    if (!roomId) return
    if (this.desired !== roomId) {
      this.snapshot = null
      this.gifts = []
      this.giftEvents.clear()
    }
    this.desired = roomId
    this.acceptingGifts = false
    this.messages = []
    this.notice = ''
    this.generation++
    if (!this.online) this.status = '网络已断开'
    this.update()
    if (!this.socket) this.connect()
    else if (this.socket.readyState === WebSocket.OPEN) await this.sync()
  }
  private syncTail: Promise<void> = Promise.resolve()
  private sync() {
    this.syncTail = this.syncTail.then(() => this.performSync())
    return this.syncTail
  }
  private async performSync() {
    const generation = ++this.generation
    const roomId = this.desired
    if (!roomId) return
    try {
      if (this.subscribed) {
        const old = this.subscribed
        await this.command({ type: 'unsubscribe', ...old })
        this.subscribed = null
      }
      if (generation !== this.generation || roomId !== this.desired) return
      const fresh = await api<Snapshot>(`/rooms/${encodeURIComponent(roomId)}`)
      if (generation !== this.generation || roomId !== this.desired) return
      if (this.snapshot && this.snapshot.sessionId !== fresh.sessionId) {
        this.gifts = []
        this.giftEvents.clear()
      }
      this.snapshot = fresh
      this.update()
      if (this.snapshot.room.status === 'LIVE' && this.snapshot.sessionId) {
        const sub = { roomId, sessionId: this.snapshot.sessionId }
        await this.command({ type: 'subscribe', ...sub })
        this.subscribed = sub
        this.attempt = 0
        if (generation !== this.generation) return
        this.acceptingGifts = true
        void this.refreshCount()
      }
      this.update()
    } catch (e) {
      if (generation === this.generation) {
        this.notice =
          e instanceof ApiError
            ? feedback[e.code] || e.message
            : (e as Error).message
        this.update()
      }
    }
  }
  private async refreshCount() {
    const current = this.snapshot
    const generation = this.generation
    if (
      !current ||
      !this.desired ||
      this.countInFlight ||
      this.socket?.readyState !== WebSocket.OPEN
    )
      return
    this.countInFlight = true
    try {
      const fresh = await api<Snapshot>(
        `/rooms/${encodeURIComponent(this.desired)}`,
      )
      if (
        generation === this.generation &&
        this.snapshot === current &&
        fresh.room.roomId === this.desired &&
        fresh.sessionId === current.sessionId
      ) {
        this.snapshot = {
          ...current,
          onlineCount: fresh.onlineCount,
          asOf: fresh.asOf,
        }
        this.update()
      }
    } catch {
      /* A later refresh or reconnect can retry without disturbing the room. */
    } finally {
      this.countInFlight = false
    }
  }
  receive(frame: Frame) {
    const pending = this.pending.get(frame.requestId)
    if (pending) {
      clearTimeout(pending.timer)
      this.pending.delete(frame.requestId)
      if (frame.type === 'error')
        pending.reject(new ApiError(frame.code, frame.message, 0))
      else pending.resolve(frame)
    }
    if (frame.type === 'error' && !pending) {
      this.notice = feedback[frame.code] || frame.message
      this.update()
      return
    }
    const current = this.snapshot
    if (
      !current ||
      frame.roomId !== this.desired ||
      frame.roomId !== current.room.roomId ||
      frame.sessionId !== current.sessionId
    )
      return
    if (
      frame.type === 'chat.message' &&
      !this.messages.some((m) => m.messageId === frame.messageId)
    ) {
      this.messages.push(frame as Chat)
      if (this.messages.length > 200) this.messages.shift()
      this.update()
    }
    if (
      isGiftFrame(frame) &&
      this.acceptingGifts &&
      this.subscribed?.roomId === frame.roomId &&
      this.subscribed?.sessionId === frame.sessionId &&
      !this.giftEvents.has(frame.eventId)
    ) {
      this.giftEvents.add(frame.eventId)
      // Keep ten times the visible 100 gifts to absorb normal replays without unbounded growth.
      if (this.giftEvents.size > 1000)
        this.giftEvents.delete(this.giftEvents.values().next().value!)
      this.gifts.push(frame)
      if (this.gifts.length > 100) this.gifts.shift()
      this.update()
    }
    if (frame.type === 'room.closed') {
      this.gifts = []
      this.giftEvents.clear()
      this.acceptingGifts = false
      this.subscribed = null
      this.snapshot = {
        ...current,
        sessionId: null,
        playbackUrl: null,
        room: {
          ...current.room,
          status: frame.reason === 'SUSPENDED' ? 'SUSPENDED' : 'OFFLINE',
        },
      }
      this.notice = frame.reason === 'SUSPENDED' ? '房间已被封停' : '直播已结束'
      this.update()
      void this.sync()
    }
  }
  chat(text: string) {
    if (!text.trim()) {
      this.notice = '请输入消息'
      this.update()
      return
    }
    if (
      !this.subscribed ||
      !this.snapshot ||
      this.subscribed.roomId !== this.desired
    ) {
      this.notice = '尚未连接到直播间'
      this.update()
      return
    }
    try {
      this.send({
        type: 'chat.send',
        requestId: this.id(),
        clientMessageId: this.id(),
        ...this.subscribed,
        text,
      })
      this.notice = ''
      this.update()
    } catch {
      this.notice = '连接已断开，消息未发送'
      this.update()
    }
  }
  exit() {
    this.desired = ''
    this.generation++
    this.snapshot = null
    this.messages = []
    this.gifts = []
    this.giftEvents.clear()
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.resetSocket()
    this.status = '未连接'
    this.update()
  }
}
