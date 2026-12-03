type Obj = Record<string, unknown>
type Entry = { id: number; kind: string; details: Obj; createdAt: string }
type Dispatch = {
  id: number
  category: 'tool' | 'model' | 'status'
  name: string
  phase: string
  outcome: string
  elapsed: string
  info: string
  timestamp: string
}

const toolLabels: Record<string, string> = {
  get_business_metrics: '读取经营指标', get_order_diagnostics: '核对订单记录', get_system_snapshot: '读取系统快照',
  list_reliability_issues: '查询消息异常', get_event_trace: '追踪原始消息', get_queue_metrics: '读取队列快照',
  preview_outbox_replay: '只读检查重放资格',
}
const domainLabels: Record<string, string> = {
  BIZ: '经营分析', ORDER: '订单诊断', SYS: '系统诊断', MQ: '消息诊断', MULTI: '跨域联查',
}
const phaseLabels: Record<string, string> = {
  BASELINE: '基础取证', FOLLOW_UP: '模型补查', INITIAL: '优先级判断', REPAIR: '修正重试', REVIEW: '补查复核',
}
const outcomeLabels: Record<string, string> = {
  SUCCEEDED: '成功', PARTIAL: '证据有限', FAILED: '失败', SKIPPED: '跳过', STARTED: '进行中', UNFINISHED: '未记录结果',
}
const reasons: Record<string, string> = {
  TIMEOUT: '调用超时', BUDGET: '调用预算不足', DEADLINE: '剩余时间不足', RATE_LIMITED: '模型服务限流',
  INVALID_OUTPUT: '输出格式无效或不完整', UNSUPPORTED_DECISION: '证据引用或补查选择不合法',
  LOW_PRIORITY_DECISION: '忽略了明确异常', PROVIDER_UNAVAILABLE: '模型服务暂不可用',
  PROVIDER_REJECTED: '模型服务拒绝请求', CREDENTIAL_OR_QUOTA: '模型凭证或额度不可用',
  UNAUTHORIZED: '未获查询授权', INVALID_TOOL_RESPONSE: '工具响应格式无效', JAVA_UNAVAILABLE: '暂时无法连接 Java 服务',
  QUERY_FAILED: 'Java 查询失败', NO_NEW_EVIDENCE: '补查与初次结果一致，结束模型研判',
  FOLLOW_UP_ALREADY_USED: '本次授权已完成一次补查', CIRCUIT_OPEN: '模型暂停调用',
  FOLLOW_UP_DEADLINE: '时间不足，跳过补查', FOLLOW_UP_INCOMPLETE: '补查证据不完整',
  FOLLOW_UP_UNAVAILABLE: '补查暂不可用', FOLLOW_UP_SUMMARY_UNAVAILABLE: '补查证据已保留',
}
const keys: Record<string, string> = {
  from: '起始时间', to: '结束时间', kind: '类型', orderId: '单笔订单', orderIds: '订单列表',
  eventId: '单条事件', aggregateId: '业务对象', roomId: '直播间', sessionId: '直播场次',
}
const obj = (value: unknown): Obj => value && typeof value === 'object' && !Array.isArray(value) ? value as Obj : {}
const text = (value: unknown) => typeof value === 'string' ? value : ''
const isCount = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
const count = (value: unknown) => isCount(value) ? value : 0
const timestamp = (value: string) => value.replace('T', ' ').replace(/(?:\.\d+)?(?:Z|\+00:00)$/, ' UTC')

export function traceId(value: unknown) {
  return count(obj(value).id)
}

export function mergeTrace(current: unknown[], next: unknown[]) {
  const byId = new Map(current.map(event => [traceId(event), event]))
  next.forEach(event => { if (traceId(event)) byId.set(traceId(event), event) })
  return [...byId.entries()].sort(([a], [b]) => a - b).map(([, event]) => event)
}

export function executionCounts(value: unknown) {
  const data = obj(value)
  return {
    tools: count(data.tool_calls), distinct: count(data.distinct_tools), followUps: count(data.follow_up_calls),
    success: count(data.tool_succeeded), partial: count(data.tool_partial), failures: count(data.tool_failed),
    skipped: count(data.tool_skipped), unfinished: count(data.tool_unfinished),
    model: count(data.model_calls), modelSuccess: count(data.model_succeeded), modelFailures: count(data.model_failed),
    modelUnfinished: count(data.model_unfinished),
  }
}

function attemptKey(event: Entry) {
  if (event.kind.startsWith('TOOL_')) return text(event.details.attemptId)
  return 'model:' + event.details.fence + ':' + event.details.round
}

function summarize(event: Entry, final: boolean): Dispatch {
  const {details, kind} = event
  const category = kind.startsWith('TOOL_') ? 'tool' : 'model'
  const outcome = text(details.outcome) || (kind.endsWith('SKIPPED') ? 'SKIPPED' : final ? 'UNFINISHED' : 'STARTED')
  const scope = Array.isArray(details.filterKeys) ? details.filterKeys.map(key => keys[text(key)]).filter(Boolean) : []
  const reason = reasons[text(details.reason)]
  const info = [
    scope.length ? '范围 ' + scope.join('、') : '',
    isCount(details.itemCount) ? '返回 ' + details.itemCount + ' 项' : '',
    isCount(details.factCount) ? '提供 ' + details.factCount + ' 项证据' : '',
    isCount(details.candidateCount) ? details.candidateCount + ' 个补查候选' : '',
    isCount(details.httpStatus) ? 'HTTP ' + details.httpStatus : '',
    reason || '',
  ].filter(Boolean).join(' · ')
  return {
    id: event.id, category,
    name: category === 'tool' ? (toolLabels[text(details.tool)] || '只读查询') : '模型研判',
    phase: phaseLabels[text(details.phase) || text(details.stage)] || '',
    outcome: outcomeLabels[outcome] || outcomeLabels.UNFINISHED,
    elapsed: isCount(details.elapsedMs) ? details.elapsedMs + ' ms' : '',
    info, timestamp: timestamp(event.createdAt),
  }
}

export function dispatchTimeline(records: unknown[], final: boolean): Dispatch[] {
  const entries: Entry[] = records.map(value => {
    const entry = obj(value)
    return { id: traceId(value), kind: text(entry.kind), details: obj(entry.details), createdAt: text(entry.createdAt) }
  })
  const finished = new Set(entries
    .filter(entry => entry.kind === 'TOOL_FINISHED' || entry.kind === 'MODEL_FINISHED')
    .map(attemptKey))
  return entries.flatMap(entry => {
    if (['TOOL_FINISHED', 'TOOL_SKIPPED', 'MODEL_FINISHED'].includes(entry.kind)) return [summarize(entry, final)]
    if (['TOOL_STARTED', 'MODEL_STARTED'].includes(entry.kind) && !finished.has(attemptKey(entry))) return [summarize(entry, final)]
    if (entry.kind === 'ROUTED' || entry.kind === 'MODEL_ASSIST') {
      const domain = domainLabels[text(entry.details.domain)]
      const model = entry.kind === 'MODEL_ASSIST'
      return [{
        id: entry.id, category: 'status' as const, name: model ? '模型阶段结束' : '选定诊断范围',
        phase: '', outcome: model ? (entry.details.status === 'DEGRADED' ? '已降级' : '已完成') : '已确定',
        elapsed: '', info: model ? (reasons[text(entry.details.reason)] || '') : (domain || '待补充信息'),
        timestamp: timestamp(entry.createdAt),
      }]
    }
    return []
  }).sort((a, b) => b.id - a.id)
}

