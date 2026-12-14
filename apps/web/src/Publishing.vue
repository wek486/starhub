<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { Plus, ArrowLeft, ImagePlus, X, RefreshCw } from 'lucide-vue-next'
import { api, profile } from './auth'
import Photo from './Photo.vue'
import './publish.css'

type Media = { id: string; url: string }
type Listing = {
  id: string
  title: string
  categoryId: string
  description: string
  priceCent: number
  images: Media[]
  status: string
  version: number
  reason?: string
}
const labels: Record<string, string> = {
  DRAFT: '草稿',
  PENDING: '待审核',
  REJECTED: '已驳回',
  ON_SALE: '已上架',
  RESERVED: '已预约',
  SOLD: '已售出',
}
const items = ref<Listing[]>([]),
  cats = ref<{ id: string; name: string }[]>([])
const editing = ref(location.hash === '#publish'),
  busy = ref(false),
  failure = ref(''),
  notice = ref('')
const blank = () => ({
  id: '',
  version: 0,
  title: '',
  categoryId: '',
  description: '',
  price: '',
  images: [] as Media[],
})
const form = ref(blank())
function report(e: any) {
  failure.value =
    e.message === '409'
      ? '商品状态已变化，请返回我的发布并刷新。'
      : e.reason || '操作未完成，请检查连接后重试。'
}
async function load() {
  busy.value = true
  failure.value = ''
  try {
    ;[items.value, cats.value] = await Promise.all([
      api<Listing[]>('/me/listings'),
      api<{ id: string; name: string }[]>('/categories'),
    ])
  } catch (e) {
    report(e)
  } finally {
    busy.value = false
  }
}
onMounted(load)
async function changeSale(item: Listing, action: 'price' | 'withdraw') {
  if (busy.value) return
  let priceCent
  if (action === 'price') {
    const price = window.prompt('新价格（元）', String(item.priceCent / 100))
    if (price === null) return
    if (!/^\d{1,6}(\.\d{1,2})?$/.test(price) || Number(price) <= 0) {
      failure.value = '请输入 0.01 至 999999.99 元的价格'
      return
    }
    priceCent = Math.round(Number(price)*100)
  } else if (!window.confirm('下架后将转为草稿，重新上架需要审核。确认下架？')) return
  busy.value = true
  try {
    await api('/listings/' + item.id + '/' + action, {
      method: action === 'price' ? 'PATCH' : 'POST',
      body: JSON.stringify({version:item.version, priceCent}),
    })
    await load()
  } catch(e) { report(e) }
  finally { busy.value = false }
}
function edit(item?: Listing) {
  form.value = item
    ? {
        ...item,
        categoryId: String(item.categoryId),
        price: String(item.priceCent / 100),
        images: [...item.images],
      }
    : blank()
  failure.value = ''
  notice.value = ''
  editing.value = true
  window.scrollTo(0, 0)
}
function back() {
  editing.value = false
  location.hash = 'mine'
  window.scrollTo(0, 0)
  load()
}
async function upload(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files ?? [])
  input.value = ''
  if (files.length + form.value.images.length > 6) {
    failure.value = '每件商品最多上传 6 张图片'
    return
  }
  busy.value = true
  failure.value = ''
  try {
    for (const file of files) {
      if (
        !['image/png', 'image/jpeg'].includes(file.type) ||
        file.size > 5 * 1024 * 1024
      ) {
        failure.value = '请选择不超过 5 MiB 的 JPEG 或 PNG 图片'
        return
      }
      const body = new FormData()
      body.append('file', file)
      form.value.images.push(
        await api<Media>('/media', { method: 'POST', body }),
      )
    }
  } catch (e) {
    report(e)
  } finally {
    busy.value = false
  }
}
async function save(submit: boolean) {
  const value = form.value
  if (submit && !value.images.length) {
    failure.value = '提交审核前请至少上传一张商品图片'
    return
  }
  if (!value.title.trim() || !value.description.trim()) {
    failure.value = '请补全商品名称和描述'
    return
  }
  busy.value = true
  failure.value = ''
  try {
    const saved = await api<Listing>(
      '/listings' + (value.id ? '/' + value.id : ''),
      {
        method: value.id ? 'PATCH' : 'POST',
        body: JSON.stringify({
          title: value.title.trim(),
          categoryId: Number(value.categoryId),
          description: value.description.trim(),
          priceCent: Math.round(Number(value.price) * 100),
          imageIds: value.images.map((i) => i.id),
          version: value.version,
        }),
      },
    )
    value.id = saved.id
    value.version = saved.version
    if (submit)
      await api('/listings/' + saved.id + '/submit', {
        method: 'POST',
        body: JSON.stringify({ version: saved.version }),
      })
    notice.value = submit
      ? '商品已提交审核，通过后将在本校市集展示。'
      : '已保存草稿'
    back()
  } catch (e) {
    report(e)
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <main class="wrap publishing">
    <a href="#" class="back"><ArrowLeft :size="18" />返回市集</a>
    <div class="pub-title">
      <h1>{{ editing ? (form.id ? '修改商品' : '发布闲置') : '我的发布' }}</h1>
      <small v-if="editing">{{ profile?.campusName }}</small>
      <template v-else
        ><button @click="load" :disabled="busy">
          <RefreshCw :size="16" />刷新</button
        ><button class="primary" @click="edit()">
          <Plus :size="18" />发布闲置
        </button></template
      >
    </div>
    <p v-if="notice" role="status">{{ notice }}</p>
    <form v-if="editing" @submit.prevent="save(true)">
      <fieldset :disabled="busy">
        <div>
          <h2>
            商品图片 <small>{{ form.images.length }} / 6</small>
          </h2>
          <div class="uploads">
            <div v-for="(image, index) in form.images" :key="image.id">
              <Photo :id="image.id" alt="商品预览" />
              <button
                type="button"
                aria-label="移除图片"
                @click="form.images.splice(index, 1)"
              >
                <X :size="16" />
              </button>
              <small v-if="index === 0">封面</small>
            </div>
            <label v-if="form.images.length < 6"
              ><ImagePlus />添加图片<input
                type="file"
                multiple
                accept="image/png,image/jpeg"
                aria-label="上传商品图片"
                @change="upload"
            /></label>
          </div>
          <small>首张作为封面。支持 JPEG、PNG，单张不超过 5 MiB。</small>
        </div>
        <div class="fields">
          <label
            >商品名称<input
              v-model="form.title"
              placeholder="例如：九成新无线键盘"
              required
              maxlength="80"
          /></label>
          <div class="pair">
            <label
              >商品分类<select required v-model="form.categoryId">
                <option disabled value="">请选择</option>
                <option v-for="c in cats" :value="String(c.id)" :key="c.id">
                  {{ c.name }}
                </option>
              </select></label
            >
            <label
              >价格（元）<input
                type="number"
                min="0.01"
                step="0.01"
                max="999999.99"
                required
                v-model="form.price"
                placeholder="0.00"
            /></label>
          </div>
          <label
            >商品描述<textarea
              v-model="form.description"
              placeholder="介绍成色、使用情况和方便面交的地点"
              required
              maxlength="2000"
              rows="6"
            />
          </label>
          <div class="actions">
            <button type="button" @click="back">返回我的发布</button>
            <button type="submit" class="primary">提交审核</button>
            <button
              type="submit"
              class="draft"
              @click.prevent="
                (
                  $event.currentTarget as HTMLButtonElement
                ).form?.reportValidity() && save(false)
              "
            >
              保存草稿
            </button>
          </div>
        </div>
      </fieldset>
    </form>
    <template v-else>
      <section v-if="!items.length && !busy && !failure">
        还没有发布记录
      </section>
      <div class="my-item" v-for="item in items" :key="item.id">
        <Photo
          v-if="item.images?.length"
          :id="item.images[0].id"
          :alt="item.title"
        /><span v-else class="product-photo">暂无图片</span>
        <div>
          <small>{{ labels[item.status] || item.status }}</small>
          <h2>{{ item.title }}</h2>
          <strong>¥ {{ item.priceCent / 100 }}</strong>
          <div v-if="item.status === 'ON_SALE'">
            <button :disabled="busy" @click="changeSale(item,'price')">改价</button>
            <button :disabled="busy" @click="changeSale(item,'withdraw')">下架</button>
          </div>
          <p v-if="item.reason">驳回原因：{{ item.reason }}</p>
        </div>
        <button
          v-if="['DRAFT', 'REJECTED'].includes(item.status)"
          @click="edit(item)"
        >
          继续编辑
        </button>
        <a v-if="item.status === 'ON_SALE'" :href="'#' + item.id">查看商品</a>
        <a
          v-if="['RESERVED', 'SOLD'].includes(item.status)"
          href="#orders/seller"
          >查看卖单</a
        >
      </div></template
    >
    <p v-if="busy" role="status">正在处理…</p>
    <p v-if="failure" role="alert">{{ failure }}</p>
  </main>
</template>
