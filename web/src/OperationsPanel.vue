<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { api, ApiError } from './controller'

defineProps<{ administrator: boolean }>()

type Row = Record<string, string | number | null>
const categories = {
  dead: '死信', outbox: '待投递消息', compensation: '补偿任务',
  issues: '对账差异', refunds: '打赏退款', 'payment-review': '支付复核', audit: '操作审计',
}
const alertLabels: Record<string, string> = {
  deadConsumers: '消费死信', deadPublishers: '投递失败', manualCompensations: '待人工补偿',
  openDifferences: '待处理差异', paymentReviews: '待人工支付复核',
}
const labels: Record<string, string> = {
  id: '编号', status: '状态', event_id: '事件 ID', event_type: '事件类型', aggregate_id: '业务 ID',
  attempts: '尝试次数', last_error: '最近错误', order_id: '订单 ID', subject_id: '关联 ID',
  issue_type: '差异类型', expected_value: '预期', actual_value: '实际', assignee_id: '负责人',
  audit_action: '动作', actor_id: '操作者', target_id: '目标', reason: '理由', result: '结果',
  amount_coins: '退款币数', total_coins: '订单币数', payable_fen: '应付（分）', amount_fen: '金额（分）',
  original_ledger_id: '原扣款流水', reversal_ledger_id: '反向流水', created_at: '创建时间',
}
const category = ref<keyof typeof categories>('dead')
const opened = ref(false)
const alerts = ref<Record<string, number>>({})
const rows = ref<Row[]>([])
const offset = ref(0)
const reason = ref('')
const giftId = ref('')
const orderId = ref('')
const orderKind = ref('gift')
const order = ref<Row | null>(null)
const reading = ref(false)
const saving = ref(false)
const notice = ref('')
let revision = 0

async function refresh() {
  const version = ++revision
  reading.value = true
  try {
    const [summary, list] = await Promise.all([
      api<Record<string, number>>('/ops/alerts'),
      api<{ items: Row[] }>(`/ops/reliability/${category.value}?offset=${offset.value}`),
    ])
    if (version !== revision) return
    alerts.value = summary
    rows.value = list.items
  } catch (error) {
    if (version === revision) notice.value = errorText(error)
  } finally {
    if (version === revision) reading.value = false
  }
}

function errorText(error: unknown) {
  return error instanceof ApiError ? `操作未完成（${error.code}）` : '暂时无法连接服务'
}

function toggle(event: Event) {
  opened.value = (event.currentTarget as HTMLDetailsElement).open
  if (opened.value) void refresh()
}

function page(delta: number) {
  offset.value += delta
  void refresh()
}

async function act(path: string) {
  if (!reason.value.trim() || saving.value) return
  saving.value = true
  try {
    const result = await api<Row>(path, 'POST', { reason: reason.value.trim() })
    const feedback = result.result ?? result.status
    notice.value = feedback ? `已处理（${feedback}）` : '已完成对账'
    await refresh()
  } catch (error) {
    notice.value = errorText(error)
  } finally {
    saving.value = false
  }
}

async function lookup() {
  order.value = null
  if (!orderId.value.trim()) return
  try {
    order.value = await api<Row>(`/ops/orders/${orderKind.value}/${encodeURIComponent(orderId.value.trim())}`)
    notice.value = ''
  } catch (error) {
    notice.value = errorText(error)
  }
}

watch(category, () => {
  offset.value = 0
  rows.value = []
  if (opened.value) void refresh()
})
onBeforeUnmount(() => { revision++ })
const id = (value: Row[string]) => encodeURIComponent(String(value))
</script>

<template>
  <details class="panel reliability" @toggle="toggle">
    <summary>可靠性与运营</summary>
    <div v-if="opened" class="reliability-body">
      <ul class="reliability-alerts" aria-label="运营告警">
        <li v-for="(count, name) in alerts" :key="name">{{ alertLabels[name] }} {{ count }}</li>
      </ul>
      <label>操作理由 <input v-model="reason" maxlength="200" required /></label>
      <div class="actions">
        <button class="secondary" :disabled="saving || !reason.trim()" @click="act('/ops/reconciliation/run')">运行对账</button>
        <button class="secondary" :disabled="reading" @click="refresh">刷新</button>
      </div>
      <form class="reliability-form" @submit.prevent="lookup">
        <label>订单类型 <select v-model="orderKind"><option value="gift">打赏</option><option value="recharge">充值</option><option value="seckill">秒杀</option></select></label>
        <label>订单 ID <input v-model="orderId" maxlength="36" required /></label>
        <button class="secondary">查询订单</button>
      </form>
      <dl v-if="order" class="reliability-fields">
        <template v-for="(value, key) in order" :key="key"><dt>{{ labels[key] || key }}</dt><dd>{{ value ?? '—' }}</dd></template>
      </dl>
      <form class="reliability-form" @submit.prevent="act(`/ops/gift-refunds/${id(giftId.trim())}/request`)">
        <label>打赏单 ID <input v-model="giftId" maxlength="36" required /></label>
        <button class="secondary" :disabled="saving || !reason.trim()">申请整笔退款</button>
      </form>
      <p v-if="notice" role="status">{{ notice }}</p>
      <label>运营记录 <select v-model="category"><option v-for="(text, key) in categories" :key="key" :value="key">{{ text }}</option></select></label>
      <p v-if="reading">读取中…</p>
      <p v-else-if="!rows.length">没有记录</p>
      <article v-for="row in rows" :key="String(row.id || row.event_id || row.order_id)" class="sale-card">
        <dl class="reliability-fields">
          <template v-for="(value, key) in row" :key="key"><dt>{{ labels[key] || key }}</dt><dd>{{ value ?? '—' }}</dd></template>
        </dl>
        <div class="actions">
          <button v-if="(category === 'dead' && row.status === 'DEAD') || (category === 'compensation' && row.status === 'MANUAL')"
            class="secondary" :disabled="saving || !reason.trim()" @click="act(`/ops/outbox/${id(row.event_id)}/replay`)">重放原事件</button>
          <button v-if="category === 'issues' && row.status === 'OPEN'" class="secondary" :disabled="saving || !reason.trim()"
            @click="act(`/ops/reconciliation/${id(row.id)}/claim`)">认领差异</button>
          <button v-if="category === 'refunds' && row.status === 'REQUESTED' && administrator" class="secondary" :disabled="saving || !reason.trim()"
            @click="act(`/ops/gift-refunds/${id(row.order_id)}/approve`)">审批退款</button>
          <button v-if="category === 'refunds' && row.status === 'APPROVED'" class="secondary" :disabled="saving || !reason.trim()"
            @click="act(`/ops/gift-refunds/${id(row.order_id)}/execute`)">执行退款</button>
        </div>
      </article>
      <div class="actions">
        <button class="secondary" :disabled="reading || offset === 0" @click="page(-50)">上一页</button>
        <button class="secondary" :disabled="reading || rows.length < 50" @click="page(50)">下一页</button>
      </div>
    </div>
  </details>
</template>
