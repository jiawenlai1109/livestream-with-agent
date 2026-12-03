<script setup lang="ts">
import { computed, ref } from 'vue'
import { dispatchTimeline, executionCounts } from './agentExecution'

const props = defineProps<{
  summary?: Record<string, unknown>
  events: unknown[]
  terminal: boolean
  available: boolean
  more: boolean
  loading: boolean
}>()
const emit = defineEmits<{ more: [] }>()
const show = ref<'all' | 'tool' | 'model' | 'failure'>('all')
const counts = computed(() => executionCounts(props.summary))
const rows = computed(() => dispatchTimeline(props.events, props.terminal))
const displayed = computed(() => rows.value.filter(row => {
  if (show.value === 'all') return true
  if (show.value === 'failure') return ['失败', '证据有限', '跳过', '已降级', '未记录结果'].includes(row.outcome)
  return show.value === row.category || (show.value === 'model' && row.name === '模型阶段结束')
}))
const segments = computed(() => [
  { label: '成功', value: counts.value.success, color: '#427354' },
  { label: '证据有限', value: counts.value.partial, color: '#b4802c' },
  { label: '失败', value: counts.value.failures, color: '#af4b3d' },
  { label: '未结束', value: counts.value.unfinished, color: '#839189' },
])
</script>

<template>
  <section class="dispatch" aria-label="调度过程">
    <h4>调度过程</h4>
    <div v-if="summary" class="dispatch-stats">
      <div><span>工具调用</span><strong>{{ counts.tools }}</strong><small>{{ counts.distinct }} 种，含 {{ counts.followUps }} 次补查</small></div>
      <div><span>工具失败</span><strong>{{ counts.failures }}</strong><small>另有 {{ counts.skipped }} 次跳过</small></div>
      <div><span>模型请求</span><strong>{{ counts.model }}</strong><small>成功 {{ counts.modelSuccess }} · 失败 {{ counts.modelFailures }}<template v-if="counts.modelUnfinished"> · 未结束 {{ counts.modelUnfinished }}</template></small></div>
    </div>
    <div v-if="summary && counts.tools" class="dispatch-distribution">
      <div class="dispatch-bar" aria-hidden="true">
        <div v-for="segment in segments" :key="segment.label" :style="{flex: segment.value, background: segment.color}" />
      </div>
      <ul class="dispatch-legend">
        <li v-for="segment in segments" :key="segment.label"><i :style="{background: segment.color}" />{{ segment.label }} {{ segment.value }}</li>
      </ul>
    </div>
    <p v-if="!available" class="dispatch-note">运行记录暂不可用。</p>
    <div v-else class="dispatch-list">
      <label>显示 <select v-model="show"><option value="all">全部步骤</option><option value="tool">工具</option><option value="model">模型</option><option value="failure">失败和未完成</option></select></label>
      <ol v-if="displayed.length" class="dispatch-timeline">
        <li v-for="step in displayed" :key="step.id" class="dispatch-step">
          <div class="dispatch-step__top">
            <strong>{{ step.name }}</strong>
            <span :class="{'dispatch-error': step.outcome === '失败' || step.outcome === '已降级'}">{{ step.outcome }} <template v-if="step.elapsed">· {{ step.elapsed }}</template></span>
          </div>
          <p v-if="step.phase || step.info">{{ [step.phase, step.info].filter(Boolean).join(' · ') }}</p>
          <time v-if="step.timestamp">{{ step.timestamp }}</time>
        </li>
      </ol>
      <p v-else class="dispatch-note">当前没有符合筛选条件的运行记录。</p>
      <button v-if="more" type="button" class="secondary" :disabled="loading" @click="emit('more')">加载更多运行记录</button>
    </div>
  </section>
</template>

<style scoped>
.dispatch {
  padding: 1rem; border: 1px solid #dce4da; border-radius: 10px; background: #fff; min-width: 0;
}
.dispatch h4 { margin: 0 0 .75rem; font-size: 1rem; }
.dispatch-stats { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(100%, 9.5rem),1fr)); gap: .5rem; }
.dispatch-stats > div { display: grid; padding: .55rem .65rem; border-radius: 6px; background: #f3f7f1; }
.dispatch-stats strong { font-size: 1.5rem; color: #244738; }
.dispatch-stats span, .dispatch-stats small, .dispatch-note { color: #52625a; font-size: .83rem; }
.dispatch-distribution, .dispatch-list { margin-top: .75rem; }
.dispatch-bar { display: flex; height: .55rem; border-radius: 6px; overflow: hidden; gap: 1px; }
.dispatch-bar > div { min-width: 0; }
.dispatch-legend { display: flex; flex-wrap: wrap; gap: .35rem .8rem; padding: 0; list-style: none; font-size: .8rem; }
.dispatch-legend i { display: inline-block; width: .55rem; height: .55rem; border-radius: 2px; margin-right: .25rem; }
.dispatch-list select { margin-left: .3rem; }
.dispatch-timeline { display: grid; padding: 0; list-style: none; margin: .65rem 0; }
.dispatch-step { border-top: 1px solid #e1e7df; padding: .55rem 0; }
.dispatch-step__top { display: flex; flex-wrap: wrap; gap: .3rem .75rem; justify-content: space-between; }
.dispatch-step__top span, .dispatch-step p, .dispatch-step time { font-size: .83rem; color: #52625a; }
.dispatch-step__top .dispatch-error { color: #9b372b; }
.dispatch-step p { margin: .3rem 0 .15rem; }
</style>

