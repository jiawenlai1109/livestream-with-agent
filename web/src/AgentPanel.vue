<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { api } from './controller'
import AgentConversation from './AgentConversation.vue'
import AgentExecution from './AgentExecution.vue'
import { mergeTrace, traceId } from './agentExecution'
import { agentInput, buildPreset, displayStatus, type Preset } from './agent'
import { dailyLabels, diagnosticReport, modelAssistReport, taskStatusLabel } from './agentReport'
const props = defineProps<{userId: string; administrator: boolean}>()

type Task = { taskId: string; domain: string; prompt: string; status: string; version: number; filters?: Record<string, unknown>; runtime?: { available: boolean; task?: { status: string; result?: Record<string, unknown>; execution?: Record<string, unknown> } } }
type Action = {actionId: string; taskId: string; eventId: string; previewFingerprint: string; reason: string; status: string; version: number; applicantId: string; approverId: string | null; expiresAt: string; receipt: {result: string} | null; verification: string}
const tasks = ref<Task[]>([]), selected = ref<Task | null>(null)
const focusedTaskId = ref<string>()
const events = ref<unknown[]>([]), notice = ref(''), busy = ref(false), opened = ref(false)
const eventAvailable = ref(false), eventHasMore = ref(false), eventLoading = ref(false)
const preset = ref<Preset>('sys'), domain = ref('AUTO'), prompt = ref(''), filters = ref('{}'), amendment = ref('{}'), amendmentDomain = ref('AUTO')
const fields = reactive({from: '', to: '', orderKind: 'gift', orderId: '', eventId: '', mqKind: 'PUBLISH'})
const actions = ref<Action[]>([]), actionNotice = ref(''), actionReason = ref(''), decisionReason = ref('')
const effectiveStatus = computed(() => selected.value ? displayStatus(selected.value.status, selected.value.runtime?.task?.status) : '')
const terminal = computed(() => ['CANCELLED', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'NEEDS_MANUAL'].includes(effectiveStatus.value))
const taskResult = computed(() =>
  terminal.value && effectiveStatus.value !== 'CANCELLED' ? selected.value?.runtime?.task?.result : undefined,
)
const modelAssist = computed(() => modelAssistReport(taskResult.value))
const diagnosis = computed(() => diagnosticReport(
  taskResult.value,
  selected.value?.domain || 'AUTO', events.value,
))
const usesOrder = computed(() => ['order', 'order_mq'].includes(preset.value))
const usesMq = computed(() => ['mq', 'order_mq', 'sys_mq'].includes(preset.value))
let generation = 0, timer: ReturnType<typeof setTimeout> | undefined, polls = 0
let createAttempt: {signature: string; key: string} | undefined
let pendingControl: {taskId: string; after: number} | undefined
function stopPolling() { if (timer) clearTimeout(timer); timer = undefined }
function toggle(event: Event) {
  opened.value = (event.target as HTMLDetailsElement).open
  stopPolling()
  if (opened.value) { void list(); if (selected.value) { polls = 0; void detail(selected.value.taskId) } }
  else generation++
}
async function list() {
  try { tasks.value = (await api<{items: Task[]}>('/ops/agent/tasks')).items }
  catch (e) { notice.value = (e as Error).message }
}
async function detail(id: string, polling = false) {
  if (polling && focusedTaskId.value !== id) return
  stopPolling()
  if (!polling) {
    polls = 0
    focusedTaskId.value = id
  }
  const request = ++generation
  const sameTask = selected.value?.taskId === id
  const after = sameTask ? traceId(events.value.at(-1)) : 0
  try {
    const [task, data] = await Promise.all([
      api<Task>(`/ops/agent/tasks/${encodeURIComponent(id)}`),
      api<{available: boolean; items: unknown[]}>(`/ops/agent/tasks/${encodeURIComponent(id)}/events?after=${after}&limit=100`).catch(() => ({available: false, items: []})),
    ])
    if (request !== generation || !opened.value) return
    selected.value = task
    events.value = mergeTrace(sameTask ? events.value : [], data.items)
    eventAvailable.value = data.available || (sameTask && events.value.length > 0)
    if (data.available || !sameTask) eventHasMore.value = data.available && data.items.length === 100
    notice.value = data.available ? '' : '运行轨迹暂不可用。'
    if (pendingControl?.taskId === id && data.items.some(e => traceId(e) > pendingControl!.after && e && typeof e === 'object' && 'kind' in e && e.kind === 'ROUTED')) pendingControl = undefined
    if (opened.value && (pendingControl?.taskId === id || ['QUEUED', 'RUNNING', 'RETRY_WAIT'].includes(displayStatus(task.status, task.runtime?.task?.status))) && polls < 60) {
      polls++; timer = setTimeout(() => void detail(id, true), 5000)
    }
  } catch (e) {
    if (request === generation) {
      focusedTaskId.value = selected.value?.taskId
      notice.value = (e as Error).message
    }
  }
}
function openFollowUp(taskId: string) {
  void list()
  void detail(taskId)
}
async function loadMoreEvents() {
  const id = selected.value?.taskId
  if (!id || eventLoading.value) return
  const after = traceId(events.value.at(-1))
  eventLoading.value = true
  try {
    const data = await api<{ available: boolean; items: unknown[] }>(
      `/ops/agent/tasks/${encodeURIComponent(id)}/events?after=${after}&limit=100`,
    )
    if (!opened.value || selected.value?.taskId !== id) return
    if (data.available) {
      events.value = mergeTrace(events.value, data.items)
      eventHasMore.value = data.items.length === 100
    } else notice.value = '更多运行记录暂不可用。'
  } catch {
    if (selected.value?.taskId === id) notice.value = '更多运行记录暂不可用。'
  } finally { eventLoading.value = false }
}
async function create() {
  busy.value = true; stopPolling(); const request = ++generation
  try {
    const spec = buildPreset(preset.value, fields, domain.value, filters.value)
    const signature = JSON.stringify({prompt: prompt.value, ...spec})
    if (!createAttempt || createAttempt.signature !== signature) createAttempt = {signature, key: crypto.randomUUID()}
    const task = await api<Task>('/ops/agent/tasks', 'POST', {clientRequestId: createAttempt.key, prompt: prompt.value, ...spec})
    createAttempt = undefined
    await list(); if (request === generation && opened.value) await detail(task.taskId)
  } catch (e) { notice.value = (e as Error).message } finally { busy.value = false }
}
async function control(action: 'input' | 'cancel' | 'reauthorize') {
  const task = selected.value
  if (!task || (terminal.value && !(action === 'reauthorize' && effectiveStatus.value === 'NEEDS_MANUAL'))) return
  busy.value = true; stopPolling(); generation++
  try {
    const body = action === 'input' ? agentInput(task.version, task.domain, amendmentDomain.value, amendment.value) : {expectedVersion: task.version}
    await api(`/ops/agent/tasks/${encodeURIComponent(task.taskId)}/${action}`, 'POST', body)
    if (action !== 'cancel') pendingControl = {taskId:task.taskId,after:Math.max(0,...events.value.map(traceId))}
    await list(); if (selected.value?.taskId === task.taskId && focusedTaskId.value === task.taskId) await detail(task.taskId)
  } catch (e) { notice.value = (e as Error).message } finally { busy.value = false }
}
async function listActions() {
  try { actions.value = (await api<{items: Action[]}>('/ops/agent/actions')).items; actionNotice.value = '' }
  catch { actionNotice.value = '动作审批功能未启用或暂不可用。' }
}
async function applySuggestion(item: unknown) {
  if (!selected.value || !item || typeof item !== 'object') return
  const s = item as Record<string, unknown>
  if (s.action !== 'OUTBOX_REPLAY' || typeof s.eventId !== 'string' || typeof s.previewFingerprint !== 'string' || !actionReason.value.trim()) { actionNotice.value = '请填写申请理由，并选择有效的重放候选。'; return }
  try {
    const draft = await api<Action>('/ops/agent/actions', 'POST', {taskId: selected.value.taskId, eventId: s.eventId, previewFingerprint: s.previewFingerprint})
    const result = await api<Action>(`/ops/agent/actions/${encodeURIComponent(draft.actionId)}/submit`, 'POST', {expectedVersion: draft.version, content: actionReason.value.trim()})
    await listActions(); actionNotice.value = result.status === 'PENDING_REVIEW' ? '申请已提交，等待另一名管理员独立审核。' : `当前状态：${result.status}`
  } catch (e) { actionNotice.value = (e as Error).message }
}
async function actionDecision(action: Action, decision: 'APPROVE' | 'REJECT' | 'REVOKE') {
  if (decision !== 'REVOKE' && !decisionReason.value.trim()) { actionNotice.value = '请填写审核理由。'; return }
  try { await api(`/ops/agent/actions/${encodeURIComponent(action.actionId)}/${decision === 'REVOKE' ? 'revoke' : 'decision'}`, 'POST', decision === 'REVOKE' ? {} : {decision, expectedVersion: action.version, reason: decisionReason.value.trim()}); await listActions() }
  catch (e) { actionNotice.value = (e as Error).message }
}
onBeforeUnmount(() => { generation++; stopPolling() })
</script>

<template>
  <details class="panel agent-panel" @toggle="toggle">
    <summary>Agent 分析工作台</summary>
    <p>选择一个分析场景并填写查询条件。</p>
    <form @submit.prevent="create">
      <label>问题 <input v-model="prompt" required maxlength="4000" /></label>
      <label>分析场景 <select v-model="preset"><option value="sys">系统快照</option><option value="biz">业务指标</option><option value="order">订单诊断</option><option value="mq">消息诊断</option><option value="order_mq">订单与消息</option><option value="sys_mq">系统与消息</option><option value="advanced">高级 JSON</option></select></label>
      <template v-if="preset === 'biz'"><label>起始 UTC 时间 <input v-model="fields.from" placeholder="2026-01-01T00:00:00Z" required /></label><label>结束 UTC 时间 <input v-model="fields.to" placeholder="2026-01-02T00:00:00Z" required /></label></template>
      <template v-if="usesOrder"><label>订单类型 <select v-model="fields.orderKind"><option value="gift">礼物</option><option value="recharge">充值</option><option value="seckill">秒杀</option></select></label><label>订单 ID <input v-model="fields.orderId" required /></label></template>
      <template v-if="usesMq"><label>事件 ID（可选，填写后按事件查询） <input v-model="fields.eventId" /></label><label>未填写事件 ID 时的消息类型 <select v-model="fields.mqKind"><option value="PUBLISH">投递</option><option value="CONSUMER">消费</option></select></label></template>
      <template v-if="preset === 'advanced'"><label>领域 <select v-model="domain"><option>AUTO</option><option>BIZ</option><option>ORDER</option><option>SYS</option><option>MQ</option></select></label><label>过滤条件（JSON） <textarea v-model="filters" rows="4" /></label><p>跨领域示例：{"domains":[{"domain":"SYS","filters":{}},{"domain":"MQ","filters":{"kind":"PUBLISH"}}]}</p></template>
      <button :disabled="busy">创建任务</button>
    </form>
    <p v-if="notice" role="alert">{{ notice }}</p>
    <button class="secondary" @click="list">刷新列表</button>
    <ul><li v-for="task in tasks" :key="task.taskId"><button class="secondary" @click="detail(task.taskId)">{{ task.prompt }}<template v-if="selected?.taskId === task.taskId"> · {{ taskStatusLabel(effectiveStatus) }}</template></button></li></ul>
    <section v-if="selected" class="agent-result">
      <header class="agent-result__header">
        <div>
          <h3>任务详情</h3>
          <p class="agent-result__question">{{ selected.prompt }}</p>
        </div>
        <span class="agent-status" :data-status="effectiveStatus">{{ taskStatusLabel(effectiveStatus) }}</span>
      </header>
      <AgentConversation
        :task-id="selected.taskId" :domain="selected.domain" :filters="selected.filters"
        :active="opened && focusedTaskId === selected.taskId" @select="detail" @follow-up="openFollowUp"
      />
      <p v-if="!selected.runtime?.available">运行时暂不可用，请稍后刷新。</p>
      <div v-if="effectiveStatus === 'WAITING_INPUT'" class="agent-input">
        <p>请补充查询所需的领域或过滤条件，任务会从新条件继续。</p>
        <label v-if="selected.domain === 'AUTO'">补充领域 <select v-model="amendmentDomain"><option>AUTO</option><option value="BIZ">经营分析</option><option value="ORDER">订单诊断</option><option value="SYS">系统诊断</option><option value="MQ">消息诊断</option></select></label>
        <label>补充过滤条件（JSON） <textarea v-model="amendment" rows="3" /></label>
        <button :disabled="busy" @click="control('input')">提交补充条件</button>
      </div>

      <article v-if="diagnosis.overview" class="agent-overview">
        <h4>{{ diagnosis.overview.headline }}</h4>
        <p>{{ diagnosis.overview.description }}</p>
        <dl class="agent-facts">
          <div v-for="entry in diagnosis.overview.facts" :key="entry.label"><dt>{{ entry.label }}</dt><dd>{{ entry.value }}</dd></div>
        </dl>
        <p v-if="diagnosis.overview.nextStep"><strong>下一步</strong> {{ diagnosis.overview.nextStep }}</p>
        <p v-if="diagnosis.overview.verification"><strong>如何确认完成</strong> {{ diagnosis.overview.verification }}</p>
      </article>

      <article v-if="modelAssist" class="agent-model">
        <h4>模型辅助研判</h4>
        <p><strong>{{ modelAssist.title }}</strong></p>
        <ul v-if="modelAssist.evidence.length">
          <li v-for="(item, i) in modelAssist.evidence" :key="i">{{ item }}</li>
        </ul>
        <p v-if="modelAssist.followUp"><strong>补查 · {{ modelAssist.followUp.title }}</strong> {{ modelAssist.followUp.evidence }}</p>
        <p v-if="modelAssist.nextStep"><strong>排查建议</strong> {{ modelAssist.nextStep }}</p>
        <p v-if="modelAssist.note">{{ modelAssist.note }}</p>
      </article>

      <article v-for="report in diagnosis.reports" :key="report.domain" class="agent-report" :data-agent-domain="report.domain">
        <header class="agent-report__header">
          <h4>{{ report.name }}</h4>
          <span>{{ report.status }}</span>
        </header>
        <p class="agent-report__headline">{{ report.headline }}</p>
        <dl v-if="report.facts.length" class="agent-facts">
          <div v-for="entry in report.facts" :key="entry.label"><dt>{{ entry.label }}</dt><dd>{{ entry.value }}</dd></div>
        </dl>
        <div v-for="(entry, i) in report.observations.slice(0, 4)" :key="i" class="agent-observation">
          <strong v-if="report.observations.length > 1">{{ entry.title }}</strong>
          <p>{{ entry.description }}</p>
          <dl v-if="entry.facts.length" class="agent-facts">
            <div v-for="item in entry.facts" :key="item.label"><dt>{{ item.label }}</dt><dd>{{ item.value }}</dd></div>
          </dl>
        </div>
        <details v-if="report.observations.length > 4" class="agent-disclosure">
          <summary>其余 {{ report.observations.length - 4 }} 条记录</summary>
          <div v-for="(entry, i) in report.observations.slice(4)" :key="i" class="agent-observation">
            <strong>{{ entry.title }}</strong>
            <p>{{ entry.description }}</p>
            <dl v-if="entry.facts.length" class="agent-facts">
              <div v-for="item in entry.facts" :key="item.label"><dt>{{ item.label }}</dt><dd>{{ item.value }}</dd></div>
            </dl>
          </div>
        </details>
        <div v-if="report.queues?.length" class="agent-table-wrap">
          <table><caption>队列快照</caption><thead><tr><th scope="col">队列</th><th scope="col">待处理</th><th scope="col">消费者</th></tr></thead>
            <tbody><tr v-for="queue in report.queues" :key="queue.name"><th scope="row">{{ queue.name }}</th><td>{{ queue.ready }}</td><td>{{ queue.consumers }}</td></tr></tbody>
          </table>
        </div>
        <details v-if="report.daily?.length" class="agent-disclosure">
          <summary>按日明细（UTC）</summary>
          <div class="agent-table-wrap">
            <table><thead><tr><th scope="col">统计区间</th><th v-for="label in dailyLabels" :key="label" scope="col">{{ label }}</th></tr></thead>
              <tbody><tr v-for="day in report.daily" :key="day.period"><th scope="row">{{ day.period }}</th><td v-for="(value, i) in day.values" :key="i">{{ value }}</td></tr></tbody>
            </table>
          </div>
        </details>
        <details v-if="report.rankings?.length" class="agent-disclosure">
          <summary>主播净收入排行</summary>
          <div class="agent-table-wrap">
            <table><thead><tr><th scope="col">主播 ID</th><th scope="col">净收入</th></tr></thead>
              <tbody><tr v-for="entry in report.rankings" :key="entry.host"><th scope="row">{{ entry.host }}</th><td>{{ entry.income }}</td></tr></tbody>
            </table>
          </div>
        </details>
        <ul v-if="report.limitations.length" class="agent-limitations">
          <li v-for="limitation in report.limitations" :key="limitation">{{ limitation }}</li>
        </ul>
        <p v-if="report.nextStep && !(diagnosis.overview?.nextStep && ['ORDER', 'MQ'].includes(report.domain))"><strong>下一步</strong> {{ report.nextStep }}</p>
        <p v-if="report.verification && !diagnosis.overview?.verification"><strong>如何确认完成</strong> {{ report.verification }}</p>
        <div v-if="report.suggestions?.length" class="agent-candidate">
          <label>申请理由 <input v-model="actionReason" maxlength="150" /></label>
          <div v-for="candidate in report.suggestions" :key="candidate.eventId" class="agent-candidate__row">
            <span>事件 {{ candidate.eventId }}</span>
            <button @click="applySuggestion(candidate)">提交重放申请</button>
          </div>
          <p v-if="actionNotice" role="status">{{ actionNotice }}</p>
        </div>
        <details class="agent-disclosure"><summary>原始诊断证据</summary><pre>{{ JSON.stringify(report.raw, null, 2) }}</pre></details>
      </article>
      <p v-if="!diagnosis.reports.length && terminal">暂无分析报告。</p>

      <AgentExecution :key="selected.taskId" :summary="selected.runtime?.task?.execution"
        :events="events" :terminal="terminal" :available="eventAvailable"
        :more="eventHasMore" :loading="eventLoading" @more="loadMoreEvents" />

      <footer class="agent-result__footer">
        <div class="actions">
          <button class="secondary" :disabled="busy" @click="detail(selected.taskId)">刷新详情</button>
          <button class="secondary" :disabled="busy || (terminal && effectiveStatus !== 'NEEDS_MANUAL')" @click="control('reauthorize')">重新授权</button>
          <button class="secondary" :disabled="busy || terminal" @click="control('cancel')">取消任务</button>
        </div>
        <details class="agent-disclosure">
          <summary>任务信息与运行轨迹</summary>
          <p>任务 {{ selected.taskId }} · 版本 {{ selected.version }}</p>
          <pre>{{ JSON.stringify(events, null, 2) }}</pre>
        </details>
      </footer>
    </section>

    <section><h3>动作申请与独立审核</h3><button class="secondary" @click="listActions">刷新申请</button><label v-if="props.administrator">审核理由 <input v-model="decisionReason" maxlength="150" /></label><p v-if="actionNotice" role="status">{{ actionNotice }}</p><article v-for="action in actions" :key="action.actionId"><p>事件 {{ action.eventId }} · {{ action.status }} · 截止 {{ action.expiresAt }}</p><p>申请人 {{ action.applicantId }} · 审批人 {{ action.approverId || '尚无' }} · 理由 {{ action.reason }}</p><p>预览指纹 {{ action.previewFingerprint }}</p><p>回执 {{ action.receipt?.result || '尚无' }} · 业务效果 {{ action.verification === 'VERIFIED' ? '已验证' : '尚未验证' }}</p><template v-if="props.administrator && props.userId !== action.applicantId && action.status === 'PENDING_REVIEW'"><button @click="actionDecision(action, 'APPROVE')">批准</button><button @click="actionDecision(action, 'REJECT')">拒绝</button></template><button v-if="props.userId === action.applicantId && ['DRAFT','PENDING_REVIEW','APPROVED'].includes(action.status)" @click="actionDecision(action, 'REVOKE')">撤回申请</button></article></section>
  </details>
</template>
<style scoped>
.agent-panel pre { white-space: pre-wrap; overflow-wrap: anywhere; font-size: .85rem; }
.agent-result { display: grid; min-width: 0; gap: .9rem; margin-top: 1.25rem; }
.agent-result__header, .agent-report__header, .agent-candidate__row {
  display: flex; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; gap: .5rem 1rem;
}
.agent-result__header h3, .agent-report__header h4, .agent-overview h4 { margin: 0; }
.agent-result__question { margin: .3rem 0 0; overflow-wrap: anywhere; color: #52625a; }
.agent-status { padding: .25rem .6rem; border-radius: 6px; background: #edf2ed; color: #29493c; font-size: .85rem; }
.agent-status[data-status="PARTIAL"], .agent-status[data-status="WAITING_INPUT"], .agent-status[data-status="NEEDS_MANUAL"] {
  background: #fbefdb; color: #754809;
}
.agent-status[data-status="FAILED"] { background: #f8e8e5; color: #842e25; }
.agent-report, .agent-overview { padding: 1rem; border-radius: 10px; border: 1px solid #dce4da; background: #fff; min-width: 0; }
.agent-overview { background: #f0f6ec; border-color: #c6d9c2; }
.agent-model { border: 1px solid #dce4da; padding: .85rem 1rem; border-radius: 10px; background: #f9fbf8; }
.agent-model h4, .agent-model p { margin: 0 0 .45rem; }
.agent-model ul { padding-left: 1.25rem; margin: .45rem 0; }
.agent-overview h4 { font-size: 1.15rem; }
.agent-report__header span { font-size: .8rem; color: #52625a; }
.agent-report__headline { margin: .5rem 0; font-size: 1.05rem; font-weight: 650; }
.agent-facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 9.5rem), 1fr)); gap: .5rem; margin: .7rem 0; }
.agent-facts > div { padding: .5rem .65rem; border-radius: 6px; background: #f6f8f4; }
.agent-facts dt { font-size: .8rem; color: #52625a; }
.agent-facts dd { margin: .2rem 0 0; font-weight: 600; overflow-wrap: anywhere; }
.agent-observation + .agent-observation { border-top: 1px solid #e1e7df; margin-top: .65rem; padding-top: .65rem; }
.agent-observation p { margin: .35rem 0; }
.agent-limitations { padding-left: 1.25rem; color: #52625a; font-size: .85rem; }
.agent-limitations li + li { margin-top: .3rem; }
.agent-disclosure { margin: .65rem 0 0; }
.agent-disclosure > summary { cursor: pointer; color: #385447; font-size: .88rem; }
.agent-table-wrap { overflow-x: auto; }
.agent-report table { border-collapse: collapse; width: 100%; font-size: .9rem; }
.agent-report caption { text-align: left; font-weight: 650; margin: .4rem 0; }
.agent-report td, .agent-report th { padding: .45rem; text-align: left; border-bottom: 1px solid #e1e7df; }
.agent-candidate { margin-top: .75rem; padding: .65rem; background: #f4f7f1; border-radius: 6px; }
.agent-candidate__row { align-items: center; margin-top: .35rem; font-size: .9rem; overflow-wrap: anywhere; }
</style>

