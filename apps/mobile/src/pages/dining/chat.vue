<script setup lang="ts">
import { ref, nextTick } from 'vue'
import { onLoad, onShow, onHide, onUnload } from '@dcloudio/uni-app'
import { api, newKey, ApiError } from '../../api'
import { when } from '../../format'

type Message = { id:string; role:string; mine:boolean; text:string; created:string }
type History = { room:string; messages:Message[] }
const roles:Record<string,string>={BUYER:'顾客',SHOP:'门店',RUNNER:'配送员'}
const messages=ref<Message[]>([]), text=ref(''), error=ref(''), room=ref(''), last=ref('')
const sending=ref(false), ended=ref(false), group=ref(false)
let path='', timer:ReturnType<typeof setInterval>|undefined, reading=false, pending='', clientId=''
function close() { clearInterval(timer) }
function block() {
  close()
  ended.value=true
  messages.value=[]
  text.value=''
  error.value='订单已结束或参与人已变更，请返回订单查看。'
}
function failure(e:unknown) {
  if (e instanceof ApiError && [403,404,409].includes(e.status)) return block()
  error.value=(e as Error).message
}
async function load() {
  if (reading || ended.value) return
  reading=true
  try {
    const result=await api<History>(path)
    if (ended.value || (room.value && room.value!==result.room)) return block()
    room.value=result.room
    error.value=''
    const newest=result.messages[result.messages.length-1]?.id
    messages.value=result.messages
    if (newest && last.value!=='m'+newest) {
      await nextTick()
      last.value='m'+newest
    }
  } catch(e) { failure(e) }
  finally { reading=false }
}
async function send() {
  const content=text.value.trim()
  if (!room.value || sending.value || !content || ended.value) return
  if (pending!==content) { clientId=newKey(); pending=content }
  sending.value=true
  try {
    await api(path,{body:{room:room.value,clientId,text:content}})
    text.value=pending=''
    await load()
  } catch(e) { failure(e) }
  finally { sending.value=false }
}
onLoad(q=>{
  const id=String(q?.ref || '')
  path='/im/orders/'+encodeURIComponent(id)
  group.value=id.length!==64
  uni.setNavigationBarTitle({title:group.value?'配送沟通':'订单沟通'})
})
onShow(()=>{close();load();timer=setInterval(load,2500)})
onHide(close)
onUnload(close)
</script>

<template>
  <view class="chat">
    <view class="notice-bar">{{ group?'顾客、门店和当前配送员可见':'仅顾客与门店可见' }}。请当面交接，不要把取餐码或收货码发到聊天里。</view>
    <view v-if="error" class="error">{{ error }}</view>
    <scroll-view scroll-y class="history" :scroll-into-view="last">
      <view v-if="room && !messages.length && !ended" class="empty">还没有消息，可以在这里沟通订单细节。</view>
      <view v-for="m in messages" :id="'m'+m.id" :key="m.id" class="line" :class="{own:m.mine}">
        <view class="meta">{{ m.mine?'我':roles[m.role] }} · {{ when(m.created) }}</view>
        <view class="bubble">{{ m.text }}</view>
      </view>
    </scroll-view>
    <view v-if="!ended" class="row composer">
      <input v-model="text" class="input" maxlength="500" :disabled="sending" confirm-type="send" placeholder="输入消息" @confirm="send" />
      <button class="btn" :disabled="!room || sending || !text.trim()" @click="send">发送</button>
    </view>
  </view>
</template>

<style scoped>
.chat { display:flex;flex-direction:column;height:calc(100vh - var(--window-top, 0px));box-sizing:border-box;padding:24rpx 24rpx calc(22rpx + env(safe-area-inset-bottom)); }
.history { flex:1; height:0; min-height:0; }
.line { padding:14rpx 0; }
.meta { color:#52627a;font-size:23rpx;margin-bottom:8rpx; }
.own { text-align:right; }
.bubble { display:inline-block;max-width:78%;background:white;border-radius:6rpx 22rpx 22rpx 22rpx;padding:18rpx 24rpx;text-align:left;overflow-wrap:anywhere;white-space:pre-wrap; }
.own .bubble { color:white;background:#235be5;border-radius:22rpx 6rpx 22rpx 22rpx; }
.composer { padding-top:20rpx; }
.input { flex:1;min-width:0; }
</style>
