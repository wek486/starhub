<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'
import { api } from '../auth'
import { CAMPAIGN_STATE, day, reason, shopPath, type Report, type Shop } from './types'

echarts.use([BarChart, GridComponent, TooltipComponent, MarkLineComponent, SVGRenderer])

// Manager-only daily report. One series (redemptions per shop-calendar day): one hue, no legend,
// thin columns from one baseline, dashed average line, hover tooltip, and the same numbers as a table.
const props = defineProps<{ shop: Shop }>()
const from = ref(day(-13)),
  to = ref(day())
const report = ref<Report>()
const busy = ref(false),
  error = ref('')
const el = ref<HTMLDivElement>()
let chart: echarts.ECharts | undefined
const average = computed(() => (report.value && report.value.days.length ? report.value.redeemed / report.value.days.length : 0))
const peak = computed(() => report.value?.days.reduce((a, b) => (b.redeemed > a.redeemed ? b : a), report.value.days[0]))

function draw() {
  if (!el.value || !report.value) return
  chart ??= echarts.init(el.value, undefined, { renderer: 'svg' })
  const r = report.value
  chart.setOption(
    {
      animation: false,
      grid: { left: 36, right: 64, top: 16, bottom: 28 },
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: 'rgba(35,91,229,0.06)' } },
        formatter: (p: { name: string; value: number }[]) => `${p[0].name}<br/>核销 <b>${p[0].value}</b> 笔`,
      },
      xAxis: {
        type: 'category',
        data: r.days.map((d) => d.date.slice(5)),
        axisTick: { show: false },
        axisLine: { lineStyle: { color: '#ccd6e6' } },
        axisLabel: { color: '#586982', hideOverlap: true },
      },
      yAxis: {
        type: 'value',
        minInterval: 1,
        splitLine: { lineStyle: { color: '#eef1f6' } },
        axisLabel: { color: '#586982' },
      },
      series: [
        {
          type: 'bar',
          name: '核销笔数',
          data: r.days.map((d) => d.redeemed),
          barMaxWidth: 24,
          itemStyle: { color: '#235be5', borderRadius: [4, 4, 0, 0] },
          emphasis: { itemStyle: { color: '#1b47b5' } },
          markLine: {
            silent: true,
            symbol: 'none',
            lineStyle: { type: [6, 4], width: 1.5, color: '#586982' },
            label: { formatter: `日均 ${average.value.toFixed(1)}`, color: '#586982', position: 'end' },
            data: [{ yAxis: Number(average.value.toFixed(2)) }],
          },
        },
      ],
    },
    true,
  )
}

async function load() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    report.value = await api<Report>(shopPath(props.shop, `/report?from=${from.value}&to=${to.value}`))
    await nextTick()
    draw()
  } catch (e) {
    error.value = reason(e, '报表加载失败，请稍后重试。')
  } finally {
    busy.value = false
  }
}
const resize = () => chart?.resize()
watch(() => props.shop.shopId, load)
onMounted(() => {
  load()
  window.addEventListener('resize', resize)
})
onUnmounted(() => {
  window.removeEventListener('resize', resize)
  chart?.dispose()
})
const rate = (c: { claimed: number; redeemed: number }) => (c.claimed ? Math.round((c.redeemed / c.claimed) * 100) + '%' : '—')
</script>

<template>
  <section class="desk-card">
    <form class="range" @submit.prevent="load">
      <label>从<input v-model="from" type="date" data-test="report-from" /></label>
      <label>到<input v-model="to" type="date" data-test="report-to" /></label>
      <button class="primary" :disabled="busy">查询</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="report">
      <div class="tiles">
        <div><small>合计核销</small><b data-test="report-total">{{ report.redeemed }}</b><small>笔</small></div>
        <div><small>日均</small><b>{{ average.toFixed(1) }}</b><small>笔</small></div>
        <div><small>最多的一天</small><b>{{ peak?.redeemed ?? 0 }}</b><small>{{ peak?.date ?? '' }}</small></div>
      </div>
      <h3>每日核销（{{ report.timezone }} 日历日）</h3>
      <div ref="el" class="chart" role="img" :aria-label="`${report.from} 至 ${report.to} 每日核销笔数柱状图，合计 ${report.redeemed} 笔`"></div>
      <details>
        <summary>表格查看</summary>
        <table class="ledger">
          <thead><tr><th>日期</th><th>核销笔数</th></tr></thead>
          <tbody><tr v-for="d in report.days" :key="d.date" data-test="report-day"><td>{{ d.date }}</td><td>{{ d.redeemed }}</td></tr></tbody>
        </table>
      </details>
      <div class="two">
        <div>
          <h3>店员核销</h3>
          <table class="ledger">
            <tbody>
              <tr v-for="s in report.staff" :key="s.userId"><td>{{ s.name || '#' + s.userId }}</td><td>{{ s.redeemed }} 笔</td></tr>
              <tr v-if="!report.staff.length"><td class="muted">暂无</td></tr>
            </tbody>
          </table>
        </div>
        <div>
          <h3>活动转化（全部时间）</h3>
          <table class="ledger">
            <thead><tr><th>活动</th><th>领取 / 总量</th><th>核销</th><th>核销率</th></tr></thead>
            <tbody>
              <tr v-for="c in report.campaigns" :key="c.campaignId">
                <td>{{ c.title }} <small class="muted">{{ CAMPAIGN_STATE[c.state] }}</small></td>
                <td>{{ c.claimed }} / {{ c.total }}</td>
                <td>{{ c.redeemed }}</td>
                <td>{{ rate(c) }}</td>
              </tr>
              <tr v-if="!report.campaigns.length"><td colspan="4" class="muted">还没有活动</td></tr>
            </tbody>
          </table>
        </div>
      </div>
    </template>
  </section>
</template>
