import { api, ApiError } from './controller.ts'

export interface Campaign {
  campaignId: string
  title: string
  entitlementName: string
  amountFen: number
  currency: string
  startsAt: string
  endsAt: string
  status: string
  totalStock?: number
  availableStock?: number
}

export interface Attempt {
  attemptId: string
  campaignId: string
  reservationId: string
  status: 'QUEUED' | 'ORDER_CREATED' | 'EXPIRED'
  reserveBy: string
  orderId: string | null
}

export interface SaleOrder {
  orderId: string
  campaignId: string
  reservationId: string
  amountFen: number
  currency: string
  status: 'PENDING_PAYMENT' | 'PAID' | 'CLOSED'
  createdAt: string
  payBy: string
  serverTime: string
  entitlementId: string | null
  refundStatus: 'PENDING' | 'REFUNDED' | null
}

export const saleErrors: Record<string, string> = {
  CAMPAIGN_NOT_OPEN: '活动尚未开始',
  CAMPAIGN_PAUSED: '活动已暂停',
  CAMPAIGN_ENDED: '活动已结束',
  PURCHASE_LIMIT_REACHED: '本活动的秒杀资格已使用',
  SOLD_OUT: '已售罄',
  IDEMPOTENCY_CONFLICT: '请求号冲突，请联系支持',
  RATE_LIMITED: '请求过于频繁，请稍后查询或使用原请求号重试',
  PAYMENT_EXPIRED: '支付期限已过，正在查询订单',
  FORBIDDEN: '没有活动运营权限',
  UNAUTHENTICATED: '请先登录',
  STATE_CONFLICT: '活动状态已变化，请刷新后重试',
}

export function saleError(e: unknown): string {
  return e instanceof ApiError
    ? saleErrors[e.code] || e.message
    : '网络异常，请查询结果后使用原请求号重试'
}

export function remainingSeconds(
  payBy: string,
  serverTime: string,
  receivedAt: number,
  now = Date.now(),
): number {
  return Math.max(
    0,
    Math.ceil((Date.parse(payBy) - Date.parse(serverTime) - Math.max(0, now - receivedAt)) / 1000),
  )
}

// One scope belongs to one mounted panel and its associated account.
export function requestScope() {
  let active = true
  return {
    isActive: () => active,
    apply: (update: () => void) => { if (active) update() },
    close: () => { active = false },
  }
}

export class SaleClient {
  private userId: string
  private storage: Storage

  constructor(userId: string, storage: Storage = localStorage) {
    this.userId = userId
    this.storage = storage
  }

  private key(campaignId: string) {
    return `livestream.sale.${encodeURIComponent(this.userId)}.${encodeURIComponent(campaignId)}`
  }

  attemptId(campaignId: string) {
    return this.storage.getItem(this.key(campaignId))
  }

  async query(campaignId: string, attemptId: string) {
    return api<Attempt>(`/campaigns/${encodeURIComponent(campaignId)}/attempts/${encodeURIComponent(attemptId)}`)
  }

  async submit(campaignId: string): Promise<Attempt> {
    let id = this.attemptId(campaignId)
    if (!id) {
      id = crypto.randomUUID()
      this.storage.setItem(this.key(campaignId), id)
    }
    try {
      return await api<Attempt>(`/campaigns/${encodeURIComponent(campaignId)}/attempts`, 'POST', {}, id)
    } catch (e) {
      if (e instanceof ApiError && e.status === 409 && e.code !== 'IDEMPOTENCY_CONFLICT') {
        this.storage.removeItem(this.key(campaignId))
      }
      throw e
    }
  }

  order(id: string) {
    return api<SaleOrder>(`/seckill/orders/${encodeURIComponent(id)}`)
  }

  pay(id: string) {
    return api<SaleOrder>(`/seckill/orders/${encodeURIComponent(id)}/simulate-payment`, 'POST', {})
  }
}

