<script setup lang="ts">
import {
  computed,
  nextTick,
  onBeforeUnmount,
  onMounted,
  ref,
  shallowRef,
  watch,
} from 'vue'
import type { HlsInstance } from './hls'
import WalletPanel from './WalletPanel.vue'
import SalePanel from './SalePanel.vue'
import OperationsPanel from './OperationsPanel.vue'
import GovernancePanel from './GovernancePanel.vue'
import AgentPanel from './AgentPanel.vue'
import {
  api,
  ApiError,
  feedback,
  RoomController,
  type Chat,
  type User,
} from './controller'
const revision = ref(0)
const room = new RoomController(() => revision.value++)
const state = computed(() => {
  revision.value
  return {
    user: room.user,
    snapshot: room.snapshot,
    status: room.status,
    desired: room.desired,
    messages: room.messages,
    gifts: room.gifts,
    notice: room.notice,
  }
})
const roomId = ref(new URLSearchParams(location.search).get('room') || '')
const username = ref('')
const password = ref('')
const authMode = ref<'login' | 'register'>('login')
const text = ref('')
const title = ref('')
const targetUser = ref('')
const reason = ref('')
const until = ref('')
const notice = ref('')
const reportDialog = ref<HTMLDialogElement | null>(null)
const reportedMessage = shallowRef<Chat | null>(null)
const reportedIds = ref(new Set<string>())
const reportCategory = ref('ABUSE')
const reportDetail = ref('')
const reportFailure = ref('')
const reporting = ref(false)
const video = ref<HTMLVideoElement | null>(null)
const playerError = ref('')
const hls = shallowRef<HlsInstance | null>(null)
const owner = computed(
  () =>
    state.value.user &&
    state.value.user.roles.some(role => role === 'HOST' || role === 'ADMIN') &&
    state.value.snapshot?.room.hostId === state.value.user.userId,
)
const canCreate = computed(() =>
  state.value.user?.roles.some((role) => role === 'HOST' || role === 'ADMIN'),
)
const canSuspend = computed(() =>
  state.value.user?.roles.some(
    (role) => role === 'OPERATOR' || role === 'ADMIN',
  ),
)
const canManage = computed(() => owner.value || canSuspend.value)
const roomPath = () =>
  `/rooms/${encodeURIComponent(state.value.snapshot!.room.roomId)}`
function explain(e: unknown) {
  notice.value =
    e instanceof ApiError
      ? feedback[e.code] || e.message
      : (e as Error).message || '请求失败'
}
async function auth() {
  try {
    room.user = await api<User>(`/auth/${authMode.value}`, 'POST', {
      username: username.value,
      password: password.value,
    })
    password.value = ''
    notice.value = `欢迎，${room.user.username}`
    room.exit()
    if (roomId.value) await room.open(roomId.value)
    revision.value++
  } catch (e) {
    explain(e)
  }
}
async function logout() {
  try {
    await api('/auth/session', 'DELETE')
    room.user = null
    room.exit()
    if (roomId.value) await room.open(roomId.value)
    revision.value++
    notice.value = '已退出登录'
  } catch (e) {
    explain(e)
  }
}
async function open() {
  notice.value = ''
  const id = roomId.value.trim()
  if (!id) {
    notice.value = '请输入房间 ID'
    return
  }
  history.replaceState(null, '', `?room=${encodeURIComponent(id)}`)
  await room.open(id)
}
function exit() {
  room.exit()
  roomId.value = ''
  history.replaceState(null, '', location.pathname)
}
function send() {
  room.chat(text.value)
  if (text.value.trim()) text.value = ''
}
function openReport(message: Chat) {
  reportedMessage.value = message
  reportCategory.value = 'ABUSE'
  reportDetail.value = ''
  reportFailure.value = ''
  reportDialog.value?.showModal()
}
async function submitReport() {
  const message = reportedMessage.value
  if (!message?.reportProof || reporting.value) return
  reporting.value = true
  reportFailure.value = ''
  try {
    const result = await api<{ status: string }>(`/rooms/${encodeURIComponent(message.roomId)}/chat-reports`, 'POST', {
      messageId: message.messageId, sessionId: message.sessionId, senderId: message.userId,
      text: message.text, sentAt: message.sentAt, proof: message.reportProof,
      category: reportCategory.value, detail: reportDetail.value.trim(),
    })
    reportedIds.value.add(message.messageId)
    notice.value = result.status === 'OPEN' ? '已收到举报，运营会查看。' : '这条弹幕已经处理。'
    reportDialog.value?.close()
  } catch (error) {
    reportFailure.value = error instanceof ApiError
      ? ({ REPORT_EXPIRED: '这条弹幕已超过举报时限。', INVALID_REPORT_PROOF: '弹幕凭证无法验证。',
          UNAUTHENTICATED: '登录已失效，请重新登录。' }[error.code] || error.message)
      : '举报发送失败，请重试。'
  } finally {
    reporting.value = false
  }
}
watch(() => [state.value.user?.userId, state.value.snapshot?.sessionId].join('/'), () => {
  reportedIds.value.clear()
  reportDialog.value?.close()
})
async function createRoom() {
  try {
    const created = await api<{ roomId: string }>('/rooms', 'POST', {
      title: title.value,
      coverUrl: null,
    })
    roomId.value = created.roomId
    title.value = ''
    await open()
    notice.value = `房间已创建：${created.roomId}`
  } catch (e) {
    explain(e)
  }
}
async function live(start: boolean) {
  try {
    const snap = state.value.snapshot!
    if (start) await api(`${roomPath()}/live-sessions`, 'POST', {})
    else
      await api(
        `${roomPath()}/live-sessions/${encodeURIComponent(snap.sessionId!)}`,
        'DELETE',
      )
    await room.open(snap.room.roomId)
    notice.value = start ? '已开播' : '已关播'
  } catch (e) {
    explain(e)
  }
}
async function moderation(action: 'mute' | 'unmute' | 'suspend' | 'unsuspend') {
  try {
    const base = roomPath()
    if (action === 'mute')
      await api(`${base}/mutes`, 'POST', {
        userId: targetUser.value,
        reason: reason.value,
        until: new Date(until.value).toISOString(),
      })
    if (action === 'unmute')
      await api(
        `${base}/mutes/${encodeURIComponent(targetUser.value)}`,
        'DELETE',
      )
    if (action === 'suspend')
      await api(`${base}/suspension`, 'PUT', { reason: reason.value })
    if (action === 'unsuspend') await api(`${base}/suspension`, 'DELETE')
    notice.value = '操作成功'
    if (action === 'suspend' || action === 'unsuspend')
      await room.open(roomId.value)
  } catch (e) {
    explain(e)
  }
}
watch(
  () => state.value.snapshot?.playbackUrl,
  async (url, _oldUrl, onCleanup) => {
    let active = true
    let instance: HlsInstance | null = null
    onCleanup(() => {
      active = false
      if (instance) {
        instance.destroy()
        if (hls.value === instance) hls.value = null
      }
    })
    hls.value?.destroy()
    hls.value = null
    playerError.value = ''
    await nextTick()
    if (!active) return
    const el = video.value
    if (!el) return
    el.pause()
    el.removeAttribute('src')
    el.load()
    if (!url) return
    if (typeof Hls !== 'undefined' && Hls.isSupported()) {
      instance = new Hls()
      hls.value = instance
      instance.on(Hls.Events.ERROR, (_event, data) => {
        if (active && data.fatal)
          playerError.value = '视频加载失败，请检查直播流或刷新房间'
      })
      instance.loadSource(url)
      instance.attachMedia(el)
    } else if (el.canPlayType('application/vnd.apple.mpegurl')) el.src = url
    else playerError.value = '当前浏览器不支持 HLS 播放'
  },
  { immediate: true },
)
onMounted(async () => {
  try {
    await room.probe()
  } catch {
    notice.value = '无法确认登录状态，请检查网络'
  }
  if (roomId.value) await room.open(roomId.value)
})
onBeforeUnmount(() => {
  room.dispose()
})
</script>
<template>
  <div class="shell">
    <header class="topbar">
      <div class="brand">
        <span class="brand-icon">▶</span>
        <div><strong>LiveStream</strong></div>
      </div>
      <div class="header-right">
        <span class="connection"
          ><i :class="{ connected: state.status === '已连接' }"></i
          >{{ state.status }}</span
        ><span v-if="state.user" class="user-pill">{{
          state.user.username
        }}</span
        ><button v-if="state.user" class="subtle" @click="logout">
          退出登录
        </button>
      </div>
    </header>
    <main class="layout">
      <section class="main-column">
        <div class="intro">
          <div>
            <h1>此刻，正在直播<span>。</span></h1>
            <p>进入房间，和大家一起观看、交流。</p>
          </div>
        </div>
        <form class="room-form panel" @submit.prevent="open">
          <label for="room-id">直播间 ID </label>
          <div class="room-input">
            <input
              id="room-id"
              v-model="roomId"
              placeholder="输入房间 ID"
              autocomplete="off"
            /><button class="primary" type="submit">进入房间</button
            ><button
              v-if="state.desired"
              class="secondary"
              type="button"
              @click="exit"
            >
              退出房间
            </button>
          </div>
        </form>
        <div class="player panel">
          <div class="player-top">
            <div>
              <span
                class="live-badge"
                :class="{ active: state.snapshot?.room.status === 'LIVE' }"
                ><i></i
                >{{
                  state.snapshot?.room.status === 'LIVE'
                    ? 'LIVE'
                    : state.snapshot?.room.status === 'SUSPENDED'
                      ? '已封停'
                      : 'OFFLINE'
                }}</span
              ><span class="room-name">{{
                state.snapshot?.room.title || '等待进入直播间'
              }}</span>
            </div>
            <span v-if="state.snapshot" class="count"
              >{{ state.snapshot.onlineCount }} 人在线</span
            >
          </div>
          <div class="screen">
            <video
              v-if="state.snapshot?.playbackUrl"
              :key="state.snapshot.playbackUrl"
              ref="video"
              controls
              playsinline
              aria-label="直播视频"
              @error="playerError = '视频加载失败，请检查直播流或刷新房间'"
            ></video>
            <div v-if="!state.snapshot?.playbackUrl" class="screen-empty">
              <div class="play-circle">▶</div>
              <strong>{{
                state.snapshot?.room.status === 'SUSPENDED'
                  ? '该房间暂不可用'
                  : state.snapshot
                    ? '主播暂未开播'
                    : '精彩即将开始'
              }}</strong
              ><span>{{
                state.snapshot
                  ? '直播状态更新后可重新进入房间'
                  : '输入房间 ID，加入直播'
              }}</span>
            </div>
          </div>
          <div class="player-bottom">
            <span>{{
              state.snapshot
                ? `房间 ${state.snapshot.room.roomId}`
                : '未进入房间'
            }}</span
            ><span v-if="playerError || state.snapshot?.playbackUrl">{{
              playerError || '请使用播放器控件开始观看'
            }}</span>
          </div>
        </div>
        <SalePanel :key="state.user?.userId || 'guest'" :user="state.user" />
        <GovernancePanel v-if="state.user && canSuspend" :key="state.user.userId + '-governance'"
          :administrator="state.user.roles.includes('ADMIN')" :user-id="state.user.userId" />
        <OperationsPanel
          v-if="state.user?.roles.some(role => role === 'OPERATOR' || role === 'ADMIN')"
          :key="state.user.userId + '-ops'"
          :administrator="state.user.roles.includes('ADMIN')"
        />
        <AgentPanel v-if="state.user && canSuspend" :key="state.user.userId + '-agent'" :user-id="state.user.userId" :administrator="state.user.roles.includes('ADMIN')" />
        <p v-if="!state.user" class="panel">登录后可以送礼物。</p>
        <WalletPanel
          v-if="state.user"
          :key="state.user.userId"
          :user="state.user"
          :snapshot="state.snapshot"
          :desired="state.desired"
        />
        <div v-if="canCreate || canManage" class="management panel">
          <div class="section-heading">
            <div><h2>直播管理</h2></div>
            <span>按账号权限操作</span>
          </div>
          <form
            v-if="canCreate"
            class="inline-form"
            @submit.prevent="createRoom"
          >
            <input
              v-model="title"
              aria-label="新房间标题"
              placeholder="新房间标题"
              required
            /><button class="secondary">创建房间</button>
          </form>
          <div v-if="owner" class="actions">
            <button
              class="secondary"
              :disabled="state.snapshot?.room.status !== 'OFFLINE'"
              @click="live(true)"
            >
              开始直播</button
            ><button
              class="secondary"
              :disabled="state.snapshot?.room.status !== 'LIVE'"
              @click="live(false)"
            >
              结束直播
            </button>
          </div>
          <details v-if="canManage && state.snapshot">
            <summary>房间管理与禁言</summary>
            <div class="moderation">
              <input
                v-model="targetUser"
                aria-label="目标用户 ID"
                placeholder="目标用户 ID"
              /><input
                v-model="until"
                aria-label="禁言截止时间"
                type="datetime-local"
              /><input
                v-model="reason"
                aria-label="管理理由"
                placeholder="管理理由"
              />
              <div class="actions">
                <button class="secondary" @click="moderation('mute')">
                  禁言用户</button
                ><button class="secondary" @click="moderation('unmute')">
                  解除禁言</button
                ><button
                  v-if="canSuspend"
                  class="secondary"
                  @click="moderation('suspend')"
                >
                  封停房间</button
                ><button
                  v-if="canSuspend"
                  class="secondary"
                  @click="moderation('unsuspend')"
                >
                  解除封停
                </button>
              </div>
            </div>
          </details>
        </div>
      </section>
      <aside class="side-column">
        <div v-if="!state.user" class="auth panel">
          <div class="section-heading">
            <div>
              <h2>{{ authMode === 'login' ? '欢迎回来' : '创建账号' }}</h2>
            </div>
          </div>
          <p>登录后即可参与直播间互动。</p>
          <form @submit.prevent="auth">
            <label for="username">用户名</label
            ><input
              id="username"
              v-model="username"
              minlength="3"
              maxlength="32"
              autocomplete="username"
              required
              placeholder="输入用户名"
            /><label for="password">密码</label
            ><input
              id="password"
              v-model="password"
              type="password"
              minlength="8"
              maxlength="128"
              :autocomplete="
                authMode === 'login' ? 'current-password' : 'new-password'
              "
              required
              placeholder="至少 8 位"
            /><button class="primary full">
              {{ authMode === 'login' ? '登录' : '注册' }}
            </button>
          </form>
          <button
            class="text-button"
            @click="authMode = authMode === 'login' ? 'register' : 'login'"
          >
            {{
              authMode === 'login'
                ? '还没有账号？立即注册'
                : '已有账号？返回登录'
            }}
          </button>
        </div>
        <div class="chat panel">
          <div class="chat-heading">
            <div><h2>直播互动</h2></div>
          </div>
          <div class="messages" aria-label="聊天消息" aria-live="polite">
            <div v-if="!state.messages.length" class="chat-empty">
              <strong>这里还很安静</strong>
              <p>说点什么，开启对话吧</p>
            </div>
            <div
              v-for="message in state.messages"
              :key="message.messageId"
              class="message"
            >
              <div class="avatar">
                {{ message.userId.slice(0, 1).toUpperCase() }}
              </div>
              <div class="message-body">
                <strong>{{ message.userId }}</strong>
                <p>{{ message.text }}</p>
              </div>
              <button v-if="state.user && state.user.userId !== message.userId && message.reportProof"
                class="message-report text-button" type="button" :disabled="reportedIds.has(message.messageId)"
                @click="openReport(message)">{{ reportedIds.has(message.messageId) ? '已举报' : '举报弹幕' }}</button>
            </div>
          </div>
          <dialog ref="reportDialog" class="report-dialog" aria-labelledby="report-title" @cancel="reporting && $event.preventDefault()">
            <form v-if="reportedMessage" @submit.prevent="submitReport">
              <h2 id="report-title">举报弹幕</h2>
              <blockquote>{{ reportedMessage.text }}</blockquote>
              <label>举报原因 <select v-model="reportCategory"><option value="ABUSE">辱骂骚扰</option>
                <option value="SPAM">广告刷屏</option><option value="OTHER">其他</option></select></label>
              <label>补充说明（选填） <textarea v-model="reportDetail" maxlength="200" rows="3" /></label>
              <p v-if="reportFailure" class="governance-error" role="alert">{{ reportFailure }}</p>
              <div class="actions"><button class="primary" :disabled="reporting">提交举报</button>
                <button type="button" class="secondary" :disabled="reporting" @click="reportDialog?.close()">取消</button></div>
            </form>
          </dialog>
          <div
            v-if="state.gifts.length"
            class="gift-feed"
            aria-label="礼物展示"
            aria-live="polite"
          >
            <p v-for="gift in state.gifts" :key="gift.eventId">
              {{ gift.senderId }} 送出 {{ gift.giftId }} ×
              {{ gift.quantity }}（{{ gift.totalCoins }} 币）
            </p>
          </div>
          <div v-if="state.notice || notice" class="notice" role="status">
            {{ state.notice || notice }}
          </div>
          <button
            v-if="state.status === '连接失败，请手动重试'"
            class="text-button"
            @click="room.retry()"
          >
            重新连接
          </button>
          <form class="chat-form" @submit.prevent="send">
            <input
              :disabled="!state.user"
              v-model="text"
              aria-label="聊天内容"
              placeholder="发送一条友善的消息…"
            /><button class="send" :disabled="!state.user" aria-label="发送消息">↑</button>
          </form>
          <p class="chat-hint">{{ state.user ? '请友善交流 · 消息仅在当前直播中可见' : '登录后可以发送弹幕' }}</p>
        </div>
      </aside>
    </main>
  </div>
</template>
<style src="./style.css"></style>
