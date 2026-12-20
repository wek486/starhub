<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { api, restore, session, uploadPhoto, patchProfile } from '../../api'
import { toast } from '../../format'
import Avatar from '../../components/Avatar.vue'
import { GENDER, type Account, type Gender } from '../../account'

// V0.24 profile: avatar, nickname, gender, bio. The username (星集号) is shown, not edited here.
const account = ref<Account>()
const nickname = ref('')
const bio = ref('')
const gender = ref<Gender>('UNKNOWN')
const avatar = ref<string | null>(null)
const saving = ref(false)
const uploading = ref(false)
const genders = Object.entries(GENDER) as [Gender, string][]

onShow(async () => {
  await restore()
  if (!session.profile) return uni.redirectTo({ url: '/pages/login/index' })
  try {
    const a = await api<Account>('/me/account')
    account.value = a
    nickname.value = a.nickname
    bio.value = a.bio
    gender.value = a.gender
    avatar.value = a.avatar
  } catch (e) {
    toast((e as Error).message)
  }
})

function pickAvatar() {
  if (uploading.value) return
  uni.chooseImage({
    count: 1, sizeType: ['compressed'],
    success: async (r) => {
      uploading.value = true
      try {
        avatar.value = await uploadPhoto(r.tempFilePaths[0])
      } catch (e) {
        toast((e as Error).message)
      } finally {
        uploading.value = false
      }
    },
  })
}

async function save() {
  if (saving.value) return
  if ([...nickname.value.trim()].length > 20) return toast('昵称最多 20 字')
  if ([...bio.value.trim()].length > 120) return toast('个人简介最多 120 字')
  saving.value = true
  try {
    const a = await api<Account>('/me/profile', { method: 'PUT', body: { nickname: nickname.value, bio: bio.value, gender: gender.value, avatarId: avatar.value } })
    account.value = a
    patchProfile({ nickname: a.nickname, avatar: a.avatar })
    toast('资料已保存')
    setTimeout(() => uni.navigateBack(), 500)
  } catch (e) {
    toast((e as Error).message)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <view class="wrap">
    <view v-if="account" class="card">
      <view class="head" @click="pickAvatar">
        <Avatar :media="avatar" :name="nickname || account.username" :size="132" />
        <view>
          <text class="title block-tight">{{ uploading ? '正在上传…' : '更换头像' }}</text>
          <text class="muted">支持 JPEG / PNG，5 MB 以内</text>
        </view>
      </view>
      <view class="field">
        <text class="label">昵称</text>
        <input v-model="nickname" class="input" maxlength="20" :placeholder="'不填则显示账号 ' + account.username" data-test="nickname" />
      </view>
      <view class="field">
        <text class="label">性别</text>
        <view class="choices">
          <text v-for="[value, label] in genders" :key="value" :class="['choice', gender === value && 'on']" @click="gender = value">{{ label }}</text>
        </view>
        <text class="muted block">默认不在主页展示，可在“隐私与黑名单”中打开。</text>
      </view>
      <view class="field">
        <text class="label">个人简介</text>
        <textarea v-model="bio" class="textarea" maxlength="120" placeholder="年级、专业、常出没的地方……" data-test="bio" />
        <text class="muted count">{{ [...bio].length }}/120</text>
      </view>
      <view class="field">
        <text class="label">星集号</text>
        <text class="readonly">{{ account.username }} · {{ account.campusName }}</text>
      </view>
      <button class="btn block" :disabled="saving || uploading" data-test="save-profile" @click="save">{{ saving ? '正在保存…' : '保存资料' }}</button>
    </view>
  </view>
</template>

<style scoped>
.head { display: flex; align-items: center; gap: 28rpx; padding: 8rpx 0 32rpx; }
.block-tight { display: block; }
.block { display: block; margin-top: 12rpx; }
.choices { display: flex; gap: 16rpx; flex-wrap: wrap; }
.choice { padding: 14rpx 30rpx; border-radius: 999rpx; background: #f3f6fc; color: #374151; font-size: 26rpx; }
.choice.on { background: #235be5; color: #fff; }
.textarea { width: auto; height: 180rpx; }
.count { display: block; text-align: right; margin-top: 8rpx; }
.readonly { color: #374151; }
</style>
