<script setup lang="ts">
import { onLaunch } from '@dcloudio/uni-app'
import { restore } from './api'

onLaunch(() => {
  restore()
})
</script>

<style>
page {
  background: #f6f8fc;
  color: #1f2937;
  font-family: -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  font-size: 28rpx;
  line-height: 1.5;
}
.wrap { padding: 24rpx 28rpx 48rpx; }
.card {
  background: #fff;
  border-radius: 20rpx;
  padding: 28rpx;
  margin-bottom: 20rpx;
  box-shadow: 0 2rpx 12rpx rgba(31, 41, 55, 0.05);
}
.row { display: flex; align-items: center; gap: 16rpx; }
.between { display: flex; align-items: center; justify-content: space-between; gap: 16rpx; }
.muted { color: #6b7280; font-size: 24rpx; }
.title { font-size: 32rpx; font-weight: 600; color: #111827; }
.price { color: #2563eb; font-weight: 700; font-size: 34rpx; }
.tag { display: inline-block; padding: 4rpx 16rpx; border-radius: 999rpx; font-size: 22rpx; }
.tag.blue { background: #e8f0fe; color: #1d4ed8; }
.tag.amber { background: #fef3c7; color: #92400e; }
.tag.green { background: #dcfce7; color: #166534; }
.tag.gray { background: #f3f4f6; color: #4b5563; }
.tag.red { background: #fee2e2; color: #991b1b; }
.btn {
  background: #2563eb; color: #fff; border-radius: 14rpx; font-size: 28rpx;
  padding: 0 32rpx; height: 80rpx; line-height: 80rpx; text-align: center; border: none;
}
.btn.ghost { background: #fff; color: #2563eb; border: 2rpx solid #bfd3fb; }
.btn.danger { background: #fff; color: #b91c1c; border: 2rpx solid #fecaca; }
.btn[disabled] { opacity: 0.5; }
.field { margin-bottom: 24rpx; }
.field .label { display: block; margin-bottom: 10rpx; color: #374151; font-weight: 500; }
.input {
  background: #fff; border: 2rpx solid #e5e7eb; border-radius: 14rpx;
  padding: 0 24rpx; height: 84rpx; font-size: 28rpx;
}
.textarea {
  background: #fff; border: 2rpx solid #e5e7eb; border-radius: 14rpx;
  padding: 20rpx 24rpx; width: auto; height: 160rpx; font-size: 28rpx;
}
.empty { text-align: center; padding: 80rpx 0; color: #9ca3af; }
.error { color: #b91c1c; font-size: 24rpx; margin-top: 12rpx; }
.notice-bar { background: #eef4ff; color: #1e40af; border-radius: 14rpx; padding: 18rpx 24rpx; font-size: 24rpx; margin-bottom: 20rpx; }
</style>
