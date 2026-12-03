import { test } from 'node:test'
import assert from 'node:assert/strict'
import { agentInput, parseAgentFilters, buildPreset, displayStatus, reportEntries } from '../src/agent.ts'
import { mergeConversationTurns, orderConversationTarget } from '../src/agentConversation.ts'
import { diagnosticReport, modelAssistReport, taskStatusLabel } from '../src/agentReport.ts'
import { dispatchTimeline, executionCounts, mergeTrace } from '../src/agentExecution.ts'

test('structured input carries the observed version and narrows only AUTO', () => {
  assert.deepEqual(agentInput(4, 'AUTO', 'SYS', '{}'), {expectedVersion: 4, filters: {}, domain: 'SYS'})
  assert.deepEqual(agentInput(5, 'ORDER', 'SYS', '{"orderId":"o"}'), {expectedVersion: 5, filters: {orderId: 'o'}})
})

test('filter parser rejects arrays, null and invalid JSON', () => {
  for (const text of ['[]', 'null', 'bad']) assert.throws(() => parseAgentFilters(text))
})

test('presets require relevant identifiers and create explicit plans', () => {
  const fields = {from:'',to:'',orderKind:'seckill',orderId:'o1',eventId:'e1',mqKind:'PUBLISH'}
  assert.deepEqual(buildPreset('order_mq', fields, 'AUTO', '{}'), {domain:'AUTO',filters:{domains:[{domain:'ORDER',filters:{kind:'seckill',orderId:'o1'}},{domain:'MQ',filters:{eventId:'e1'}}]}})
  assert.deepEqual(buildPreset('sys_mq', {...fields,eventId:''}, 'AUTO', '{}').filters.domains[1], {domain:'MQ',filters:{kind:'PUBLISH'}})
  assert.throws(() => buildPreset('order', {...fields,orderId:''}, 'AUTO', '{}'))
})
test('authoritative cancellation wins and scoped reports remain available', () => {
  assert.equal(displayStatus('CANCELLED', 'RUNNING'), 'CANCELLED')
  assert.equal(reportEntries({reports:{MQ:{status:'PARTIAL'}}}, 'AUTO')[0][0], 'MQ')
})

const eventType = 'seckill.entitlement.requested'
const deadEvent = {
  classification: 'PUBLISH_EXHAUSTED',
  data: { event_id: 'event-1', event_type: eventType, aggregate_id: 'order-1', status: 'DEAD', attempts: 8, consumed_at: null },
}
function combined(message = deadEvent, changeOrder = {}) {
  return { reports: {
    ORDER: {status: 'SUCCEEDED', evidence: [{
      classification: 'POSSIBLE_DELIVERY',
      reason: 'Entitlement is absent after the delivery grace period.',
      data: {kind: 'seckill', order_id: 'order-1', complete: true, order: [{status: 'PAID', amount_fen: 100, currency: 'CNY'}],
        outbox: [{event_id: 'event-1', event_type: eventType}], ...changeOrder},
    }]},
    MQ: {status: 'PARTIAL', evidence: [message], suggestions: [
      { action: 'OUTBOX_REPLAY', eventId: 'event-1', previewFingerprint: 'a'.repeat(64) },
    ], metrics: {queue_telemetry: {items: [{available: false, queues: [
      {queue: 'livestream.m2', available: true, ready_messages: 0, consumers: 2},
      {queue: 'livestream.m2.failed', available: false},
    ]}]}}},
  } }
}

test('linked order and MQ evidence show a concrete diagnosis, separate approval, and verification', () => {
  const {overview, reports} = diagnosticReport(combined(), 'AUTO')
  assert.equal(overview.headline, '已付款，权益交付卡在消息发布')
  assert.deepEqual(overview.facts.at(-1), {label: '发布尝试', value: '8 次'})
  assert.match(overview.nextStep, /另一名管理员审批/)
  assert.match(overview.verification, /权益已生成/)
  assert.deepEqual(reports[1].queues, [
    {name: '业务队列', ready: '0', consumers: '2'},
    {name: '失败队列', ready: '不可用', consumers: '不可用'},
  ])
  assert.equal(reports[1].suggestions[0].eventId, 'event-1')
  assert.equal(reports[1].raw.evidence[0].data.status, 'DEAD')
})

test('cross-domain summaries do not link a different event, a conflicting order or incomplete evidence', () => {
  for (const input of [
    combined({...deadEvent, data: {...deadEvent.data, event_id: 'other-event'}}),
    combined({...deadEvent, data: {...deadEvent.data, aggregate_id: 'other-order'}}),
    combined(deadEvent, {complete: false}),
  ]) {
    const {overview} = diagnosticReport(input, 'AUTO')
    assert.match(overview.description, /因果关系仍需核实/)
    assert.equal(overview.nextStep, undefined)
    assert.equal(overview.verification, undefined)
  }
})

test('only an existing valid replay candidate makes a replay step available', () => {
  const input = combined()
  input.reports.MQ.suggestions[0].previewFingerprint = ''
  const {overview, reports} = diagnosticReport(input, 'AUTO')
  assert.equal(overview.headline, '已付款，权益交付卡在消息发布')
  assert.doesNotMatch(overview.nextStep, /申请/)
  assert.equal(overview.verification, undefined)
  assert.deepEqual(reports[1].suggestions, [])
})

test('business reports show localized amounts, distinguish zero and missing, and expose ranking', () => {
  const metrics = {gift_net_coins: 0, recharge_paid_fen: null, seckill_paid_gmv_fen: 990}
  const {reports: [report]} = diagnosticReport({status: 'PARTIAL', metrics,
    evidence: [{from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z', missingPaidEvents: {recharge: 1, seckillCny: 0}}],
    series: [{from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z', metrics}],
    rankings: {hosts_by_net_income_coins: [{host_id: 'host-1', net_coins: 600}]},
  }, 'BIZ')
  const facts = Object.fromEntries(report.facts.map(row => [row.label, row.value]))
  assert.equal(report.status, '证据有限')
  assert.equal(facts['充值实付'], '不可用')
  assert.equal(facts['礼物净额'], '0 金币')
  assert.equal(facts['秒杀支付成交额'], '990 分')
  assert.deepEqual(report.rankings, [{host: 'host-1', income: '600 金币'}])
  assert.deepEqual(report.daily[0].values, ['0 金币', '不可用', '不可用', '990 分'])
})

test('AUTO follows the latest recorded route and reports node scope, aggregate cap and readiness', () => {
  const result = {status:'PARTIAL', evidence:[{scope:'local_process',readiness:{status:'UP'}}],
    metrics:{socket:{activeConnections:0}, database_backlog:{outbox_dead:{count:1000,capped:true}}}}
  const events = [{kind:'ROUTED',details:{domain:'MQ'}}, {kind:'ROUTED',details:{domain:'SYS'}}]
  const {reports:[report]} = diagnosticReport(result, 'AUTO', events)
  assert.equal(report.name, '系统诊断')
  assert.match(report.headline, /当前节点/)
  assert.deepEqual(report.facts.slice(-2), [{label:'当前连接数',value:'0'},{label:'发布重试耗尽',value:'超过 1,000'}])
  assert.match(report.limitations[0], /只覆盖当前节点/)
  assert.equal(taskStatusLabel('SUCCEEDED'), '分析完成')
  assert.deepEqual(diagnosticReport({}, 'AUTO').reports, [])
})


test('model assistance and fallback remain distinct from the base diagnosis', () => {
  const input = {...combined(), modelAssist: {status:'DEGRADED',reason:'TIMEOUT',calls:1}}
  assert.equal(modelAssistReport(input).note, '模型在时限内未返回。')
  assert.equal(diagnosticReport(input, 'AUTO').overview.headline, '已付款，权益交付卡在消息发布')
  const enhanced = modelAssistReport({modelAssist: {
    status:'ENHANCED', title:'发布重试耗尽', evidence:['发布尝试次数 8', null],
    nextStep:'核对业务记录。', followUp:{title:'已有消费记录',evidence:'消费确认 有记录'},
  }})
  assert.deepEqual(enhanced.evidence, ['发布尝试次数 8'])
  assert.equal(enhanced.followUp.title, '已有消费记录')
  assert.equal(modelAssistReport(combined()), undefined)
})
test('dispatch timeline coalesces start and finish and preserves partial and failed counts', () => {
  const start = {id:1, kind:'TOOL_STARTED', details:{attemptId:'a',tool:'get_order_diagnostics',phase:'BASELINE'}}
  const stop = {id:2, kind:'TOOL_FINISHED', details:{...start.details,outcome:'FAILED',httpStatus:503,elapsedMs:50}}
  const follow = {id:3, kind:'TOOL_STARTED', details:{...start.details,attemptId:'b',phase:'FOLLOW_UP'}}
  assert.deepEqual(mergeTrace([start,stop],[stop,follow]).map(entry => entry.id), [1,2,3])
  const timeline = dispatchTimeline([start,stop,follow], true)
  assert.deepEqual(timeline.map(step => step.outcome), ['未记录结果','失败'])
  assert.match(timeline[1].info, /HTTP 503/)
  const counts = executionCounts({tool_calls:120,tool_failed:12,tool_partial:3,follow_up_calls:1})
  assert.deepEqual([counts.tools,counts.failures,counts.partial,counts.followUps], [120,12,3,1])
})

test('order conversations start from one explicit target and inherit effective AUTO order scopes', () => {
  const target = {orderKind: 'recharge', orderId: 'recharge-1'}
  const filters = {kind: 'recharge', orderId: 'recharge-1'}
  assert.deepEqual(orderConversationTarget('ORDER', filters), target)
  assert.deepEqual(orderConversationTarget('AUTO', filters), target)
  assert.deepEqual(orderConversationTarget('AUTO', {domains: [
    {domain: 'MQ', filters: {eventId: 'evt'}},
    {domain: 'ORDER', filters},
  ]}), target)
  assert.equal(orderConversationTarget('MQ', filters), undefined)
  assert.equal(orderConversationTarget('ORDER', {kind: 'recharge', orderIds: ['one', 'two']}), undefined)
  assert.equal(orderConversationTarget('ORDER', {kind: 'recharge', orderId: 'invalid id'}), undefined)
  assert.equal(orderConversationTarget('AUTO', {domains: [{domain: 'ORDER', filters}, {domain: 'ORDER', filters}]}), undefined)
})

test('conversation history merges overlapping pages in chronological order', () => {
  const turn = (turnNumber, prompt = 'first') => ({turnNumber, taskId: 't' + turnNumber, prompt, createdAt: ''})
  assert.deepEqual(mergeConversationTurns([turn(3), turn(4)], [turn(2), turn(3, 'updated')]),
    [turn(2), turn(3, 'updated'), turn(4)])
})

test('order evidence shows the snapshot of entitlement generation and recharge credit', () => {
  function facts(data) {
    const {reports} = diagnosticReport({status: 'SUCCEEDED', evidence: [{classification: 'NORMAL', data}]}, 'ORDER')
    return Object.fromEntries(reports[0].observations[0].facts.map(entry => [entry.label, entry.value]))
  }
  const seckill = {kind: 'seckill', complete: true, order: [{id: 'sec-1'}], entitlement: []}
  const recharge = {kind: 'recharge', complete: true, order: [{id: 'rech-1', credited_coins: 26}], ledger: []}
  assert.equal(facts(seckill)['权益记录'], '本次未查到')
  assert.equal(facts({...seckill, entitlement: [{created_at: '2026-12-02T00:00:00Z'}]})['权益记录'], '已生成')
  assert.equal(facts({...seckill, complete: false})['权益记录'], '证据不足')
  assert.equal(facts({...seckill, order: []})['权益记录'], '证据不足')
  assert.equal(facts({kind: 'seckill', complete: true, order: seckill.order})['权益记录'], '证据不足')
  assert.equal(facts(recharge)['实际入账'], '本次未查到')
  const ledger = [{entry_type: 'RECHARGE', delta_coins: 17}, {entry_type: 'RECHARGE', delta_coins: 9}]
  assert.equal(facts({...recharge, ledger})['实际入账'], '26 金币')
  assert.equal(facts({...recharge, ledger, complete: false})['实际入账'], '证据不足')
  assert.equal(facts({...recharge, ledger, order: []})['实际入账'], '证据不足')
})

