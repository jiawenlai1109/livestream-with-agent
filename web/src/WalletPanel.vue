<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, ApiError, feedback, type Snapshot, type User } from './controller'
const props = defineProps<{
  user: User
  snapshot: Snapshot | null
  desired: string
}>()
type Coupon = {
  couponId: string
  type: string
  status: string
  expiresAt: string | null
}
type Quote = {
  originalAmountFen: number
  discountFen: number
  payableAmountFen: number
  creditedCoins: number
  currency: string
  couponId: string | null
}
type Order = Quote & { orderId: string; status: string }
type Gift = {
  giftId: string
  name: string
  unitCoins: number
  priceVersion: string
}
type Ledger = {
  entryId: string
  type: string
  deltaCoins: number
  balanceCoins: number
  createdAt: string
}
type Income = { orderId: string; amountCoins: number; netCoins?: number; reversalCoins?: number; createdAt: string }
const balance = ref<number | null>(null),
  coupons = ref<Coupon[]>([]),
  catalog = ref<Gift[]>([])
const daily = ref<{
  businessDate: string
  remaining: number
  claimedCouponId: string | null
  expiresAt: string
} | null>(null)
const ledger = ref<Ledger[]>([]),
  income = ref<Income[]>([]),
  offset = ref(0),
  incomeOffset = ref(0)
const lookupId = ref('')
const amount = ref('60.00'),
  selectedCoupon = ref(''),
  selectedGift = ref(''),
  quantity = ref(1)
const quote = ref<Quote | null>(null),
  order = ref<Order | null>(null),
  message = ref('')
const busy = ref(false),
  giftBusy = ref(false)
let active = true,
  loadSeq = 0,
  quoteSeq = 0,
  roomEpoch = 0
const rechargeKeys = new Map<string, string>()
const rechargeQuotes = new Map<string, Quote>()
const giftKeys = ref(new Map<string, string>())
const pendingGift = ref(new Set<string>())
const pendingRecharge = ref(new Set<string>())
const key = () => globalThis.crypto.randomUUID()
const fen = computed(() => {
  const m = /^(\d+)(?:\.(\d{1,2}))?$/.exec(amount.value)
  return m ? Number(m[1]) * 100 + Number((m[2] || '').padEnd(2, '0')) : NaN
})
const validAmount = computed(
  () =>
    Number.isSafeInteger(fen.value) &&
    fen.value >= 10 &&
    fen.value <= 10000000 &&
    fen.value % 10 === 0,
)
const available = computed(() =>
  coupons.value.filter((c) => c.status === 'AVAILABLE'),
)
const selectedCouponUnavailable = computed(
  () =>
    selectedCoupon.value !== '' &&
    !available.value.some((coupon) => coupon.couponId === selectedCoupon.value),
)
const selectedCouponPending = computed(() =>
  Array.from(pendingRecharge.value).some(
    (signature) =>
      rechargeQuotes.get(signature)?.couponId === selectedCoupon.value,
  ),
)
const money = (value: number) => (value / 100).toFixed(2)
const time = (value: string) =>
  new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai',
    dateStyle: 'medium',
    timeStyle: 'medium',
  }).format(new Date(value)) + '（北京时间）'
const ledgerTypes: Record<string, string> = { RECHARGE: '充值', GIFT: '打赏', GIFT_REFUND: '打赏退款' }
const selectedGiftItem = computed(() =>
  catalog.value.find((g) => g.giftId === selectedGift.value),
)
const validQuantity = computed(
  () =>
    Number.isInteger(quantity.value) &&
    quantity.value >= 1 &&
    quantity.value <= 100,
)
const giftBody = computed(() =>
  props.snapshot?.sessionId && selectedGiftItem.value
    ? {
        roomId: props.snapshot.room.roomId,
        sessionId: props.snapshot.sessionId,
        giftId: selectedGiftItem.value.giftId,
        quantity: quantity.value,
        priceVersion: selectedGiftItem.value.priceVersion,
      }
    : null,
)
const giftPending = computed(
  () => giftBody.value && pendingGift.value.has(JSON.stringify(giftBody.value)),
)
const rechargePending = computed(() =>
  pendingRecharge.value.has(
    JSON.stringify({
      originalAmountFen: fen.value,
      ...(selectedCoupon.value ? { couponId: selectedCoupon.value } : {}),
    }),
  ),
)
const couponName = (c: Coupon) =>
  c.type === 'DAILY_50'
    ? '每日五折券'
    : c.type === 'WELCOME_20'
      ? '新人八折券'
      : c.type
const statuses: Record<string, string> = {
  AVAILABLE: '可用',
  RESERVED: '已占用',
  REDEEMED: '已使用',
  EXPIRED: '已过期',
  PENDING_PAYMENT: '待支付',
  PAID: '已支付',
  CLOSED: '已关闭',
}
function error(e: unknown) {
  message.value =
    e instanceof ApiError
      ? feedback[e.code] ||
        {
          COUPON_SOLD_OUT: '今日券已领完',
          COUPON_EXPIRED: '优惠券已过期，请重新选择',
          COUPON_UNAVAILABLE: '优惠券不可用，请重新选择',
          PRICE_CHANGED: '礼物价格已变化，请刷新目录',
          INSUFFICIENT_BALANCE: '余额不足，请先充值',
          GIFT_UNAVAILABLE: '礼物已下架',
        }[e.code] ||
        e.message
      : '请求未完成，请检查网络后重试'
}
async function refresh() {
  const seq = ++loadSeq
  const jobs = await Promise.allSettled([
    api<{ balanceCoins: number }>('/wallet'),
    api<{ items: Coupon[] }>('/coupons'),
    api<typeof daily.value>('/coupons/daily'),
    api<{ items: Gift[] }>('/gift-catalog'),
    api<{ items: Ledger[] }>(`/wallet/ledger?limit=20&offset=${offset.value}`),
    ...(props.user.roles.includes('HOST')
      ? [
          api<{ items: Income[] }>(
            `/anchor/income?limit=20&offset=${incomeOffset.value}`,
          ),
        ]
      : []),
  ])
  if (!active || seq !== loadSeq) return
  if (jobs[0].status === 'fulfilled') balance.value = jobs[0].value.balanceCoins
  if (jobs[1].status === 'fulfilled') {
    coupons.value = jobs[1].value.items
    if (selectedCouponUnavailable.value && !selectedCouponPending.value)
      selectedCoupon.value = ''
  }
  if (jobs[2].status === 'fulfilled') daily.value = jobs[2].value
  if (jobs[3].status === 'fulfilled') {
    catalog.value = jobs[3].value.items
    if (!catalog.value.some((g) => g.giftId === selectedGift.value))
      selectedGift.value = catalog.value[0]?.giftId || ''
  }
  if (jobs[4].status === 'fulfilled') ledger.value = jobs[4].value.items
  if (jobs[5]?.status === 'fulfilled') income.value = jobs[5].value.items
  if (jobs.some((j) => j.status === 'rejected'))
    message.value = '部分钱包信息加载失败，请刷新重试'
}
function pageLedger(delta: number) {
  offset.value += delta
  void refresh()
}
function pageIncome(delta: number) {
  incomeOffset.value += delta
  void refresh()
}
async function claim() {
  if (busy.value) return
  busy.value = true
  try {
    await api('/coupons/daily/claim', 'POST')
    if (active) {
      message.value = '领取成功'
      await refresh()
    }
  } catch (e) {
    if (active) error(e)
  } finally {
    if (active) busy.value = false
  }
}
async function getQuote() {
  if (!validAmount.value || busy.value) {
    if (!validAmount.value)
      message.value = '请输入 0.10 至 100000.00 元，且以 0.10 元为单位'
    return
  }
  const seq = ++quoteSeq,
    body = {
      originalAmountFen: fen.value,
      ...(selectedCoupon.value ? { couponId: selectedCoupon.value } : {}),
    }
  busy.value = true
  quote.value = null
  try {
    const result = await api<Quote>('/recharges/quote', 'POST', body)
    if (active && seq === quoteSeq) {
      quote.value = result
      message.value = '请核对实付金额后创建订单'
    }
  } catch (e) {
    if (active && seq === quoteSeq) error(e)
  } finally {
    if (active) busy.value = false
  }
}
watch([amount, selectedCoupon], () => {
  quoteSeq++
  quote.value = null
})
async function createRecharge() {
  if (!quote.value || busy.value) return
  const body = {
    originalAmountFen: fen.value,
    ...(selectedCoupon.value ? { couponId: selectedCoupon.value } : {}),
  }
  const signature = JSON.stringify(body),
    attemptKey = rechargeKeys.get(signature) || key()
  rechargeKeys.set(signature, attemptKey)
  rechargeQuotes.set(signature, quote.value)
  busy.value = true
  try {
    const result = await api<Order>('/recharges', 'POST', body, attemptKey)
    if (active) {
      order.value = result
      lookupId.value = result.orderId
      quote.value = null
      rechargeKeys.delete(signature)
      rechargeQuotes.delete(signature)
      pendingRecharge.value.delete(signature)
      message.value = '订单已创建，请核对订单实付金额后模拟支付'
      await refresh()
    }
  } catch (e) {
    if (active) {
      error(e)
      if (e instanceof ApiError && e.status < 500) {
        rechargeKeys.delete(signature)
        rechargeQuotes.delete(signature)
        pendingRecharge.value.delete(signature)
        quote.value = null
      } else {
        pendingRecharge.value.add(signature)
        message.value = '充值订单结果待确认，请用相同参数重试'
      }
    }
  } finally {
    if (active) busy.value = false
  }
}
function retryRecharge() {
  const signature = JSON.stringify({
    originalAmountFen: fen.value,
    ...(selectedCoupon.value ? { couponId: selectedCoupon.value } : {}),
  })
  const oldQuote = rechargeQuotes.get(signature)
  if (oldQuote && pendingRecharge.value.has(signature)) {
    quote.value = oldQuote
    void createRecharge()
  }
}
async function lookupOrder() {
  if (!lookupId.value.trim() || busy.value) return
  busy.value = true
  try {
    const result = await api<Order>(
      `/recharges/${encodeURIComponent(lookupId.value.trim())}`,
    )
    if (active) {
      order.value = result
      message.value = '已读取订单状态'
    }
  } catch (e) {
    if (active) error(e)
  } finally {
    if (active) busy.value = false
  }
}
async function checkOrder(pay = false) {
  if (!order.value || busy.value) return
  const id = order.value.orderId
  busy.value = true
  try {
    if (pay)
      await api(
        `/recharges/${encodeURIComponent(id)}/simulate-payment`,
        'POST',
        {},
      )
    const result = await api<Order>(`/recharges/${encodeURIComponent(id)}`)
    if (active) {
      order.value = result
      message.value =
        result.status === 'PAID'
          ? '充值已到账'
          : `订单状态：${statuses[result.status] || result.status}`
      await refresh()
    }
  } catch (e) {
    if (active) {
      error(e)
      message.value += '；可查询订单状态后重试'
    }
  } finally {
    if (active) busy.value = false
  }
}
async function sendGift() {
  const snap = props.snapshot,
    body = giftBody.value
  if (giftBusy.value) return
  if (!validQuantity.value) {
    message.value = '请输入 1 到 100 的整数数量'
    return
  }
  if (
    !snap?.sessionId ||
    snap.room.roomId !== props.desired ||
    snap.room.status !== 'LIVE' ||
    !body
  ) {
    message.value = '请先进入正在直播的房间并选择礼物'
    return
  }
  const epoch = roomEpoch,
    signature = JSON.stringify(body)
  const attemptKey = giftKeys.value.get(signature) || key()
  giftKeys.value.set(signature, attemptKey)
  giftBusy.value = true
  try {
    await api('/gifts', 'POST', body, attemptKey)
    giftKeys.value.delete(signature)
    pendingGift.value.delete(signature)
    if (
      active &&
      epoch === roomEpoch &&
      props.snapshot?.sessionId === body.sessionId &&
      props.desired === body.roomId
    ) {
      message.value = '打赏成功，礼物将在直播间展示'
      await refresh()
    }
  } catch (e) {
    if (e instanceof ApiError && e.status < 500) {
      giftKeys.value.delete(signature)
      pendingGift.value.delete(signature)
    } else pendingGift.value.add(signature)
    if (
      active &&
      epoch === roomEpoch &&
      props.snapshot?.sessionId === body.sessionId &&
      props.desired === body.roomId
    ) {
      if (e instanceof ApiError && e.status < 500) error(e)
      else message.value = '打赏结果待确认，使用相同选择重试可查询原结果'
      await refresh()
      if (e instanceof ApiError && e.code === 'PRICE_CHANGED')
        message.value = '礼物价格已变化，请核对刷新后的总价，再次确认打赏'
    }
  } finally {
    if (active) giftBusy.value = false
  }
}
watch(
  [() => props.desired, () => props.snapshot?.sessionId],
  () => {
    roomEpoch++
    message.value = ''
  },
  { flush: 'sync' },
)
onMounted(refresh)
onBeforeUnmount(() => {
  active = false
  loadSeq++
  quoteSeq++
})
</script>
<template>
  <section class="wallet panel" aria-label="钱包与礼物">
    <div class="section-heading">
      <div>
        <h2>钱包与礼物</h2>
        <p>
          余额
          <strong>{{ balance === null ? '加载中…' : `${balance} 币` }}</strong>
        </p>
      </div>
      <button class="secondary" @click="refresh">刷新</button>
    </div>
    <p v-if="message" class="wallet-notice" role="status">{{ message }}</p>
    <div class="wallet-grid">
      <section>
        <h3>充值</h3>
        <p class="hint">1 元 = 10 币，按充值原价发放。五折券最高减免 50 元。</p>
        <label for="recharge-amount">充值原价（元）</label>
        <input
          id="recharge-amount"
          v-model="amount"
          :disabled="busy"
          inputmode="decimal"
          autocomplete="off"
        />
        <label for="coupon-select">选择优惠券</label>
        <select id="coupon-select" v-model="selectedCoupon" :disabled="busy">
          <option value="">不使用优惠券</option>
          <option
            v-if="selectedCouponUnavailable && selectedCouponPending"
            :value="selectedCoupon"
          >
            待确认订单所用券
          </option>
          <option v-for="c in available" :key="c.couponId" :value="c.couponId">
            {{ couponName(c) }} · {{ c.couponId }}
          </option>
        </select>
        <p v-if="rechargePending" class="hint" role="status">
          该充值订单结果待确认。<button
            class="secondary"
            :disabled="busy"
            @click="retryRecharge"
          >
            重试原订单
          </button>
        </p>
        <div class="actions">
          <button class="secondary" :disabled="busy" @click="getQuote">
            试算
          </button>
          <button
            class="primary"
            :disabled="busy || !quote"
            @click="createRecharge"
          >
            创建充值订单
          </button>
        </div>
        <div v-if="quote" class="quote">
          原价 ¥{{ money(quote.originalAmountFen) }} · 减免 ¥{{
            money(quote.discountFen)
          }}<br />
          <strong>实付 ¥{{ money(quote.payableAmountFen) }}</strong> · 到账
          {{ quote.creditedCoins }} 币
        </div>
        <label for="order-lookup">查询充值订单 ID</label>
        <div class="inline-form">
          <input id="order-lookup" v-model="lookupId" autocomplete="off" />
          <button
            class="secondary"
            :disabled="busy || !lookupId.trim()"
            @click="lookupOrder"
          >
            查询
          </button>
        </div>
        <div v-if="order" class="quote">
          <strong>订单 {{ order.orderId }}</strong>
          <br />{{ statuses[order.status] || `未知状态（${order.status}）` }} ·
          实付 ¥{{ money(order.payableAmountFen) }} · 到账
          {{ order.creditedCoins }} 币
          <div class="actions">
            <button
              v-if="order.status === 'PENDING_PAYMENT'"
              class="primary"
              :disabled="busy"
              @click="checkOrder(true)"
            >
              确认模拟支付
            </button>
            <button class="secondary" :disabled="busy" @click="checkOrder()">
              查询订单状态
            </button>
          </div>
        </div>
      </section>
      <section>
        <h3>每日五折券</h3>
        <p v-if="daily" class="hint">
          {{ daily.businessDate }} · 剩余 {{ daily.remaining }} 张 · 有效至
          {{ time(daily.expiresAt) }}
        </p>
        <p v-else class="hint">今日额度暂不可用</p>
        <button class="secondary" :disabled="busy || !daily" @click="claim">
          {{ daily?.claimedCouponId ? '查看今日已领取' : '领取今日五折券' }}
        </button>
        <h3>我的优惠券</h3>
        <p v-if="!coupons.length" class="hint">暂无优惠券</p>
        <ul class="wallet-list">
          <li v-for="c in coupons" :key="c.couponId">
            {{ couponName(c) }} ·
            {{ statuses[c.status] || `未知状态（${c.status}）` }}<br />
            <small>{{
              c.expiresAt ? `有效至 ${time(c.expiresAt)}` : '有效期未设置'
            }}</small>
          </li>
        </ul>
      </section>
      <section>
        <h3>送礼物</h3>
        <p class="hint">礼物仅送给当前直播会话。</p>
        <label for="gift-select">礼物</label>
        <select id="gift-select" v-model="selectedGift">
          <option v-for="g in catalog" :key="g.giftId" :value="g.giftId">
            {{ g.name }} · {{ g.unitCoins }} 币
          </option>
        </select>
        <label for="gift-count">数量（1–100）</label>
        <input
          id="gift-count"
          v-model.number="quantity"
          type="number"
          min="1"
          max="100"
          step="1"
        />
        <p v-if="!validQuantity" class="wallet-notice" role="status">
          请输入 1 到 100 的整数数量。
        </p>
        <p v-if="validQuantity && selectedGiftItem" class="hint">
          打赏总价：<strong
            >{{ selectedGiftItem.unitCoins * quantity }} 币</strong
          >
        </p>
        <p v-if="giftPending" class="wallet-notice" role="status">
          此打赏结果待确认，使用相同选择重试可查询原结果。
        </p>
        <div class="actions">
          <button
            class="primary"
            :disabled="
              giftBusy ||
              !snapshot?.sessionId ||
              snapshot.room.status !== 'LIVE' ||
              !selectedGift
            "
            @click="sendGift"
          >
            {{ giftBusy ? '发送中…' : '确认打赏' }}
          </button>
        </div>
      </section>
      <section>
        <h3>账户流水</h3>
        <p v-if="!ledger.length" class="hint">暂无流水</p>
        <ul class="wallet-list">
          <li v-for="entry in ledger" :key="entry.entryId">
            {{ ledgerTypes[entry.type] || `其他流水（${entry.type}）` }} ·
            {{ entry.deltaCoins > 0 ? '+' : '' }}{{ entry.deltaCoins }} 币<br />
            <small
              >余额 {{ entry.balanceCoins }} 币 ·
              {{ time(entry.createdAt) }}</small
            >
          </li>
        </ul>
        <div class="actions">
          <button
            class="secondary"
            :disabled="offset === 0"
            @click="pageLedger(-20)"
          >
            上一页
          </button>
          <button
            class="secondary"
            :disabled="ledger.length < 20"
            @click="pageLedger(20)"
          >
            下一页
          </button>
        </div>
      </section>
      <section v-if="user.roles.includes('HOST')">
        <h3>主播收益</h3>
        <p v-if="!income.length" class="hint">暂无收益</p>
        <ul class="wallet-list">
          <li v-for="item in income" :key="item.orderId">
            {{ item.netCoins ?? item.amountCoins }} 币 · {{ time(item.createdAt) }}<br />
            <span v-if="item.reversalCoins">退款冲销 {{ -item.reversalCoins }} 币<br /></span>
            <small>{{ item.orderId }}</small>
          </li>
        </ul>
        <div class="actions">
          <button
            class="secondary"
            :disabled="incomeOffset === 0"
            @click="pageIncome(-20)"
          >
            上一页
          </button>
          <button
            class="secondary"
            :disabled="income.length < 20"
            @click="pageIncome(20)"
          >
            下一页
          </button>
        </div>
      </section>
    </div>
  </section>
</template>
