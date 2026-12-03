<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { api, ApiError } from './controller'

const props = defineProps<{ administrator: boolean; userId: string }>()
type Tab = 'reports' | 'gifts' | 'accounts'
type Page<T> = { items: T[]; offset: number; hasMore: boolean }
type Role = 'VIEWER' | 'HOST' | 'OPERATOR' | 'ADMIN'
type Access = 'ACTIVE' | 'DISABLED'
type Account = { id: string; username: string; role_name: Role; status: Access }
type Gift = { id: string; name: string; unit_coins: number; price_version: string; available: boolean }
type Report = {
  message_id: string; room_title: string; sender_name: string; sender_id: string; message_text: string
  sent_at: string; status: string; report_count: number; review_reason: string | null; mute_until: string | null
}
type Submission = { reporter_name: string; category: string; detail: string; created_at: string }
const tabs: Record<Tab, string> = { reports: '弹幕举报', gifts: '礼物管理', accounts: '账号与角色' }
const roles: Record<Role, string> = { VIEWER: '观众', HOST: '主播', OPERATOR: '运营', ADMIN: '管理员' }
const reportLabels: Record<string, string> = { OPEN: '待处理', DISMISSED: '已驳回', MUTED: '已禁言' }
const categoryLabels: Record<string, string> = { ABUSE: '辱骂骚扰', SPAM: '广告刷屏', OTHER: '其他' }
const errors: Record<string, string> = {
  FORBIDDEN: '当前账号没有操作权限', UNAUTHENTICATED: '登录已失效，请重新登录',
  CANNOT_CHANGE_OWN_ACCOUNT: '请由另一位管理员处理当前账号', ACCOUNT_CHANGED: '账号已变化，请刷新后重试',
  REPORT_ALREADY_REVIEWED: '该举报已被其他运营处理，请刷新', GIFT_VERSION_CHANGED: '礼物已更新，请刷新后再编辑',
  INVALID_REQUEST: '请检查填写的内容', NOT_FOUND: '记录不存在，请刷新',
}

const tab = ref<Tab>('reports')
const opened = ref(false)
const search = ref('')
const roleFilter = ref('')
const status = ref('OPEN')
const offset = ref(0)
const hasMore = ref(false)
const loading = ref(false)
const saving = ref(false)
const notice = ref('')
const failure = ref('')
const accounts = ref<Account[]>([])
const gifts = ref<Gift[]>([])
const reports = ref<Report[]>([])
const accountForm = ref<{ original: Account; role: Role; status: Access; reason: string } | null>(null)
const giftForm = ref<{ original: Gift | null; name: string; price: number; available: boolean; reason: string } | null>(null)
const reportForm = ref<{ record: Report; reason: string; duration: number; action: 'MUTE' | 'DISMISS' } | null>(null)
const submissions = ref<Page<Submission> | null>(null)
const readingDetails = ref(false)
let listRevision = 0
let detailRevision = 0

function describe(error: unknown) {
  return error instanceof ApiError ? errors[error.code] || error.message : '暂时无法连接服务，请重试'
}

const time = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
const id = encodeURIComponent

function clearEditor() {
  detailRevision++
  accountForm.value = null
  giftForm.value = null
  reportForm.value = null
  submissions.value = null
  readingDetails.value = false
}

async function load(page = 0) {
  if (!opened.value) return
  const revision = ++listRevision
  const section = tab.value
  const query = new URLSearchParams({ offset: String(page), status: status.value })
  if (section !== 'reports') query.set('search', search.value.trim())
  if (section === 'accounts') query.set('role', roleFilter.value)
  const path = { accounts: 'accounts', gifts: 'gifts', reports: 'chat-reports' }[section]
  loading.value = true
  failure.value = ''
  try {
    const list = await api<Page<Account | Gift | Report>>(`/ops/${path}?${query}`)
    if (revision !== listRevision) return
    if (section === 'accounts') accounts.value = list.items as Account[]
    if (section === 'gifts') gifts.value = list.items as Gift[]
    if (section === 'reports') reports.value = list.items as Report[]
    offset.value = list.offset
    hasMore.value = list.hasMore
  } catch (error) {
    if (revision === listRevision) failure.value = describe(error)
  } finally {
    if (revision === listRevision) loading.value = false
  }
}

function toggle(event: Event) {
  opened.value = (event.currentTarget as HTMLDetailsElement).open
  if (opened.value) void load(offset.value)
  else { listRevision++; clearEditor() }
}

watch(tab, section => {
  clearEditor()
  notice.value = ''
  search.value = ''
  roleFilter.value = ''
  status.value = section === 'reports' ? 'OPEN' : ''
  offset.value = 0
  hasMore.value = false
  void load()
})

watch(() => props.administrator, allowed => {
  if (!allowed && tab.value === 'accounts') tab.value = 'reports'
})

onBeforeUnmount(() => { listRevision++; detailRevision++ })

function editAccount(row: Account) {
  accountForm.value = { original: row, role: row.role_name, status: row.status, reason: '' }
}

function editGift(row: Gift | null) {
  giftForm.value = { original: row, name: row?.name ?? '', price: row?.unit_coins ?? 1, available: row?.available ?? false, reason: '' }
}

async function reportDetails(row: Report, page = 0) {
  const revision = ++detailRevision
  if (reportForm.value?.record.message_id !== row.message_id) {
    reportForm.value = { record: row, reason: '', duration: 30, action: 'MUTE' }
    submissions.value = null
  }
  readingDetails.value = true
  failure.value = ''
  try {
    const data = await api<{ case: Report; reports: Page<Submission> }>(`/ops/chat-reports/${id(row.message_id)}?offset=${page}`)
    if (revision !== detailRevision || !reportForm.value) return
    reportForm.value.record = data.case
    submissions.value = data.reports
  } catch (error) {
    if (revision === detailRevision) failure.value = describe(error)
  } finally {
    if (revision === detailRevision) readingDetails.value = false
  }
}

async function save(path: string, method: string, body: object, confirmation: string) {
  if (saving.value) return
  saving.value = true
  failure.value = ''
  notice.value = ''
  try {
    await api(path, method, body)
    clearEditor()
    notice.value = confirmation
    await load(offset.value)
  } catch (error) {
    failure.value = describe(error)
  } finally {
    saving.value = false
  }
}

function saveAccount() {
  const form = accountForm.value
  if (!form || !form.reason.trim()) return
  return save(`/ops/accounts/${id(form.original.id)}`, 'PATCH', {
    role: form.role, status: form.status, expectedRole: form.original.role_name,
    expectedStatus: form.original.status, reason: form.reason.trim(),
  }, '账号已更新。角色或状态变更后，原会话已撤销。')
}

function saveGift() {
  const form = giftForm.value
  if (!form || !form.name.trim() || !form.reason.trim()) return
  const body = { name: form.name.trim(), unitCoins: form.price, reason: form.reason.trim() }
  return form.original
    ? save(`/ops/gifts/${id(form.original.id)}`, 'PATCH', {
      ...body, available: form.available, expectedVersion: form.original.price_version,
    }, '礼物已更新。')
    : save('/ops/gifts', 'POST', body, '礼物已创建，可编辑并上架。')
}

function review() {
  const form = reportForm.value
  if (!form || !form.reason.trim()) return
  return save(`/ops/chat-reports/${id(form.record.message_id)}/review`, 'POST', {
    action: form.action, reason: form.reason.trim(), durationMinutes: form.action === 'MUTE' ? form.duration : 0,
  }, form.action === 'MUTE' ? '举报已处理，房间禁言已生效。' : '举报已驳回。')
}
</script>

<template>
  <details class="panel governance" @toggle="toggle">
    <summary>社区与礼物运营</summary>
    <div v-if="opened" class="governance-body">
      <nav class="governance-tabs" aria-label="运营工作台">
        <template v-for="(label, key) in tabs" :key="key">
          <button v-if="key !== 'accounts' || administrator" type="button" :aria-pressed="tab === key"
            :disabled="saving" @click="tab = key">{{ label }}</button>
        </template>
      </nav>
      <form class="governance-filters" @submit.prevent="clearEditor(); load()">
        <label v-if="tab !== 'reports'">{{ tab === 'accounts' ? '账号名称或 ID' : '礼物名称或 ID' }}
          <input v-model="search" maxlength="80" />
        </label>
        <label v-if="tab === 'accounts'">角色
          <select v-model="roleFilter"><option value="">全部</option><option v-for="(name, role) in roles" :key="role" :value="role">{{ name }}</option></select>
        </label>
        <label>状态
          <select v-model="status">
            <option v-if="tab !== 'reports'" value="">全部</option>
            <template v-if="tab === 'reports'"><option v-for="(name, key) in reportLabels" :key="key" :value="key">{{ name }}</option></template>
            <template v-else-if="tab === 'gifts'"><option value="ONLINE">已上架</option><option value="OFFLINE">未上架</option></template>
            <template v-else><option value="ACTIVE">启用</option><option value="DISABLED">停用</option></template>
          </select>
        </label>
        <button class="secondary" :disabled="loading || saving">查询</button>
        <button v-if="tab === 'gifts'" class="primary" type="button" :disabled="saving" @click="editGift(null)">新建礼物</button>
      </form>
      <p v-if="notice" role="status" class="governance-feedback">{{ notice }}</p>
      <p v-if="failure" role="alert" class="governance-error">{{ failure }}</p>
      <p v-if="loading" role="status">读取中…</p>
      <template v-else-if="tab === 'reports'">
        <p v-if="!reports.length">没有符合条件的举报。</p>
        <ul class="governance-list">
          <li v-for="row in reports" :key="row.message_id" class="governance-row">
            <div><strong>{{ row.sender_name }} · {{ row.room_title }}</strong><p>{{ row.message_text }}</p>
              <small>{{ time(row.sent_at) }} · {{ row.report_count }} 人举报</small></div>
            <span class="governance-status" :data-state="row.status">{{ reportLabels[row.status] }}</span>
            <button type="button" class="secondary" :disabled="saving" @click="reportDetails(row)">查看举报</button>
          </li>
        </ul>
      </template>
      <template v-else-if="tab === 'gifts'">
        <p v-if="!gifts.length">没有符合条件的礼物。</p>
        <ul class="governance-list">
          <li v-for="row in gifts" :key="row.id" class="governance-row">
            <div><strong>{{ row.name }}</strong><p>{{ row.unit_coins }} 币 / 件</p></div>
            <span class="governance-status" :data-state="row.available ? 'ACTIVE' : 'DISABLED'">{{ row.available ? '已上架' : '未上架' }}</span>
            <button type="button" class="secondary" :disabled="saving" @click="editGift(row)">编辑礼物</button>
          </li>
        </ul>
      </template>
      <template v-else>
        <p v-if="!accounts.length">没有符合条件的账号。</p>
        <ul class="governance-list">
          <li v-for="row in accounts" :key="row.id" class="governance-row">
            <div><strong>{{ row.username }} · {{ roles[row.role_name] }}</strong><p>{{ row.id }}</p></div>
            <span class="governance-status" :data-state="row.status">{{ row.status === 'ACTIVE' ? '启用' : '停用' }}</span>
            <button type="button" class="secondary" :disabled="saving || row.id === userId"
              @click="editAccount(row)">{{ row.id === userId ? '当前账号' : '管理账号' }}</button>
          </li>
        </ul>
      </template>
      <div v-if="offset > 0 || hasMore" class="actions" aria-label="工作台分页">
        <button type="button" class="secondary" :disabled="offset === 0 || loading || saving" @click="clearEditor(); load(offset - 20)">上一页</button>
        <button type="button" class="secondary" :disabled="!hasMore || loading || saving" @click="clearEditor(); load(offset + 20)">下一页</button>
      </div>

      <section v-if="reportForm" class="governance-editor" aria-label="举报详情">
        <h3>处理举报</h3>
        <blockquote>{{ reportForm.record.message_text }}</blockquote>
        <p>{{ reportLabels[reportForm.record.status] }} · {{ reportForm.record.report_count }} 人举报</p>
        <p v-if="readingDetails">读取举报明细…</p>
        <ul v-else-if="submissions" class="governance-submissions">
          <li v-for="(row, index) in submissions.items" :key="index"><strong>{{ row.reporter_name }} · {{ categoryLabels[row.category] }}</strong>
            <span v-if="row.detail">{{ row.detail }}</span><small>{{ time(row.created_at) }}</small></li>
        </ul>
        <div v-if="submissions && (submissions.offset || submissions.hasMore)" class="actions">
          <button class="secondary" :disabled="readingDetails || !submissions.offset" @click="reportDetails(reportForm.record, submissions.offset - 20)">上一页明细</button>
          <button class="secondary" :disabled="readingDetails || !submissions.hasMore" @click="reportDetails(reportForm.record, submissions.offset + 20)">下一页明细</button>
        </div>
        <form v-if="reportForm.record.status === 'OPEN'" class="governance-fields" @submit.prevent="review">
          <label>处理方式 <select v-model="reportForm.action"><option value="MUTE">确认违规并禁言</option><option value="DISMISS">驳回举报</option></select></label>
          <label v-if="reportForm.action === 'MUTE'">禁言分钟数 <input v-model.number="reportForm.duration" required type="number" min="1" max="10080" /></label>
          <label class="governance-wide">处理理由 <input v-model="reportForm.reason" required maxlength="200" /></label>
          <div class="actions governance-wide"><button class="primary" :disabled="saving || readingDetails">提交处理</button>
            <button type="button" class="secondary" :disabled="saving" @click="clearEditor">取消</button></div>
        </form>
        <template v-else><p>{{ reportForm.record.review_reason }}</p>
          <p v-if="reportForm.record.mute_until">禁言至 {{ time(reportForm.record.mute_until) }}</p>
          <button type="button" class="secondary" @click="clearEditor">收起详情</button>
        </template>
      </section>

      <form v-if="giftForm" class="governance-editor governance-fields" @submit.prevent="saveGift">
        <h3 class="governance-wide">{{ giftForm.original ? '编辑礼物' : '新建礼物' }}</h3>
        <label>礼物名称 <input v-model="giftForm.name" required maxlength="100" /></label>
        <label>单价（币） <input v-model.number="giftForm.price" type="number" required min="1" max="1000000" /></label>
        <label v-if="giftForm.original">货架状态 <select v-model="giftForm.available"><option :value="true">已上架</option><option :value="false">未上架</option></select></label>
        <label class="governance-wide">操作理由 <input v-model="giftForm.reason" required maxlength="200" /></label>
        <div class="actions governance-wide"><button class="primary" :disabled="saving">保存礼物</button>
          <button type="button" class="secondary" :disabled="saving" @click="clearEditor">取消</button></div>
      </form>

      <form v-if="accountForm" class="governance-editor governance-fields" @submit.prevent="saveAccount">
        <h3 class="governance-wide">管理 {{ accountForm.original.username }}</h3>
        <label>账号角色 <select v-model="accountForm.role"><option v-for="(name, role) in roles" :key="role" :value="role">{{ name }}</option></select></label>
        <label>账号状态 <select v-model="accountForm.status"><option value="ACTIVE">启用</option><option value="DISABLED">停用</option></select></label>
        <label class="governance-wide">操作理由 <input v-model="accountForm.reason" required maxlength="200" /></label>
        <div class="actions governance-wide"><button class="primary" :disabled="saving">保存账号</button>
          <button type="button" class="secondary" :disabled="saving" @click="clearEditor">取消</button></div>
      </form>
    </div>
  </details>
</template>
