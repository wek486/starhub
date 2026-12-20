<script setup lang="ts">
import { ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { api } from '../../api'
import { toast, when } from '../../format'
import DishImage from './DishImage.vue'

type Review = { stars:number; comment:string; created:string }
const title=ref(''), item=ref(0), order=ref(''), shop=ref('')
const stars=ref(0), comment=ref(''), busy=ref(false), error=ref('')
const rows=ref<Review[]>([])
const summary=ref('')
const base='/marketing/dining'
async function load() {
  busy.value=true
  error.value=''
  try {
    if (item.value===-1) {
      const data=await api<{average:number;count:number;reviews:{stars:number;comment:string}[]}>(base+'/runner-reviews')
      summary.value=data.count?data.average.toFixed(1)+' 分 · 共 '+data.count+' 条评价':'暂无评分'
      rows.value=data.reviews.map(r=>({...r,created:''}))
    } else rows.value=await api<Review[]>(base+'/reviews?shop='+shop.value+'&item='+item.value)
  } catch(e) { error.value=(e as Error).message }
  finally { busy.value=false }
}
onLoad(q=>{
  title.value=q?.name || ''
  item.value=Number(q?.item)
  shop.value=q?.shop || ''
  order.value=q?.order || ''
  if (!order.value) load()
})
async function submit() {
  if (!stars.value || busy.value) return
  busy.value=true
  try {
    const feedback={stars:stars.value,comment:comment.value}
    const url=base+'/orders/'+encodeURIComponent(order.value)
    if (item.value===-1) await api(url+'/runner-review',{body:feedback})
    else await api(url+'/reviews',{body:{...feedback,item:item.value}})
    uni.navigateBack({success:()=>toast('评价已发布')})
  } catch(e) { error.value=(e as Error).message }
  finally { busy.value=false }
}
</script>

<template>
  <view class="wrap">
    <view class="card">
      <view v-if="item>0 && !order" class="cover"><DishImage :id="item" /></view>
      <view class="title">{{ title }}</view>
      <view class="muted">{{ item===-1?'配送评价':item?'商品评价':'门店评价' }} · {{ order?'仅限已完成订单':'最近 30 条' }}</view>
      <view v-if="summary" class="selected">{{ summary }}</view>
      <template v-if="order">
        <view class="row stars">
          <button v-for="n in [1,2,3,4,5]" :key="n" :aria-label="n+'星'" :class="{selected:stars>=n}" @click="stars=n">★</button>
        </view>
        <textarea v-model="comment" class="textarea" maxlength="200" placeholder="说说你的体验（选填，最多 200 字）" />
        <view class="hint">{{ item===-1?'配送员可以看到评分和评语':'评价对同校用户公开' }}，请勿填写电话、宿舍号等个人信息。</view>
        <button class="btn" :disabled="!stars || busy" @click="submit">发布评价</button>
      </template>
    </view>
    <view v-if="error" class="error" @click="!order && load()">{{ error }}</view>
    <view v-else-if="!order && !busy && !rows.length" class="empty">暂无评价</view>
    <view v-for="(r,k) in rows" :key="k" class="card">
      <view class="between"><text class="selected">{{ '★'.repeat(r.stars) }} {{ r.stars }} 星</text><text v-if="r.created" class="muted">{{ when(r.created) }}</text></view>
      <view class="comment">{{ r.comment || '仅评分' }}</view>
    </view>
  </view>
</template>

<style scoped>
.cover { height:370rpx; margin-bottom:24rpx; }
.hint,.comment { margin:18rpx 0; overflow-wrap:anywhere; }
.hint { color:#52627a; font-size:25rpx; }
.stars { margin:24rpx 0; }
.stars button { flex:1; background:#f5f7fb; color:#64748b; padding:0; font-size:48rpx; }
.stars button.selected,.selected { color:#a34e00; }
</style>
