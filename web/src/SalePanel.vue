<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError, type User } from './controller'
import {
  SaleClient, remainingSeconds, requestScope, saleError,
  type Attempt, type Campaign, type SaleOrder,
} from './sale'

const props = defineProps<{ user: User | null }>()
const campaigns = ref<Campaign[]>([])
const ops = ref<Campaign[]>([])
const attempts = ref<Record<string, Attempt>>({})
const orders = ref<Record<string, SaleOrder>>({})
const notices = ref<Record<string, string>>({})
const busy = ref<Record<string, boolean>>({})
const received = ref<Record<string, number>>({})
const now = ref(Date.now())
const opsNotice = ref('')
const opsBusy = ref(false)
const draft = ref({
  title: '', entitlementName: '', amountFen: 100,
  startsAt: '', endsAt: '', totalStock: 1,
})
const canOperate = () => props.user?.roles.some(r => r === 'OPERATOR' || r === 'ADMIN')
const client = props.user ? new SaleClient(props.user.userId) : null
const scope = requestScope()
const deadlineChecked = new Set<string>()
let timer: ReturnType<typeof setInterval> | undefined
let running = false

async function loadCampaigns() {
  try {
    const result = await api<{ items: Campaign[] }>('/campaigns')
    scope.apply(() => { campaigns.value = result.items })
  } catch (e) {
    if (scope.isActive()) notices.value.general = saleError(e)
  }
}

async function loadOps() {
  if (!scope.isActive() || !canOperate()) return
  try {
    const result = await api<{ items: Campaign[] }>('/ops/campaigns')
    scope.apply(() => { ops.value = result.items })
  } catch (e) {
    if (scope.isActive()) opsNotice.value = saleError(e)
  }
}

async function fetchOrder(campaignId: string, id: string) {
  if (!client || !scope.isActive()) return
  const order = await client.order(id)
  if (!scope.isActive()) return
  orders.value[campaignId] = order
  received.value[campaignId] = Date.now()
}

async function query(campaignId: string, silent = false) {
  if (!client || !scope.isActive() || busy.value[campaignId]) return
  const id = client.attemptId(campaignId)
  if (!id) return
  busy.value[campaignId] = true
  try {
    const attempt = await client.query(campaignId, id)
    if (!scope.isActive()) return
    attempts.value[campaignId] = attempt
    notices.value[campaignId] = ''
    if (attempt.orderId) await fetchOrder(campaignId, attempt.orderId)
  } catch (e) {
    if (!scope.isActive()) return
    if (e instanceof ApiError && e.status === 404) {
      notices.value[campaignId] = '尚未查到已提交结果，可使用原请求号重试。'
    } else if (!silent) {
      notices.value[campaignId] = saleError(e)
    }
  } finally {
    busy.value[campaignId] = false
  }
}

async function recover(id: string) {
  if (!client || !scope.isActive()) return
  const attemptId = client.attemptId(id)
  if (!attemptId) return
  try {
    const attempt = await client.query(id, attemptId)
    if (!scope.isActive()) return
    attempts.value[id] = attempt
    if (attempt.orderId) await fetchOrder(id, attempt.orderId)
    if (scope.isActive()) notices.value[id] = ''
  } catch {
    // Keep the original key for explicit recovery.
  }
}

async function submit(id: string) {
  if (!client || !scope.isActive() || busy.value[id]) return
  busy.value[id] = true
  try {
    const attempt = await client.submit(id)
    if (!scope.isActive()) return
    attempts.value[id] = attempt
    notices.value[id] = ''
    if (attempt.orderId) await fetchOrder(id, attempt.orderId)
  } catch (e) {
    if (!scope.isActive()) return
    notices.value[id] = saleError(e)
    if (!(e instanceof ApiError) || e.status === 429 || e.status >= 500) {
      await recover(id)
    }
  } finally {
    busy.value[id] = false
  }
}

async function pay(id: string) {
  const order = orders.value[id]
  if (!client || !scope.isActive() || !order || busy.value[id]) return
  busy.value[id] = true
  try {
    const updated = await client.pay(order.orderId)
    if (!scope.isActive()) return
    orders.value[id] = updated
    received.value[id] = Date.now()
    notices.value[id] = ''
  } catch (e) {
    if (!scope.isActive()) return
    notices.value[id] = saleError(e)
    try {
      await fetchOrder(id, order.orderId)
    } catch {
      // Keep the last known status.
    }
  } finally {
    busy.value[id] = false
  }
}

function seconds(id: string) {
  const order = orders.value[id]
  return order
    ? remainingSeconds(order.payBy, order.serverTime, received.value[id] || now.value, now.value)
    : 0
}

async function refreshAll() {
  if (running || !scope.isActive()) return
  running = true
  try {
    await loadCampaigns()
    if (scope.isActive() && client) {
      await Promise.all(campaigns.value.map(c => query(c.campaignId, true)))
    }
  } finally {
    running = false
  }
}

async function create() {
  if (opsBusy.value || !scope.isActive()) return
  opsBusy.value = true
  try {
    const d = draft.value
    if (!d.startsAt || !d.endsAt || !Number.isSafeInteger(d.amountFen) || d.amountFen <= 0 ||
        !Number.isSafeInteger(d.totalStock) || d.totalStock <= 0 ||
        new Date(d.endsAt).getTime() <= new Date(d.startsAt).getTime()) {
      throw new Error('请检查时间、金额和库存')
    }
    await api('/ops/campaigns', 'POST', {
      ...d,
      startsAt: new Date(d.startsAt).toISOString(),
      endsAt: new Date(d.endsAt).toISOString(),
    })
    if (!scope.isActive()) return
    opsNotice.value = '草稿已创建'
    await loadOps()
  } catch (e) {
    if (scope.isActive()) opsNotice.value = e instanceof ApiError ? saleError(e) : (e as Error).message
  } finally {
    opsBusy.value = false
  }
}

async function action(id: string, command: string) {
  if (opsBusy.value || !scope.isActive()) return
  opsBusy.value = true
  try {
    await api(`/ops/campaigns/${encodeURIComponent(id)}/${command}`, 'POST', {})
    if (!scope.isActive()) return
    opsNotice.value = '操作成功'
    await Promise.all([loadOps(), loadCampaigns()])
  } catch (e) {
    if (!scope.isActive()) return
    opsNotice.value = saleError(e)
    await loadOps()
  } finally {
    opsBusy.value = false
  }
}

function online() {
  void refreshAll()
}

onMounted(() => {
  void refreshAll()
  void loadOps()
  window.addEventListener('online', online)
  timer = setInterval(() => {
    now.value = Date.now()
    for (const [id, order] of Object.entries(orders.value)) {
      if (order.status === 'PENDING_PAYMENT' && seconds(id) === 0 && !deadlineChecked.has(order.orderId)) {
        deadlineChecked.add(order.orderId)
        void query(id)
      }
    }
    if (now.value % 5000 < 1000) void refreshAll()
  }, 1000)
})
onBeforeUnmount(() => {
  scope.close()
  if (timer) clearInterval(timer)
  window.removeEventListener('online', online)
})
</script>
<template>
  <section class="sale panel" aria-label="限量活动">
    <div class="section-heading">
      <h2>限量活动</h2>
      <button class="text-button" @click="refreshAll">刷新活动与结果</button>
    </div>
    <p v-if="notices.general" role="status">{{ notices.general }}</p>
    <p v-if="!campaigns.length">暂无已发布活动</p>
    <article v-for="c in campaigns" :key="c.campaignId" class="sale-card">
      <h3>{{ c.title }}</h3>
      <p>
        {{ c.entitlementName }} · ¥{{ (c.amountFen / 100).toFixed(2) }} ·
        {{ { SCHEDULED: '未开始', ACTIVE: '进行中', PAUSED: '已暂停', ENDED: '已结束' }[c.status] || c.status }}
      </p>
      <p>活动时间：{{ new Date(c.startsAt).toLocaleString() }} 至 {{ new Date(c.endsAt).toLocaleString() }}</p>
      <p v-if="!user">登录后可参与秒杀。</p>
      <template v-else>
        <p v-if="attempts[c.campaignId]?.status === 'QUEUED'">已排队，正在等待落单。</p>
        <p v-if="attempts[c.campaignId]?.status === 'EXPIRED'">预占已过期，本次资格已使用。</p>
        <div v-if="orders[c.campaignId]">
          <p>
            订单 {{ orders[c.campaignId].orderId }}：
            {{ { PENDING_PAYMENT: '待支付', PAID: '已支付', CLOSED: '已关闭' }[orders[c.campaignId].status] }}
          </p>
          <p v-if="orders[c.campaignId].status === 'PENDING_PAYMENT'">
            支付剩余 {{ seconds(c.campaignId) }} 秒；最终状态以服务器为准。
          </p>
          <p v-if="orders[c.campaignId].status === 'PAID'">
            {{ orders[c.campaignId].entitlementId ? '权益已发放：' + orders[c.campaignId].entitlementId : '权益发放中' }}
          </p>
          <p v-if="orders[c.campaignId].refundStatus">
            退款状态：{{ orders[c.campaignId].refundStatus === 'PENDING' ? '处理中' : '已退款' }}
          </p>
          <button
            v-if="orders[c.campaignId].status === 'PENDING_PAYMENT'"
            class="secondary"
            :disabled="busy[c.campaignId] || seconds(c.campaignId) === 0"
            @click="pay(c.campaignId)"
          >模拟支付</button>
        </div>
        <p v-if="notices[c.campaignId]" role="status">{{ notices[c.campaignId] }}</p>
        <button
          v-if="!attempts[c.campaignId]"
          class="primary"
          :disabled="busy[c.campaignId]"
          @click="submit(c.campaignId)"
        >{{ client?.attemptId(c.campaignId) ? '使用原请求号重试' : '参与秒杀' }}</button>
        <button
          v-if="client?.attemptId(c.campaignId)"
          class="text-button"
          :disabled="busy[c.campaignId]"
          @click="query(c.campaignId)"
        >查询结果</button>
      </template>
    </article>
  </section>
  <section v-if="canOperate()" class="sale panel" aria-label="活动运营">
    <div class="section-heading">
      <h2>活动运营</h2>
      <button class="text-button" @click="loadOps">刷新</button>
    </div>
    <form class="sale-form" @submit.prevent="create">
      <label>活动标题<input v-model.trim="draft.title" required /></label>
      <label>权益名称<input v-model.trim="draft.entitlementName" required /></label>
      <label>价格（分）<input v-model.number="draft.amountFen" type="number" min="1" step="1" required /></label>
      <label>库存<input v-model.number="draft.totalStock" type="number" min="1" step="1" required /></label>
      <label>开始时间<input v-model="draft.startsAt" type="datetime-local" required /></label>
      <label>结束时间<input v-model="draft.endsAt" type="datetime-local" required /></label>
      <button class="primary" :disabled="opsBusy">创建草稿</button>
    </form>
    <p v-if="opsNotice" role="status">{{ opsNotice }}</p>
    <article v-for="c in ops" :key="c.campaignId" class="sale-card">
      <strong>{{ c.title }}</strong> · {{ c.status }} · 库存 {{ c.availableStock }} / {{ c.totalStock }}
      <div class="actions">
        <button v-if="c.status === 'DRAFT'" class="secondary" :disabled="opsBusy" @click="action(c.campaignId, 'publish')">发布</button>
        <button v-if="c.status === 'ACTIVE' || c.status === 'SCHEDULED'" class="secondary" :disabled="opsBusy" @click="action(c.campaignId, 'pause')">暂停</button>
        <button v-if="c.status === 'PAUSED'" class="secondary" :disabled="opsBusy" @click="action(c.campaignId, 'resume')">恢复</button>
      </div>
    </article>
  </section>
</template>


