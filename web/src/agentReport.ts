import { reportEntries } from './agent.ts'

type Dict = Record<string, unknown>
type Fact = { label: string; value: string }
type Observation = { title: string; description: string; facts: Fact[] }
type QueueRow = { name: string; ready: string; consumers: string }
type DailyRow = { period: string; values: string[] }
type Suggestion = { action: 'OUTBOX_REPLAY'; eventId: string; previewFingerprint: string }
type Report = {
  domain: string
  name: string
  status: string
  headline: string
  facts: Fact[]
  observations: Observation[]
  limitations: string[]
  nextStep?: string
  verification?: string
  queues?: QueueRow[]
  rankings?: { host: string; income: string }[]
  daily?: DailyRow[]
  suggestions?: Suggestion[]
  raw: Dict
}

const domains: Record<string, string> = {
  BIZ: '经营分析', ORDER: '订单诊断', SYS: '系统诊断', MQ: '消息诊断', AUTO: '分析报告',
}
const statuses: Record<string, string> = {
  QUEUED: '待分析', RUNNING: '正在分析', RETRY_WAIT: '等待重试', WAITING_INPUT: '待补充信息',
  WAITING_APPROVAL: '待审批', SUCCEEDED: '分析完成', PARTIAL: '证据有限', CANCELLED: '已取消',
  FAILED: '分析失败', NEEDS_MANUAL: '待人工核查', complete: '分析完成', incomplete: '证据有限',
}
export function taskStatusLabel(value: string) {
  return statuses[value] || '状态待确认'
}

const kindLabels: Record<string, string> = { gift: '礼物订单', recharge: '充值订单', seckill: '秒杀订单' }
const orderStatus: Record<string, string> = { PAID: '已付款', PENDING_PAYMENT: '待支付', CLOSED: '已关闭' }
const publishStatus: Record<string, string> = { DEAD: '发布重试耗尽', PENDING: '待发布', SENT: '已发布' }
const classifications: Record<string, string> = {
  NORMAL: '现有记录一致', NORMAL_GRACE: '仍在正常等待期', POSSIBLE_DELIVERY: '可能存在交付异常',
  CONFIRMED_INCONSISTENCY: '已确认记录不一致', POSSIBLE_BUSINESS_OR_CHANNEL: '需核查业务状态或支付渠道',
  CONSUMED: '已确认消费', CONSUMER_FAILURE: '消费失败', ORPHAN_CONSUMER_FAILURE: '有消费失败记录，原始消息缺失',
  PUBLISH_EXHAUSTED: '发布重试耗尽', PUBLISH_PENDING: '消息待发布', DELIVERY_UNCONFIRMED: '已发布，消费未确认',
  NO_ORIGINAL: '未找到原始消息', UNKNOWN: '证据不足',
}
const reasons: Record<string, string> = {
  'Order was not found.': '平台没有查到这笔订单。请核对订单号和订单类型。',
  'Evidence is truncated; no inconsistency can be confirmed.': '本次查询的证据不完整，暂时无法确认异常。',
  'Gift debit differs from order amount.': '钱包实际扣除的金币与礼物订单金额不一致。',
  'Refund amount or wallet reversal differs from order amount.': '退款金额或钱包冲正与订单金额不一致。',
  'Gift net income differs from expected amount.': '主播净收入与订单应计金额不一致。',
  'Gift debit and net income match.': '钱包扣款和主播净收入与订单记录匹配。',
  'Income projection may still be in its 120-second grace period.': '主播收入仍处于 120 秒入账宽限期。',
  'Income projection is absent; inspect original event delivery and consumer evidence.': '暂未看到主播收入，请核对消息投递与消费记录。',
  'Paid order lacks an accepted matching payment.': '订单标记为已付款，但平台未查到金额及币种匹配的有效付款回调。',
  'Entitlement event was consumed but entitlement is absent.': '消息已记录消费，但仍未查到权益。',
  'Entitlement delivery may still be in its 120-second grace period.': '权益发放仍处于 120 秒宽限期。',
  'Entitlement is absent after the delivery grace period.': '平台已记录匹配的付款，超过交付宽限期仍未查到权益。',
  'Entitlement timing evidence is unavailable.': '权益交付的时间证据不足。',
  'Recharge credit differs from order.': '钱包实际入账的金币与充值订单应到账的金币不一致。',
  'Available paid-order evidence is consistent.': '已查询的付款和订单记录一致。',
  'Payment deadline has not passed.': '支付仍在有效期限内。',
  'Payment deadline passed; check channel and expiry processing.': '支付期限已过，请核对渠道结果及超时处理状态。',
  'Payment deadline is unavailable.': '当前证据缺少支付截止时间。',
  'Order is closed; inspect refund and channel evidence for late payments.': '订单已关闭，如有迟到支付需核对退款和渠道记录。',
  'Reservation has no associated order; inspect its state and deadline.': '找到预约记录，尚无关联订单。请核对预约状态和截止时间。',
}
const mqNotes: Record<string, string> = {
  PUBLISH_EXHAUSTED: '原始消息已进入失败终态，优先核对发布端日志。',
  PUBLISH_PENDING: '原始消息仍待发布，可按计划重试时间回查。',
  CONSUMER_FAILURE: '先查看该事件的消费失败记录，再核对业务数据库是否已落账。',
  DELIVERY_UNCONFIRMED: '发布记录存在，当前证据尚未确认消费结果。',
  CONSUMED: '已发现消费记录。请在对应业务记录中确认实际效果。',
  NO_ORIGINAL: '先核对事件 ID，再按业务对象追查原始事件。',
  ORPHAN_CONSUMER_FAILURE: '先核对失败记录对应的事件，并追查原始事件。',
  NORMAL_GRACE: '消息刚发布，可在等待期后重新核对消费记录。',
}
const metricLabels: Record<string, string> = {
  gift_orders_created: '礼物订单数', recharge_orders_created: '充值订单数', seckill_orders_created: '秒杀订单数',
  gift_gross_coins: '礼物毛额', gift_refund_coins: '礼物退款', gift_net_coins: '礼物净额',
  host_gross_income_coins: '主播毛收入', host_income_reversal_coins: '主播收入冲正',
  host_net_income_coins: '主播净收入', recharge_paid_order_count: '已支付充值单数',
  recharge_paid_fen: '充值实付', seckill_paid_order_count: '已支付秒杀单数',
  seckill_paid_gmv_fen: '秒杀支付成交额', seckill_channel_refund_fen: '秒杀渠道退款',
}
const backlogLabels: Record<string, string> = {
  outbox_pending: '待发布消息', outbox_dead: '发布重试耗尽', consumer_dead: '多次消费失败',
  compensation_open: '未完成补偿', reconciliation_open: '待处理对账',
}
const socketLabels: Record<string, string> = {
  activeConnections: '当前连接数', pendingChat: '待处理弹幕',
  rateLimitedChat: '累计限流弹幕', droppedChat: '累计丢弃弹幕',
}
const orderNextSteps: Record<string, string> = {
  CONFIRMED_INCONSISTENCY: '根据证据定位差异记录，请业务或财务人员复核。',
  POSSIBLE_DELIVERY: '查看关联事件的发布和消费记录，再核对相应业务结果。',
  POSSIBLE_BUSINESS_OR_CHANNEL: '核对订单或预约期限，并补查外部渠道结果。',
  NORMAL_GRACE: '超过对应的等待期后回查订单和业务记录。',
  UNKNOWN: '先核对订单号、订单类型和本次查询覆盖的数据范围。',
}

const dailyKeys = ['gift_net_coins', 'host_net_income_coins', 'recharge_paid_fen', 'seckill_paid_gmv_fen']
export const dailyLabels = dailyKeys.map(key => metricLabels[key])
const number = new Intl.NumberFormat('zh-CN')
const dict = (value: unknown): Dict => value && typeof value === 'object' && !Array.isArray(value) ? value as Dict : {}
const records = (value: unknown): Dict[] => Array.isArray(value) ? value.map(dict).filter(row => Object.keys(row).length > 0) : []
const text = (value: unknown) => typeof value === 'string' ? value.trim() : ''
const count = (value: unknown) => typeof value === 'number' && Number.isFinite(value) ? number.format(value) : '不可用'
const fact = (label: string, value: string): Fact[] => value ? [{ label, value }] : []
const measured = (value: unknown, unit: string) => finite(value) ? count(value) + unit : '不可用'
const finite = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)
const time = (value: unknown) => text(value).replace(/T(?=\d{2}:\d{2})/, ' ').replace(/(?:\.\d+)?Z$/, ' UTC')

function orderObservation(item: Dict): Observation {
  const row = dict(item.data)
  const orders = records(row.order), order = orders[0] || {}, reservation = records(row.reservation)[0] || {}
  const kind = text(row.kind)
  const listed = kind === 'gift' ? order.total_coins : kind === 'recharge' ? order.payable_fen : order.amount_fen
  const unit = kind === 'gift' ? ' 金币' : kind === 'recharge' || order.currency === 'CNY' ? ' 分' : ''
  const ledger = records(row.ledger)
  const deltas = ledger.filter(entry => entry.entry_type === (kind === 'gift' ? 'GIFT' : 'RECHARGE')).map(entry => entry.delta_coins)
  const recorded = deltas.length && deltas.every(finite) ? measured(deltas.reduce((sum, delta) => sum + delta, 0), ' 金币') : ''
  const orderEvidenceComplete = row.complete === true && orders.length === 1
  const ledgerComplete = orderEvidenceComplete && Array.isArray(row.ledger) && ledger.length === row.ledger.length
    && ledger.every(entry => typeof entry.entry_type === 'string')
  const actualCredit = !ledgerComplete ? '证据不足' : deltas.length ? recorded || '证据不足' : '本次未查到'
  const entitlements = records(row.entitlement)
  const entitlementEvidenceComplete = orderEvidenceComplete && Array.isArray(row.entitlement)
    && entitlements.length === row.entitlement.length && entitlements.every(entry => text(entry.created_at))
  const entitlement = entitlementEvidenceComplete ? (entitlements.length ? '已生成' : '本次未查到') : '证据不足'
  return {
    title: classifications[text(item.classification)] || '订单证据待核查',
    description: reasons[text(item.reason)] || '请结合下列记录查看本次查询的证据。',
    facts: [
      ...fact('订单类型', kindLabels[kind]),
      ...fact('订单 ID', text(row.order_id) || text(order.id)),
      ...fact('预约 ID', text(reservation.reservation_id)),
      ...fact('订单状态', orderStatus[text(order.status)]),
      ...fact('订单金额', finite(listed) && unit ? measured(listed, unit) : ''),
      ...fact('应到账', kind === 'recharge' && finite(order.credited_coins) ? measured(order.credited_coins, ' 金币') : ''),
      ...fact('实际入账', kind === 'recharge' ? actualCredit : ''),
      ...fact('权益记录', kind === 'seckill' ? entitlement : ''),
      ...fact('钱包变动', kind === 'gift' ? recorded : ''),
      ...fact('消费确认', records(row.outbox).some(event => event.consumed_at) ? '有消费记录，详见原始证据' : ''),
    ],
  }
}

function messageObservation(item: Dict): Observation {
  const row = dict(item.data), verdict = text(item.classification)
  return {
    title: classifications[verdict] || '消息证据待核查',
    description: mqNotes[verdict] || '请结合原始事件和消费记录排查。',
    facts: [
      ...fact('事件 ID', text(row.event_id)),
      ...fact('发布状态', publishStatus[text(row.status)]),
      ...fact('发布尝试', finite(row.attempts) ? measured(row.attempts, ' 次') : ''),
      ...fact('消费失败次数', finite(row.consumer_attempts) ? measured(row.consumer_attempts, ' 次') : ''),
      ...fact('消费确认', 'consumed_at' in row ? time(row.consumed_at) || '尚无确认记录' : ''),
      ...fact('下次发布重试', row.status === 'PENDING' ? time(row.next_attempt_at) : ''),
    ],
  }
}

function businessValue(key: string, value: unknown, units: Dict) {
  const unit = units[key] === 'CNY fen' || key.endsWith('_fen') ? ' 分' :
    units[key] === 'coins' || key.endsWith('_coins') ? ' 金币' : ''
  return measured(value, unit)
}

function formatReport(domain: string, raw: Dict): Report {
  const status = text(raw.status)
  const evidence = records(raw.evidence), metrics = dict(raw.metrics)
  const result: Report = {
    domain, name: domains[domain] || '分析报告', status: taskStatusLabel(status),
    headline: '当前任务尚无可展示的领域证据。',
    facts: [], observations: [], limitations: [], raw,
  }
  if (!evidence.length && !Object.keys(metrics).length) {
    result.headline = status === 'NEEDS_MANUAL' ? '当前证据不可用，请人工核查。' : '本次查询没有返回可用证据。'
    return result
  }
  if (domain === 'ORDER') {
    result.observations = evidence.map(orderObservation)
    result.headline = evidence.length === 1 ? result.observations[0].title :
      evidence.length ? '订单核对结果' : '本次筛查未返回订单。'
    result.limitations = ['结论基于平台已有记录。若需要确认渠道扣款结果，请另行核对渠道。']
    if (evidence.length === 1) result.nextStep = orderNextSteps[text(evidence[0].classification)]
  } else if (domain === 'MQ') {
    result.observations = evidence.map(messageObservation)
    result.headline = evidence.length === 1 ? result.observations[0].title :
      evidence.length ? '消息链路核对结果' : '本次查询未返回消息记录。'
    const telemetry = records(dict(metrics.queue_telemetry).items)[0] || {}
    result.queues = records(telemetry.queues).map(queue => ({
      name: queue.queue === 'livestream.m2.failed' ? '失败队列' : queue.queue === 'livestream.m2' ? '业务队列' : text(queue.queue),
      ready: queue.available === true ? count(queue.ready_messages) : '不可用',
      consumers: queue.available === true ? count(queue.consumers) : '不可用',
    }))
    result.limitations = ['发布、消费和业务落账需要分别核验。队列待处理数不含未确认消息。']
    if (telemetry.available !== true) result.limitations.push('至少一个队列的统计不可用。')
    result.suggestions = records(raw.suggestions).flatMap(item =>
      item.action === 'OUTBOX_REPLAY' && text(item.eventId) && /^[a-f0-9]{64}$/.test(text(item.previewFingerprint))
        ? [{ action: 'OUTBOX_REPLAY', eventId: text(item.eventId), previewFingerprint: text(item.previewFingerprint) }]
        : [],
    )
    if (result.suggestions.length) {
      result.nextStep = '核对受影响订单和原始事件后，可提交单条消息重放申请。由另一名管理员审批。'
      result.verification = '入队后查看消费记录和权益是否生成，以业务效果核验为准。'
    }
  } else if (domain === 'BIZ') {
    const units = dict(raw.units), period = evidence[0] || {}
    const missing = dict(period.missingPaidEvents)
    result.headline = status === 'PARTIAL' || status === 'incomplete' ? '经营数据有缺口，部分金额暂不可用' : '所选期间经营数据'
    result.facts = [
      ...fact('统计时段', period.from && period.to ? time(period.from) + ' 至 ' + time(period.to) : ''),
      ...Object.entries(metricLabels).filter(([key]) => key in metrics).map(([key, label]) => ({
        label, value: businessValue(key, metrics[key], units),
      })),
    ]
    result.rankings = records(dict(raw.rankings).hosts_by_net_income_coins).flatMap(row =>
      text(row.host_id) && finite(row.net_coins) ? [{ host: text(row.host_id), income: measured(row.net_coins, ' 金币') }] : [],
    )
    result.daily = records(raw.series).flatMap(row => text(row.from) && text(row.to) ? [{
      period: time(row.from) + ' 至 ' + time(row.to),
      values: dailyKeys.map(key => businessValue(key, dict(row.metrics)[key], units)),
    }] : [])
    result.limitations = ['金额按事件发生时间统计。金币与人民币分分别列示。退款可能对应更早的订单。']
    if (missing.recharge || missing.seckillCny) result.limitations.push(
      '缺少原始支付事件。充值 ' + count(missing.recharge) + ' 笔，秒杀 ' + count(missing.seckillCny) + ' 笔。',
    )
  } else if (domain === 'SYS') {
    const sample = evidence[0] || {}, readiness = dict(sample.readiness).status
    const socket = dict(metrics.socket)
    result.headline = readiness === 'DOWN' ? '当前节点数据库就绪检查失败' :
      readiness === 'UP' ? '当前节点数据库就绪' :
        'samples' in metrics ? '历史数据来自当前节点的本地采样' : '当前节点的系统快照'
    result.facts = [
      ...fact('采样时间', time(sample.observed_at)),
      ...fact('数据库就绪', readiness === 'UP' ? '通过' : readiness === 'DOWN' ? '失败' : ''),
      ...fact('历史采样', typeof metrics.sampling_enabled === 'boolean' ? (metrics.sampling_enabled ? '已开启' : '未开启') : ''),
      ...Object.entries(socketLabels).filter(([key]) => finite(socket[key])).map(([key, label]) => ({label, value: count(socket[key])})),
      ...Object.entries(backlogLabels).flatMap(([key, label]) => {
        const metric = dict(dict(metrics.database_backlog)[key])
        return Object.keys(metric).length ? [{label, value: metric.capped === true ? '超过 1,000' : count(metric.count)}] : []
      }),
    ]
    result.limitations = ['证据只覆盖当前节点。集群健康、历史覆盖和故障根因仍需其他监控或日志确认。']
    if (readiness === 'DOWN') result.nextStep = '先检查当前节点到数据库的连接与数据库运行状态。'
  }
  return result
}

export function diagnosticReport(result: Dict | undefined, domain: string, events: unknown[] = []) {
  const routed = events.map(dict).filter(event => event.kind === 'ROUTED').at(-1)
  const chosen = domain === 'AUTO' ? text(dict(routed?.details).domain) || domain : domain
  const reports = reportEntries(result, chosen).flatMap(([name, entry]) =>
    Object.keys(entry).length > 0 ? [formatReport(name, entry)] : [],
  )
  if (reports.length < 2) return { reports }

  const order = reports.find(report => report.domain === 'ORDER')
  const mq = reports.find(report => report.domain === 'MQ')
  const orders = records(order?.raw.evidence)
  const messages = records(mq?.raw.evidence)
  const entry = orders.length === 1 ? orders[0] : {}
  const data = dict(entry.data)
  const originalEvents = records(data.outbox).filter(event => event.event_type === 'seckill.entitlement.requested')
  const orderRow = records(data.order)[0]
  const orderId = text(data.order_id) || text(orderRow?.id)
  const matched = messages.filter(item => {
    const row = dict(item.data), id = text(row.event_id), aggregate = text(row.aggregate_id)
    return id && row.event_type === 'seckill.entitlement.requested' && (!aggregate || aggregate === orderId)
      && originalEvents.some(event => text(event.event_id) === id)
  })
  const linked = data.kind === 'seckill' && data.complete !== false && entry.classification === 'POSSIBLE_DELIVERY'
    && entry.reason === 'Entitlement is absent after the delivery grace period.'
    && orderRow?.status === 'PAID' && matched.length === 1
  const verdict = linked ? text(matched[0].classification) : ''
  const event = linked ? dict(matched[0].data) : {}
  const eventId = text(event.event_id)
  const replay = eventId && mq?.suggestions?.some(item => item.eventId === eventId)
  const failure = ['PUBLISH_EXHAUSTED', 'CONSUMER_FAILURE'].includes(verdict)
  return {
    reports,
    overview: linked ? {
      headline: failure ? '已付款，权益交付卡在' + (verdict === 'PUBLISH_EXHAUSTED' ? '消息发布' : '消息消费') :
        '已付款，权益交付仍待核查',
      description: '订单与消息报告引用同一条秒杀权益事件。',
      facts: [
        { label: '付款记录', value: '平台已记录匹配付款' },
        { label: '权益记录', value: '超过交付宽限期仍未查到' },
        { label: '原始消息', value: classifications[verdict] || '待核查' },
        ...fact('发布尝试', finite(event.attempts) ? measured(event.attempts, ' 次') : ''),
      ],
      nextStep: replay ? '核对原始事件后提交重放申请，由另一名管理员审批。' : mqNotes[verdict] || '核对原始消息、消费记录和权益状态。',
      verification: replay ? '审批通过并入队后，核验原事件已消费且权益已生成。' : undefined,
    } : {
      headline: reports.map(report => report.name).join('与') + '结果',
      description: '各领域结论按下方证据查看。跨领域因果关系仍需核实。',
      facts: reports.map(report => ({ label: report.name, value: report.headline })),
    },
  }
}


const modelReasons: Record<string, string> = {
  EGRESS_NOT_APPROVED: '本任务未启用证据外发。',
  CONFIGURATION: '模型接入配置尚未就绪。',
  CIRCUIT_OPEN: '模型服务暂时暂停调用。',
  TIMEOUT: '模型在时限内未返回。',
  DEADLINE: '本任务预留给模型的时间不足。',
  RATE_LIMITED: '模型服务达到限流阈值。',
  CREDENTIAL_OR_QUOTA: '模型凭证或额度不可用。',
  PROVIDER_REJECTED: '模型服务拒绝了请求。',
  PROVIDER_UNAVAILABLE: '暂时无法连接模型服务。',
  INVALID_OUTPUT: '模型输出未通过格式校验。',
  UNSUPPORTED_DECISION: '模型引用超出了本次证据范围。',
  INPUT_TOO_LARGE: '待解读证据超过模型输入上限。',
  INSUFFICIENT_EVIDENCE: '没有足够证据生成模型辅助结论。',
  BUDGET: '本次模型调用预算已用完。',
  FOLLOW_UP_DEADLINE: '剩余时间不足，未补查。',
  FOLLOW_UP_ALREADY_USED: '本次授权已使用补查额度。',
  NO_NEW_EVIDENCE: '复核结果一致，已结束研判。',
  LOW_PRIORITY_DECISION: '模型未优先处理已确认的异常。',
  FOLLOW_UP_INCOMPLETE: '补查证据不完整。',
  FOLLOW_UP_UNAVAILABLE: '补查暂不可用。',
  FOLLOW_UP_SUMMARY_UNAVAILABLE: '已保存补查事实，模型未能完成第二次归纳。',
}

export function modelAssistReport(result: Dict | undefined) {
  const assist = dict(result?.modelAssist), status = text(assist.status)
  const reason = modelReasons[text(assist.reason)]
  if (status === 'DEGRADED') return {
    title: '基础诊断已保留',
    note: reason || '模型辅助暂不可用。',
    evidence: [],
  }
  if (status !== 'ENHANCED' || !text(assist.title)) return undefined
  const followUp = dict(assist.followUp)
  return {
    title: text(assist.title),
    note: reason,
    evidence: Array.isArray(assist.evidence) ? assist.evidence.map(text).filter(Boolean) : [],
    nextStep: text(assist.nextStep),
    followUp: text(followUp.title) && text(followUp.evidence) ? {
      title: text(followUp.title), evidence: text(followUp.evidence),
    } : undefined,
  }
}
