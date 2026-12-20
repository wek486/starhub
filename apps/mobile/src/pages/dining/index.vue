<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { onLoad, onShow, onHide, onUnload, onPullDownRefresh } from '@dcloudio/uni-app'
import { api, newKey, session, publishDiningItem } from '../../api'
import DishImage from './DishImage.vue'
import { toast, yuan, when } from '../../format'

type Option = { id:number;kind:'SIZE'|'TASTE';label:string;extra:number }
type Pick = { size:number;taste:number;qty:number;unit:number;description:string }
type Draft = { kind:'SIZE'|'TASTE';label:string;price:string }
type Item = { id:number; shop:string; name:string; title:string; stock:number; cents:number; sold:number; options:Option[]
  score:number; reviews:number; shopScore:number; shopReviews:number
  kind:string; pickup:string; delivery:boolean; listed:boolean; lng:number|null; lat:number|null }
type Shop = { shopId:string; shopName:string; role:string }
type Offer = { id:string; shop:string; title:string; minimum:number; discount:number }
type Order = { paymentState?:string; id:string; shop:string; name:string; state:string; total:number; discount:number; pickup:string
  errandId:string|null; deliveryState:string|null; rewardCent:number|null; runnerStars:number|null
  refundState:string|null;rewardPaid:boolean;rewardReceived:boolean
  destination:string; created:string; reviewed:boolean; lines:{title:string;qty:number;cents:number;item:number;reviewed:boolean;selections:{description:string;cents:number;qty:number}[]}[] }
type Home = { mockWechat?:boolean; shops:Shop[]; items:Item[]; offers:Offer[]; orders:Order[] }
type Application = { shopName:string; state:string; reviewReason:string }
const base = '/marketing/dining'
import { refundStates } from './refundStates'
function cases() { uni.navigateTo({url:'/pages/dining/cases'+(desk.value?'?shop='+active.value:'')}) }
function report() { uni.navigateTo({url:'/pages/dining/report?shop='+active.value}) }
function refund(o:Order) { uni.navigateTo({url:'/pages/dining/refund?id='+o.id}) }
function paid(o:Order) {
  uni.showModal({title:'登记已付酬金',content:'确认已在线下向本单配送员支付 '+yuan(o.rewardCent||0)+'？此操作仅做登记。',
    success:r=>{if(r.confirm) submit(base+'/earnings/'+o.id+'/paid',{},()=>toast('已登记'))}})
}
const labels:Record<string,string> = { WAIT_PAYMENT:'待付款', PAYING:'支付确认中', PENDING:'待接单', PREPARING:'备货中', READY:'待自提', DELIVERING:'配送中', DONE:'已完成', CANCELLED:'已取消' }
const progress:Record<string,string> = { QUEUED:'正在派单',OPEN:'等待学生抢单',ACCEPTED:'配送员待取货',
  PICKED_UP:'配送中',DELIVERED:'待确认收货',COMPLETED:'已完成',EXPIRED:'无人接单，待重派',MANUAL_REVIEW:'配送超时，待核实',CANCELLED:'配送异常，待核实' }
const rewards=ref<Record<string,string>>({})
const proofs=ref<Record<string,string>>({})
function chat(ref:string|null) {
  if (ref) uni.navigateTo({url:'/pages/dining/chat?ref='+ref})
}
function pickup(o:Order) {
  run(async()=>{
    const code=await api<string>(base+'/orders/'+o.id+'/pickup-code')
    uni.showModal({title:'取餐码 · '+code,content:desk.value?'请当面向本单配送员出示，更换配送员后请重新查询。':'请在拿到商品时向门店出示。',showCancel:false})
  })
}
function verify(o:Order) {
  if (!/^\d{6}$/.test(proofs.value[o.id]||'')) return toast('请输入六位取餐码')
  submit(base+'/orders/'+o.id+'/verify',{code:proofs.value[o.id]},()=>{delete proofs.value[o.id];toast('自提已完成')})
}
function track(o:Order) {
  uni.navigateTo({url:'/pages/errand/index?id='+o.errandId})
}
function dispatch(o:Order) {
  const amount=rewards.value[o.id] || ''
  const cents=Math.round(Number(amount)*100)
  if (!/^\d+(\.\d{1,2})?$/.test(amount) || cents<100 || cents>20000) return toast('酬金为 1～200 元')
  uni.showModal({title:'确认备好并派单',content:'将发布到校园跑腿大厅。请核对订单尾号，在取货时向配送员支付 '+yuan(cents)+'。顾客不另付配送费。',
    success:r=>{if (r.confirm) move(o,'ready?rewardCent='+cents)}})
}
const tabs = ['全部','餐饮','超市']
function rating(score:number,count:number) {
  return count?'★ '+score.toFixed(1)+' · '+count+' 条评价':'暂无评价'
}
function reviews(name:string,shop:string,item:number,order='') {
  uni.navigateTo({url:'/pages/dining/reviews?name='+encodeURIComponent(name)+'&shop='+shop+'&item='+item+'&order='+order})
}
const desk = ref(false), orders = ref(false), busy = ref(false), error = ref('')
const home = ref<Home>({ shops:[], items:[], offers:[], orders:[] })
const active = ref(''), search = ref(''), tab = ref(0)
const current = computed(() => home.value.shops.find(s => s.shopId === active.value))
const applications = ref<Application[]>([])
const form = ref({ shopName:'', category:'FOOD', address:'', intro:'' })
const product = ref({ kind:'FOOD', title:'', price:'', stock:'', pickup:'', delivery:false })
const picture=ref(''), editing=ref(false)
const drafts=ref<Draft[]>([]), optionTarget=ref<Item>()
function editOptions(i?:Item) {
  optionTarget.value=i
  drafts.value=(i?.options||[]).map(o=>({kind:o.kind,label:o.label,price:String(o.extra/100)}))
  if (i) uni.pageScrollTo({scrollTop:0,duration:120})
}
function addOption(kind:Draft['kind']) {
  if (drafts.value.length>=24) return toast('最多 24 个选项')
  drafts.value.push({kind,label:'',price:'0'})
}
function variants() {
  if (drafts.value.some(d=>!d.label.trim() || !/^\d+(\.\d{1,2})?$/.test(d.price))) {
    toast('请补齐选项名称与加价金额')
    return
  }
  return drafts.value.map(d=>({kind:d.kind,label:d.label.trim(),extra:Math.round(Number(d.price)*100)}))
}
function saveOptions() {
  const options=variants()
  if (!options || !optionTarget.value) return
  submit(base+'/items/'+optionTarget.value.id+'/options?shop='+active.value,options,()=>{editOptions();toast('已更新规格')})
}
function choosePicture() {
  uni.chooseImage({count:1,sizeType:['compressed'],success:r=>{
    picture.value=r.tempFilePaths[0]
  }})
}
const location = ref<{latitude:number;longitude:number}>()
const qty = ref<Record<number,number>>({})
const choices=ref<Record<number,Pick[]>>({})
const choosing=ref<Item>(), size=ref(0), taste=ref(0)
const selected=computed(()=>choosing.value?.options.filter(o=>o.id===size.value||o.id===taste.value)||[])
const unit=computed(()=>(choosing.value?.cents||0)+selected.value.reduce((s,o)=>s+o.extra,0))
const sizes=computed(()=>choosing.value?.options.filter(o=>o.kind==='SIZE')||[])
const tastes=computed(()=>choosing.value?.options.filter(o=>o.kind==='TASTE')||[])
function choose(i:Item) {
  choosing.value=i
  size.value=sizes.value.find(o=>!o.extra)?.id||0
  taste.value=tastes.value.find(o=>!o.extra)?.id||0
}
function addPick() {
  const i=choosing.value
  if (!i || !adjust(i,1)) return
  const list=choices.value[i.id]??=[]
  const same=list.find(p=>p.size===size.value && p.taste===taste.value)
  if (same) same.qty++
  else list.push({size:size.value,taste:taste.value,qty:1,unit:unit.value,description:selected.value.map(o=>o.label).join(' · ')})
  choices.value[i.id]=[...list]
  choosing.value=undefined
}
function changePick(i:Item,k:number,delta:number) {
  if (!adjust(i,delta)) return
  const list=choices.value[i.id]
  list[k].qty+=delta
  if (!list[k].qty) list.splice(k,1)
  if (!list.length) delete choices.value[i.id]
}
const delivery = ref(false), address = ref(''), voucher = ref('')
const cart = computed(() => home.value.items.filter(i => qty.value[i.id]))
const subtotal = computed(() => cart.value.reduce((sum,i) => sum +
  (choices.value[i.id]?.reduce((s,p)=>s+p.unit*p.qty,0) ?? i.cents*qty.value[i.id]),0))
const offers = computed(() => home.value.offers.filter(o => o.shop===active.value && o.minimum<=subtotal.value))
const discount = computed(() => offers.value.find(o => o.id===voucher.value)?.discount || 0)
const canDeliver = computed(() => cart.value.every(i => i.delivery))
watch(canDeliver, ok => { if (!ok) delivery.value=false })
watch(offers, list => { if (!list.some(o=>o.id===voucher.value)) voucher.value='' })
const menu = computed(() => home.value.items.filter(i => i.shop === active.value))
const results = computed(() => home.value.items.filter(i => (!tab.value || i.kind === (tab.value===1?'FOOD':'GROCERY'))
  && (i.name+i.title).includes(search.value.trim())))
const picks = computed(() => results.value.filter(i=>i.stock).sort((a,b)=>b.sold-a.sold || b.id-a.id).slice(0,6))
function distance(i:Item) {
  if (!location.value || i.lat==null || i.lng==null) return Infinity
  const { latitude, longitude }=location.value
  const rad=Math.PI/180
  return Math.round(6371000 * rad * Math.hypot(i.lat-latitude,(i.lng-longitude)*Math.cos((i.lat+latitude)*rad/2)))
}
const stores = computed(() => {
  const grouped = new Map<string,Item[]>()
  for (const i of results.value) {
    if (!grouped.has(i.shop)) grouped.set(i.shop,[])
    grouped.get(i.shop)!.push(i)
  }
  return Array.from(grouped.values()).map(items=>{
    const m=distance(items[0])
    return { first:items[0], m, distance:Number.isFinite(m)?(m<1000?m+' m':(m/1000).toFixed(1)+' km'):'',
      summary:items.slice(0,3).map(i=>i.title).join(' · '), delivery:items.some(i=>i.delivery),
      sold:items.reduce((s,i)=>s+i.sold,0), min:Math.min(...items.map(i=>i.cents)) }
  }).sort((a,b)=>a.m-b.m || b.sold-a.sold)
})
function locate() {
  uni.getLocation({ type:'gcj02', success:r=>{location.value={latitude:r.latitude,longitude:r.longitude}},
    fail:()=>toast('未获取位置，仍可浏览本校门店') })
}
function map(i:Item) {
  if (i.lng!=null && i.lat!=null) uni.openLocation({ longitude:i.lng, latitude:i.lat, name:i.name,
    address:i.pickup, fail:()=>toast('无法打开地图，请查看自提点') })
}
function select(shop:string) {
  active.value=shop
  qty.value={}
  choices.value={}
  choosing.value=undefined
  editOptions()
  address.value=voucher.value=''
  delivery.value=false
  uni.pageScrollTo({scrollTop:0,duration:0})
}
function adjust(i:Item, delta:number) {
  if (delta>0 && cart.value.length && cart.value[0].pickup!==i.pickup) { toast('不同自提点请分开下单'); return false }
  const next=(qty.value[i.id]||0)+delta
  if (next<0 || (delta>0 && next>Math.min(i.stock,50))) { toast('已达到限购或库存上限'); return false }
  qty.value[i.id]=next
  return true
}
async function reload() {
  if (desk.value && !active.value) {
    applications.value=await api<Application[]>('/merchant/applications')
    const shops=(await api<Home>(base)).shops
    if (!shops.some(s=>s.shopId===active.value)) active.value=shops[0]?.shopId || ''
    if (!active.value) { home.value={shops,orders:[],items:[],offers:[]}; return }
  }
  home.value=await api<Home>(base+(desk.value?'?shop='+active.value:''))
  if (!desk.value && active.value && Object.keys(qty.value).some(k=>{
    const i=menu.value.find(item=>item.id===Number(k))
    return qty.value[Number(k)] && (!i || !!i.options?.length!==!!choices.value[i.id]?.length ||
      choices.value[i.id]?.some(p=>[p.size,p.taste].some(id=>id && !i.options.some(o=>o.id===id))))
  })) {
    qty.value={};choices.value={};choosing.value=undefined
    toast('菜单已更新，请重新选购')
  }
  if (!desk.value && active.value && !menu.value.length) select('')
}
async function run(work:()=>Promise<void>) {
  if (busy.value) return
  busy.value=true
  error.value=''
  try { await work() } catch(e) { error.value=(e as Error).message || '加载失败，请重试'; toast(error.value) }
  finally { busy.value=false }
}
onLoad(q=>{
  desk.value=q?.mode==='desk'
  orders.value=q?.mode==='orders'
  if (desk.value) uni.setNavigationBarTitle({title:'门店工作台'})
})
let timer:ReturnType<typeof setInterval>|undefined
function stop() { clearInterval(timer) }
onHide(stop)
onUnload(stop)
onShow(()=>{
  stop()
  if (session.ready && session.profile) run(reload)
  let ticks=0
  timer=setInterval(()=>{
    const processing=home.value.orders.some(o=>o.paymentState==='PAYING' || o.paymentState==='REFUNDING')
    if (++ticks%5 && !processing) return
    if (!session.profile || busy.value || (!orders.value && !(desk.value && active.value))) return
    const previous=new Set(home.value.orders.map(o=>o.id))
    run(async()=>{
      await reload()
      if (desk.value && home.value.orders.some(o=>o.state==='PENDING' && !previous.has(o.id))) toast('有新订单待接单')
    })
  },3000)
})
watch(()=>session.profile?.id, id=>{
  home.value={shops:[],orders:[],items:[],offers:[]}
  applications.value=[]
  select('')
  if (id) run(reload)
})
// Opened directly (e.g. from the web app's link): the session is restored after onShow, with the same profile id.
watch(()=>session.ready, ready=>{ if (ready && session.profile) run(reload) })
onPullDownRefresh(async()=>{await run(reload);uni.stopPullDownRefresh()})
let lastBody='', key=''
function submit(path:string, body:object, done:()=>void) {
  run(async()=>{
    const fingerprint=path+JSON.stringify(body)
    if (lastBody!==fingerprint) { lastBody=fingerprint;key=newKey() }
    const result=await api<string>(path,{body,key})
    lastBody=''
    done()
    await reload()
    if (path===base+'/orders') {
      const created=home.value.orders.find(o=>o.id===result)
      if (created?.state==='WAIT_PAYMENT') pay(created)
    }
  })
}
function checkout() {
  if (delivery.value && !address.value.trim()) return toast('请填写校园交接点')
  const items=Object.fromEntries(cart.value.map(i=>[i.id,qty.value[i.id]]))
  const picks=Object.fromEntries(Object.entries(choices.value).map(([id,list])=>[id,list.map(({size,taste,qty})=>({size,taste,qty}))]))
  submit(base+'/orders',{shop:active.value,items,choices:picks,destination:delivery.value?address.value.trim():'',
    voucher:voucher.value||null,expected:subtotal.value-discount.value},()=>{select('');orders.value=true;toast('下单成功')})
}
function publish() {
  const p=product.value
  if (!picture.value) return toast('请上传商品图片')
  if (!/^\d+(\.\d{1,2})?$/.test(p.price) || !/^\d+$/.test(p.stock)) return toast('请检查价格和库存')
  const options=variants()
  if (!options) return
  const fields={shop:active.value,kind:p.kind,title:p.title,stock:p.stock,pickup:p.pickup,options:JSON.stringify(options),
    delivery:String(p.delivery),cents:String(Math.round(Number(p.price)*100))}
  run(async()=>{
    const fingerprint=picture.value+JSON.stringify(fields)
    if (lastBody!==fingerprint) { lastBody=fingerprint;key=newKey() }
    await publishDiningItem(picture.value,fields,key)
    p.title=p.price=p.stock=picture.value=lastBody=''
    editOptions()
    toast('已上架')
    await reload()
  })
}
const payLabels:Record<string,string> = {
  UNPAID:'待付款', PAYING:'确认中', PAID:'已付款', CLOSED:'已关闭',
  REFUNDING:'退款处理中', REFUNDED:'已全额退款', PARTIALLY_REFUNDED:'已部分退款'
}
function pay(o:Order) {
  uni.showModal({title:'模拟微信支付',confirmText:'确认支付',cancelText:'稍后支付',
    content:o.name+' · '+yuan(o.total)+'\n仅用于本地演示，不会扣款。',
    success:r=>{ if (r.confirm) submit(base+'/orders/'+o.id+'/mock-pay',{},()=>toast('正在确认模拟支付')) }
  })
}
function move(o:Order, action:string) {
  submit(base+'/orders/'+o.id+'/'+action,{},()=>toast('订单已更新'))
}
</script>

<template>
  <view class="wrap dining">
    <view v-if="error" class="notice-bar" @click="run(reload)">{{ error }} · 点击刷新</view>
    <view v-if="!session.profile" class="empty">{{ session.ready?'请先登录':'正在恢复登录…' }}</view>
    <template v-else>
      <view v-if="!desk" class="between">
        <text class="title">{{ session.profile.campusName }}</text>
        <button class="plain" @click="orders=!orders">{{ orders?'继续选购':'我的订单 ›' }}</button>
      </view>
      <view v-if="desk && !active" class="card">
        <view class="title">学生开店</view>
        <view v-for="a in applications" :key="a.shopName" class="note">
          {{ a.shopName }} · {{ a.state==='PENDING'?'审核中':a.state==='REJECTED'?'已驳回':a.state==='APPROVED'?'已通过':'已撤回' }} {{ a.reviewReason }}
        </view>
        <template v-if="!busy && !applications.some(a=>a.state==='PENDING'||a.state==='APPROVED')">
          <input v-model="form.shopName" class="input" placeholder="店名（2～30 字）" maxlength="30" />
          <view class="row">
            <button class="plain" :class="{chosen:form.category==='FOOD'}" @click="form.category='FOOD'">餐饮</button>
            <button class="plain" :class="{chosen:form.category==='OTHER'}" @click="form.category='OTHER'">超市及其他</button>
          </view>
          <input v-model="form.address" class="input" placeholder="公共营业地址" maxlength="60" />
          <textarea v-model="form.intro" class="textarea" placeholder="经营内容和营业安排（10～300 字）" maxlength="300" />
          <button class="btn" @click="submit('/merchant/applications',form,()=>toast('已提交申请'))">提交审核</button>
        </template>
      </view>
      <template v-if="desk && current">
        <view class="row choices">
          <button v-for="s in home.shops" :key="s.shopId" class="plain" :class="{chosen:s.shopId===active}" :disabled="busy"
            @click="select(s.shopId);run(reload)">{{ s.shopName }}</button>
        </view>
        <view v-if="current.role==='MANAGER'" class="row">
          <button class="btn ghost flex" @click="editing=!editing">{{ editing?'收起商品管理':'商品管理' }}</button>
          <button class="btn flex" @click="report">经营统计</button>
        </view>
        <view v-if="current.role==='MANAGER' && editing" class="card">
          <template v-if="!optionTarget">
          <view class="title">上架商品</view>
          <view class="row">
            <image v-if="picture" class="thumb" mode="aspectFill" :src="picture" @click="choosePicture" />
            <button class="plain" @click="choosePicture">{{ picture?'更换商品图':'上传商品图（必填）' }}</button>
          </view>
          <view class="row">
            <button class="plain" :class="{chosen:product.kind==='FOOD'}" @click="product.kind='FOOD'">餐饮</button>
            <button class="plain" :class="{chosen:product.kind==='GROCERY'}" @click="product.kind='GROCERY'">超市</button>
          </view>
          <input v-model="product.title" class="input" placeholder="商品名称" maxlength="60" />
          <view class="row">
            <input v-model="product.price" class="input flex" type="digit" placeholder="单价（元）" />
            <input v-model="product.stock" class="input flex" type="number" placeholder="库存（份）" />
          </view>
          <input v-model="product.pickup" class="input" placeholder="自提点，如一食堂 3 号口" maxlength="80" />
          <view class="between">支持校园配送（商家付酬）<switch :checked="product.delivery" @change="product.delivery=!product.delivery" /></view>
          </template>
          <view v-else class="title">{{ optionTarget.title }} · 编辑选项</view>
          <view class="row">
            <button class="plain" @click="addOption('SIZE')">＋ 规格</button>
            <button class="plain" @click="addOption('TASTE')">＋ 口味</button>
          </view>
          <view v-if="drafts.length" class="note">右侧填写加价（元），每组至少一项加价为 0。全部选项共享库存。</view>
          <view v-for="(d,k) in drafts" :key="k" class="row">
            <text>{{ d.kind==='SIZE'?'规格':'口味' }}</text>
            <input class="input flex" v-model="d.label" :placeholder="d.kind==='SIZE'?'例如大份':'例如少辣'" maxlength="24" />
            <input class="input extra" v-model="d.price" type="digit" placeholder="加价" />
            <button class="plain" @click="drafts.splice(k,1)">移除</button>
          </view>
          <view v-if="optionTarget" class="row">
            <button class="btn ghost flex" @click="editOptions()">取消</button>
            <button class="btn flex" :disabled="busy" @click="saveOptions">保存选项</button>
          </view>
          <button v-else class="btn" :disabled="busy" @click="publish">确认上架</button>
          <view v-for="i in menu" :key="i.id" class="between entry">
            <view class="thumb"><DishImage :id="i.id" /></view>
            <view class="flex">{{ i.title }} · {{ yuan(i.cents) }} · 余 {{ i.stock }}
              <view class="note" @click="editOptions(i)">规格与口味（{{ i.options?.length || 0 }}） ›</view>
            </view>
            <button class="plain" :disabled="busy" @click="submit(base+'/items/'+i.id+'?shop='+active+'&listed='+!i.listed,{},()=>toast('已更新'))">{{ i.listed?'下架':'上架' }}</button>
          </view>
        </view>
      </template>
      <template v-if="!desk && !orders && !active">
        <view class="find row"><image src="/static/search-active.png" /><input v-model="search" class="flex" placeholder="搜店铺、菜品或超市商品" /></view>
        <view class="between">
          <view class="row">
            <button v-for="(t,k) in tabs" :key="t" class="plain" :class="{chosen:tab===k}" @click="tab=k">{{ t }}</button>
          </view>
          <!-- #ifdef MP-WEIXIN -->
          <button class="plain" @click="locate">{{ location?'按直线距离排序':'离我最近' }}</button>
          <!-- #endif -->
        </view>
        <view v-if="picks.length" class="heading">{{ picks[0].sold?'人气推荐':'本校上新' }}</view>
        <scroll-view v-if="picks.length" scroll-x class="rail">
          <view v-for="i in picks" :key="i.id" class="pick" @click="select(i.shop)">
            <view class="art"><DishImage :id="i.id" enter @enter="select(i.shop)" /></view>
            <view class="cut">{{ i.title }}</view><view class="note cut">{{ i.name }}</view>
            <text class="price">{{ yuan(i.cents) }}</text>
          </view>
        </scroll-view>
        <view class="heading">本校店铺</view>
        <view v-for="s in stores" :key="s.first.shop" class="card store" @click="select(s.first.shop)">
          <view class="store-photo"><DishImage :id="s.first.id" enter @enter="select(s.first.shop)" /></view>
          <view class="flex">
          <view class="between"><text class="title flex">{{ s.first.name }}</text><text class="note">{{ s.distance }}</text></view>
          <text class="rating" @click.stop="reviews(s.first.name,s.first.shop,0)">{{ rating(s.first.shopScore,s.first.shopReviews) }} ›</text>
          <view class="note">{{ s.first.pickup }} · {{ s.delivery?'自提 / 校园配送':'仅自提' }}</view>
          <view class="cut note">{{ s.summary }}</view>
          <view class="between"><text class="price">{{ yuan(s.min) }} 起</text><text class="note">{{ s.sold?'已售 '+s.sold+' 份':'新上架' }} ›</text></view>
          </view>
        </view>
        <view v-if="!stores.length && !busy" class="empty">{{ search?'没有匹配的店铺或商品':'本校暂无营业店铺' }}</view>
      </template>
      <template v-if="!desk && !orders && active && menu.length">
        <view class="between">
          <button class="plain" @click="select('')">‹ 返回店铺列表</button>
          <!-- #ifdef MP-WEIXIN -->
          <button v-if="menu[0].lng" class="plain" @click="map(menu[0])">查看地图</button>
          <!-- #endif -->
        </view>
        <view class="heading">{{ menu[0].name }}</view>
        <view class="rating" @click="reviews(menu[0].name,active,0)">{{ rating(menu[0].shopScore,menu[0].shopReviews) }} · 门店评价 ›</view>
        <view class="card">
          <view v-for="i in menu" :key="i.id" class="between entry">
            <view class="thumb"><DishImage :id="i.id" /></view>
            <view class="flex">
              <view class="title">{{ i.title }}</view>
              <view class="rating" @click="reviews(i.title,i.shop,i.id)">{{ rating(i.score,i.reviews) }} ›</view>
              <view class="note">{{ i.pickup }} · {{ i.delivery?'可配送':'仅自提' }} · 余 {{ i.stock }}</view>
              <text class="price">{{ yuan(i.cents) }}</text>
            </view>
            <button v-if="i.options?.length" class="plain" :disabled="!i.stock" @click="choose(i)">{{ i.stock?'选规格':'售罄' }}</button>
            <view v-else class="row">
              <button v-if="qty[i.id]" class="step" @click="adjust(i,-1)">−</button>
              <text v-if="qty[i.id]">{{ qty[i.id] }}</text>
              <button class="step plus" :disabled="!i.stock" @click="adjust(i,1)">{{ i.stock?'+':'售罄' }}</button>
            </view>
          </view>
        </view>
        <view v-if="cart.length" class="card">
          <view class="title">已选商品 · {{ yuan(subtotal) }}</view>
          <view v-for="i in cart" :key="i.id" class="entry">
            <view v-if="!choices[i.id]" class="between">{{ i.title }} × {{ qty[i.id] }}<text>{{ yuan(i.cents*qty[i.id]) }}</text></view>
            <view v-for="(p,k) in choices[i.id]" :key="k" class="between combo">
              <view class="flex">{{ i.title }} · {{ yuan(p.unit*p.qty) }}<view class="note">{{ p.description }}</view></view>
              <view class="row"><button class="step" @click="changePick(i,k,-1)">−</button>{{ p.qty }}<button class="step plus" @click="changePick(i,k,1)">+</button></view>
            </view>
          </view>
          <view class="row">
            <button class="plain" :class="{chosen:!delivery}" @click="delivery=false">到店自提</button>
            <button v-if="canDeliver" class="plain" :class="{chosen:delivery}" @click="delivery=true">校园配送 · 免配送费</button>
          </view>
          <view v-if="!delivery" class="note">自提点 · {{ cart[0].pickup }}</view>
          <input v-else v-model="address" class="input" placeholder="请填写校内公共交接点，如东区三栋楼下" maxlength="100" />
          <button v-for="o in offers" :key="o.id" class="plain" :class="{chosen:voucher===o.id}" @click="voucher=voucher===o.id?'':o.id">
            {{ o.title }} · 满 {{ yuan(o.minimum) }} 减 {{ yuan(o.discount) }} {{ voucher===o.id?'✓':'' }}
          </button>
          <view class="note">{{ subtotal===discount?'无需支付':home.mockWechat?'模拟微信支付 · 不扣款，15 分钟内付款':'线下结算 · 15 分钟未接单自动取消' }}</view>
          <view v-if="voucher" class="note">接单时核销，请勿同时到店用券。</view>
          <button class="btn" :disabled="busy" @click="checkout">提交订单 · {{ yuan(subtotal-discount) }}</button>
        </view>
      </template>
      <template v-if="orders || (desk && active)">
        <view class="between heading">{{ desk?'门店订单':'我的订单' }}<button class="plain" @click="run(reload)">刷新</button></view>
        <button v-if="!desk || current?.role==='MANAGER'" class="plain" @click="cases">{{ desk?'门店售后处理':'我的售后记录' }} ›</button>
        <view v-if="!home.orders.length && !busy" class="empty">暂无订单</view>
        <view v-for="o in home.orders" :key="o.id" class="card">
          <view class="between"><text class="title flex">{{ o.name }}</text><text class="tag blue">{{ o.deliveryState?progress[o.deliveryState]:labels[o.state] }}</text></view>
          <view class="note">{{ when(o.created) }} · 单号尾号 {{ o.id.slice(-6) }}</view>
          <view v-for="(l,k) in o.lines" :key="k">
            <view v-if="!l.selections?.length" class="between">{{ l.title }} × {{ l.qty }} <text>{{ yuan(l.qty*l.cents) }}</text></view>
            <view v-for="(p,n) in l.selections" :key="n" class="between">
              <view class="flex">{{ l.title }} × {{ p.qty }}<view class="note">{{ p.description }}</view></view>{{ yuan(p.qty*p.cents) }}
            </view>
          </view>
          <view v-if="o.state!=='CANCELLED'" class="note">{{ o.destination?'配送至 '+o.destination:'自提 · '+o.pickup }}</view>
          <view class="between"><text class="note">{{ o.paymentState?'模拟微信支付 · '+payLabels[o.paymentState]:(o.total?'线下结算':'无需支付') }}{{ o.discount?' · 用券减 '+yuan(o.discount):'' }}</text><text class="price">{{ yuan(o.total) }}</text></view>
          <view v-if="!desk && o.state==='WAIT_PAYMENT'" class="row">
            <button class="btn ghost flex" :disabled="busy" @click="move(o,'cancel')">取消订单</button>
            <button class="btn flex" :disabled="busy || !home.mockWechat" @click="pay(o)">模拟支付 {{ yuan(o.total) }}</button>
          </view>
          <view v-if="o.state==='PENDING'" class="row">
            <button class="btn ghost flex" :disabled="busy" @click="move(o,'cancel')">{{ desk?'拒单':'取消订单' }}</button>
            <button v-if="desk" class="btn flex" :disabled="busy" @click="move(o,'accept')">接单</button>
          </view>
          <button v-if="desk && o.state==='PREPARING' && !o.destination" class="btn" :disabled="busy" @click="move(o,'ready')">通知可自提</button>
          <view v-if="desk && o.destination && (o.state==='PREPARING'||o.state==='UNCLAIMED')">
            <input class="input" type="digit" v-model="rewards[o.id]" placeholder="商家支付的配送酬金（元）" />
            <button class="btn" :disabled="busy" @click="dispatch(o)">{{ o.state==='UNCLAIMED'?'重新派单':'备餐完成并派单' }}</button>
          </view>
          <view v-if="desk && o.rewardCent" class="note">商家取货时付酬 {{ yuan(o.rewardCent) }} · 配送单 {{ o.errandId || '生成中' }}</view>
          <button v-if="!desk && o.errandId && o.state==='DISPATCHING'" class="btn ghost" @click="track(o)">
            {{ o.deliveryState==='DELIVERED'?'查看配送并确认收货':o.deliveryState==='PICKED_UP'?'查看配送员位置':'查看配送进度' }}
          </button>
          <view v-if="o.state!=='DONE' && o.state!=='CANCELLED'" class="row">
            <button class="plain" @click="chat(o.id)">{{ desk?'联系顾客':'联系门店' }}</button>
            <button v-if="o.deliveryState==='ACCEPTED'||o.deliveryState==='PICKED_UP'||o.deliveryState==='DELIVERED'" class="plain" @click="chat(o.errandId)">配送群聊</button>
          </view>
          <button v-if="(!desk && o.state==='READY') || (desk && o.deliveryState==='ACCEPTED')" class="btn" :disabled="busy" @click="pickup(o)">出示取餐码</button>
          <view v-if="desk && o.state==='READY'" class="row">
            <input v-model="proofs[o.id]" class="input flex" type="number" maxlength="6" placeholder="顾客的六位取餐码" />
            <button class="btn" :disabled="busy" @click="verify(o)">核验自提</button>
          </view>
          <button v-if="!desk && o.state==='DELIVERING'" class="btn" :disabled="busy" @click="move(o,'confirm')">确认已收到</button>
          <view v-if="o.state==='DONE'">
            <button v-if="desk && o.deliveryState==='COMPLETED'" class="plain" :disabled="busy||o.rewardPaid||o.rewardReceived" @click="paid(o)">{{ o.rewardReceived?'配送员已收款':o.rewardPaid?'已登记付酬':'登记已付配送酬金' }}</button>
            <button v-if="o.refundState || (!desk && o.total>0)" class="plain" @click="refund(o)">{{ o.refundState?'售后 · '+refundStates[o.refundState]:'申请退款售后' }} ›</button>
          </view>
          <view v-if="!desk && o.state==='DONE'">
            <button v-if="o.deliveryState==='COMPLETED'" class="plain" :disabled="!!o.runnerStars" @click="reviews('配送员',o.shop,-1,o.id)">{{ o.runnerStars?'配送员已评 '+o.runnerStars+' 星':'评价配送员' }}</button>
            <button class="plain" :disabled="o.reviewed" @click="reviews(o.name,o.shop,0,o.id)">{{ o.reviewed?'门店已评价':'评价门店' }}</button>
            <button v-for="l in o.lines" :key="l.item" class="plain" :disabled="l.reviewed" @click="reviews(l.title,o.shop,l.item,o.id)">{{ l.reviewed?'已评价':'评价' }} · {{ l.title }}</button>
          </view>
        </view>
      </template>
      <view v-if="busy" class="note">正在加载…</view>
      <view v-if="choosing" class="shade" @click="choosing=undefined">
        <view class="sheet" @click.stop>
          <view class="between"><text class="title">{{ choosing.title }}</text><button class="plain" @click="choosing=undefined">关闭</button></view>
          <view v-if="sizes.length" class="note">规格</view>
          <view class="row choices"><button v-for="v in sizes" :key="v.id" class="option" :class="{picked:size===v.id}" @click="size=v.id">{{ v.label }}{{ v.extra?' +'+yuan(v.extra):'' }}</button></view>
          <view v-if="tastes.length" class="note">口味</view>
          <view class="row choices"><button v-for="v in tastes" :key="v.id" class="option" :class="{picked:taste===v.id}" @click="taste=v.id">{{ v.label }}{{ v.extra?' +'+yuan(v.extra):'' }}</button></view>
          <button class="btn" @click="addPick">加入购物车 · {{ yuan(unit) }}</button>
        </view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.dining { max-width: 720px; margin: auto; overflow-wrap: anywhere; }
.find { padding: 18rpx 24rpx; margin-top: 14rpx; background: white; border-radius: 22rpx; border: 2rpx solid #cbdcf6; }
.find image { width: 36rpx; height: 36rpx; }
.find:focus-within { border-color: #235be5; }
.store { display: flex; align-items: flex-start; gap: 24rpx; }
.store-photo { width: 174rpx; height: 174rpx; }
.store .note { margin: 4rpx 0; }
.store .price { font-size: 30rpx; }
.store:active { background: #f2f7ff; }
.heading { font-size: 36rpx; font-weight: 700; margin: 36rpx 0 18rpx; }
.flex { flex: 1; min-width: 0; }
.note { font-size: 25rpx; color: #52627a; margin: 10rpx 0; }
.rating { color:#945100; font-size:25rpx; line-height:56rpx; }
.plain,.step { margin: 0; padding: 0 10rpx; font-size: 28rpx; color: #1853c9; background: transparent; line-height: 72rpx; }
.plain::after,.step::after { border: 0; }
.chosen { font-weight: bold; box-shadow: inset 0 -5rpx #2563eb; }
.choices { flex-wrap: wrap; margin-bottom: 20rpx; }
.input,.textarea,.btn { margin: 18rpx 0; }
.rail { white-space: nowrap; width: 100%; }
.pick { display: inline-block; background: white; width: 254rpx; margin-right: 18rpx; padding: 14rpx; border-radius: 20rpx; font-weight: 600; }
.art { height: 170rpx; margin-bottom: 12rpx; }
.thumb { width: 122rpx; height: 122rpx; border-radius: 14rpx; flex-shrink:0; }
.cut { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.entry { padding: 22rpx 0; border-bottom: 1px solid #edf1f7; }
.step { min-width: 70rpx; background: #edf3ff; border-radius: 18rpx; font-size: 34rpx; }
.plus { background: #235be5; color: white; }
.extra { width:112rpx; }
.combo { margin:14rpx 0; }
.shade { position:fixed; inset:0; background:rgba(12,30,60,.48); display:flex; align-items:flex-end; z-index:80; }
.sheet { background:white; max-height:76vh; overflow:auto; width:100%; padding:32rpx 32rpx calc(24rpx + env(safe-area-inset-bottom)); border-radius:32rpx 32rpx 0 0; }
.option { margin:0; font-size:27rpx; background:#f3f6fb; }
.picked { background:#235be5; color:white; }
@keyframes veil { from { background: rgba(12,30,60,0); } to { background: rgba(12,30,60,.48); } }
@keyframes sheetUp { from { transform: translateY(100%); } to { transform: translateY(0); } }
.shade { animation: veil .2s ease-out; }
.sheet { animation: sheetUp .3s cubic-bezier(.16,1,.3,1); box-sizing: border-box; }
.sheet::before { content: ''; display: block; width: 74rpx; height: 8rpx; border-radius: 8rpx; margin: -12rpx auto 18rpx; background: #d6deec; }
@media (prefers-reduced-motion: reduce) { .shade, .sheet { animation: none; } }
</style>
