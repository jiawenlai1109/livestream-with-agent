export type OrderKind = 'gift' | 'recharge' | 'seckill'
export type OrderTarget = { orderKind: OrderKind; orderId: string }
export type ConversationTurn = { turnNumber: number; taskId: string; prompt: string; createdAt: string }
export type OrderConversation = OrderTarget & {
  conversationId: string
  anchorTaskId: string
  turns: ConversationTurn[]
  olderBefore: number | null
}

export const orderKindLabels: Record<OrderKind, string> = {
  gift: '礼物订单',
  recharge: '充值订单',
  seckill: '秒杀订单',
}

function object(value: unknown): Record<string, unknown> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {}
}

function exactOrder(value: unknown): OrderTarget | undefined {
  const filters = object(value)
  const kind = filters.kind
  if (kind !== 'gift' && kind !== 'recharge' && kind !== 'seckill') return
  if (Object.keys(filters).length !== 2) return
  const id = filters.orderId ?? (Array.isArray(filters.orderIds) && filters.orderIds.length === 1 ? filters.orderIds[0] : undefined)
  if (typeof id === 'string' && /^[A-Za-z0-9_-]{1,36}$/.test(id)) return { orderKind: kind, orderId: id }
}

export function orderConversationTarget(domain: string, filters: unknown): OrderTarget | undefined {
  if (domain === 'ORDER') return exactOrder(filters)
  if (domain !== 'AUTO') return
  const branches = object(filters).domains
  if (!Array.isArray(branches)) return exactOrder(filters)
  const order = branches.map(object).filter(branch => branch.domain === 'ORDER')
  if (order.length === 1) return exactOrder(order[0].filters)
}

export function mergeConversationTurns(current: ConversationTurn[], page: ConversationTurn[]) {
  const turns = new Map(current.map(turn => [turn.turnNumber, turn]))
  for (const turn of page) turns.set(turn.turnNumber, turn)
  return [...turns.values()].sort((a, b) => a.turnNumber - b.turnNumber)
}

