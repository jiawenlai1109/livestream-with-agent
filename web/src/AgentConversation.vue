<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ApiError, api } from './controller'
import { mergeConversationTurns, orderConversationTarget, orderKindLabels, type OrderConversation } from './agentConversation'

const props = defineProps<{ taskId: string; domain: string; filters?: Record<string, unknown>; active: boolean }>()
const emit = defineEmits<{ select: [taskId: string]; followUp: [taskId: string] }>()
const path = '/ops/agent/conversations'
const conversation = ref<OrderConversation>()
const target = computed(() => conversation.value ?? orderConversationTarget(props.domain, props.filters))
const notice = ref('')
const lookingUp = ref(false)
const starting = ref(false)
const loadingOlder = ref(false)
let selection = 0

type Draft = { prompt: string; attempt?: { prompt: string; clientRequestId: string } }
const drafts = reactive(new Map<string, Draft>())
const sending = reactive(new Set<string>())
const busySending = computed(() => Boolean(conversation.value && sending.has(conversation.value.conversationId)))
const followUpPrompt = computed({
  get: () => {
    const id = conversation.value?.conversationId
    return id ? drafts.get(id)?.prompt ?? '' : ''
  },
  set: (value: string) => {
    const id = conversation.value?.conversationId
    if (id) drafts.set(id, { ...drafts.get(id), prompt: value })
  },
})

const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short' })

function displayTime(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '' : dateTime.format(date)
}

function conversationError(error: unknown, fallback: string) {
  if (error instanceof ApiError) {
    if (error.status === 401) return '请重新登录后继续。'
    if (error.status === 403 || error.status === 404) return '当前账号无法打开此订单会话。'
    if (error.status === 409) return '请求内容与上次发送不同，请核对后再试。'
  }
  return fallback
}

function mergeLatest(page: OrderConversation) {
  const current = conversation.value
  if (current?.conversationId !== page.conversationId) {
    conversation.value = page
    return
  }
  const currentFirst = current.turns[0]?.turnNumber
  const incomingFirst = page.turns[0]?.turnNumber
  const hasLoadedOlderPage = currentFirst !== undefined && incomingFirst !== undefined && currentFirst < incomingFirst
  conversation.value = {
    ...page,
    turns: mergeConversationTurns(current.turns, page.turns),
    olderBefore: hasLoadedOlderPage ? current.olderBefore : page.olderBefore,
  }
}

async function lookup() {
  if (!props.active || lookingUp.value || starting.value) return
  const request = selection
  lookingUp.value = true
  notice.value = ''
  try {
    const data = await api<{ conversation: OrderConversation | null }>(
      path + '?taskId=' + encodeURIComponent(props.taskId),
    )
    if (selection !== request) return
    if (data.conversation) mergeLatest(data.conversation)
    else conversation.value = undefined
  } catch (error) {
    if (selection === request) notice.value = conversationError(error, '暂时无法读取订单会话。')
  } finally {
    if (selection === request) lookingUp.value = false
  }
}

watch(() => [props.taskId, props.active] as const, ([taskId, active]) => {
  selection++
  lookingUp.value = false
  starting.value = false
  loadingOlder.value = false
  notice.value = ''
  if (!active) return
  if (!conversation.value?.turns.some(turn => turn.taskId === taskId)) conversation.value = undefined
  void lookup()
}, { immediate: true })

async function start() {
  if (!props.active || !target.value || conversation.value || starting.value || lookingUp.value) return
  const request = selection
  starting.value = true
  notice.value = ''
  try {
    const data = await api<OrderConversation>(path, 'POST', { taskId: props.taskId })
    if (selection === request) mergeLatest(data)
  } catch (error) {
    if (selection === request) notice.value = conversationError(error, '暂时无法开始订单会话。')
  } finally {
    if (selection === request) starting.value = false
  }
}

async function older() {
  const current = conversation.value
  if (!props.active || !current || current.olderBefore == null || loadingOlder.value) return
  const request = selection
  loadingOlder.value = true
  notice.value = ''
  try {
    const page = await api<OrderConversation>(
      path + '/' + encodeURIComponent(current.conversationId) + '?before=' + current.olderBefore,
    )
    const latest = conversation.value
    if (selection !== request || latest?.conversationId !== page.conversationId || latest.olderBefore !== current.olderBefore) return
    conversation.value = { ...latest, turns: mergeConversationTurns(latest.turns, page.turns), olderBefore: page.olderBefore }
  } catch (error) {
    if (selection === request) notice.value = conversationError(error, '暂时无法加载更早的追问。')
  } finally {
    if (selection === request) loadingOlder.value = false
  }
}

async function send() {
  const id = conversation.value?.conversationId
  const prompt = followUpPrompt.value.trim()
  if (!props.active || !id || !prompt || sending.has(id)) return
  const request = selection
  const previousAttempt = drafts.get(id)?.attempt
  const attempt = previousAttempt?.prompt === prompt ? previousAttempt : { prompt, clientRequestId: crypto.randomUUID() }
  drafts.set(id, { prompt: followUpPrompt.value, attempt })
  sending.add(id)
  notice.value = ''
  try {
    const task = await api<{ taskId: string }>(path + '/' + encodeURIComponent(id) + '/turns', 'POST', attempt)
    drafts.delete(id)
    if (selection === request && conversation.value?.conversationId === id) emit('followUp', task.taskId)
  } catch (error) {
    if (selection === request) notice.value = conversationError(error, '追问提交失败，内容已保留。')
  } finally {
    sending.delete(id)
  }
}

onBeforeUnmount(() => { selection++ })
</script>

<template>
  <section v-if="active && target" class="agent-conversation">
    <header class="conversation-header">
      <div>
        <h4>订单会话</h4>
        <p class="conversation-order">{{ orderKindLabels[target.orderKind] }} · <code>{{ target.orderId }}</code></p>
      </div>
      <button v-if="!conversation" type="button" class="secondary" :disabled="lookingUp || starting" @click="start">
        {{ starting ? '正在开启会话' : lookingUp ? '正在读取会话' : '继续追问' }}
      </button>
      <button v-else type="button" class="secondary" :disabled="lookingUp" @click="lookup">刷新会话</button>
    </header>

    <template v-if="conversation">
      <button v-if="conversation.olderBefore != null" class="secondary" type="button" :disabled="loadingOlder" @click="older">
        {{ loadingOlder ? '正在加载' : '加载更早追问' }}
      </button>
      <ol class="conversation-turns">
        <li v-for="turn in conversation.turns" :key="turn.taskId" :aria-current="turn.taskId === taskId ? 'true' : undefined">
          <div class="conversation-turn">
            <div class="turn-meta">第 {{ turn.turnNumber }} 轮 <time :datetime="turn.createdAt">{{ displayTime(turn.createdAt) }}</time></div>
            <p>{{ turn.prompt }}</p>
          </div>
          <span v-if="turn.taskId === taskId" class="turn-current">当前报告</span>
          <button v-else type="button" class="secondary" @click="emit('select', turn.taskId)">查看报告</button>
        </li>
      </ol>

      <form class="conversation-form" @submit.prevent="send">
        <label>追问内容
          <textarea v-model="followUpPrompt" required maxlength="4000" rows="2" placeholder="刚才那笔现在到账了吗？" :disabled="busySending" />
        </label>
        <button type="submit" class="secondary" :disabled="busySending || !followUpPrompt.trim()">{{ busySending ? '正在提交' : '发送追问' }}</button>
        <p>每次追问都会重新核对这笔订单。</p>
      </form>
    </template>
    <p v-if="notice" role="alert" class="conversation-notice">{{ notice }}</p>
  </section>
</template>

<style scoped>
.agent-conversation { display: grid; min-width: 0; gap: .8rem; padding: 1rem; border: 1px solid #dce4da; border-radius: 10px; background: #f9fbf8; }
.conversation-header { display: flex; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; gap: .75rem; }
.conversation-header > div { min-width: 0; }
.conversation-header h4 { margin: 0; font-size: 1.03rem; }
.conversation-order { margin: .25rem 0 0; font-size: .9rem; color: #52625a; overflow-wrap: anywhere; }
.conversation-turns { display: grid; gap: .4rem; list-style: none; margin: 0; padding: 0; }
.conversation-turns li { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: .5rem 1rem; padding: .65rem .75rem; background: #fff; border: 1px solid #e1e8df; border-radius: 6px; }
.conversation-turns li[aria-current="true"] { background: #eef5ec; border-color: #c9dcca; }
.conversation-turn { flex: 1 1 12rem; min-width: 0; }
.turn-meta { display: flex; flex-wrap: wrap; align-items: baseline; gap: .5rem; font-size: .78rem; color: #52625a; }
.conversation-turn p { margin: .25rem 0 0; overflow-wrap: anywhere; white-space: pre-wrap; }
.turn-current { color: #365b44; font-size: .82rem; font-weight: 650; }
.conversation-form { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: .4rem .65rem; align-items: end; }
.conversation-form label { display: grid; gap: .25rem; min-width: 0; font-size: .9rem; }
.conversation-form textarea { min-width: 0; padding: .5rem; font: inherit; border: 1px solid #cbd9c9; border-radius: 6px; resize: vertical; }
.conversation-form p { grid-column: 1 / -1; margin: 0; font-size: .82rem; color: #52625a; }
.conversation-notice { margin: 0; color: #833621; font-size: .9rem; }
@media (max-width: 480px) {
  .conversation-form { grid-template-columns: minmax(0, 1fr); }
  .conversation-form button { justify-self: start; }
}
</style>

