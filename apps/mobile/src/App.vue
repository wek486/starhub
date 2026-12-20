<script setup lang="ts">
import { onLaunch } from '@dcloudio/uni-app'
import { restore } from './api'

onLaunch(() => {
  restore()
})
</script>

<style>
page {
  background: #f4f7fb;
  color: #162c48;
  font-family: -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  font-size: 28rpx;
  line-height: 1.5;
}
.wrap { padding: 24rpx 28rpx 48rpx; }
.card {
  background: #fff;
  border-radius: 24rpx;
  padding: 28rpx;
  margin-bottom: 20rpx;
  box-shadow: 0 5rpx 20rpx rgba(29, 56, 91, .055), 0 0 0 1rpx #e7edf6;
}
.row { display: flex; align-items: center; gap: 16rpx; }
.between { display: flex; align-items: center; justify-content: space-between; gap: 16rpx; }
.muted { color: #566981; font-size: 24rpx; }
.title { font-size: 32rpx; font-weight: 600; color: #111827; }
.price { color: #2563eb; font-weight: 700; font-size: 34rpx; }
.tag { display: inline-block; padding: 4rpx 16rpx; border-radius: 999rpx; font-size: 22rpx; }
.tag.blue { background: #e8f0fe; color: #1d4ed8; }
.tag.amber { background: #fef3c7; color: #92400e; }
.tag.green { background: #dcfce7; color: #166534; }
.tag.gray { background: #f3f4f6; color: #4b5563; }
.tag.red { background: #fee2e2; color: #991b1b; }
.btn {
  background: #235be5; color: #fff; border-radius: 18rpx; font-size: 28rpx; font-weight: 600;
  padding: 0 32rpx; height: 80rpx; line-height: 80rpx; text-align: center; border: none;
}
.btn.ghost { background: #fff; color: #2563eb; border: 2rpx solid #bfd3fb; }
.btn.danger { background: #fff; color: #b91c1c; border: 2rpx solid #fecaca; }
.btn::after { border: none; }
.btn:active { opacity: .84; }
.btn[disabled] { opacity: 0.6; }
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
.empty { text-align: center; padding: 80rpx 0; color: #586982; }
.error { color: #b91c1c; font-size: 24rpx; margin-top: 12rpx; }
.notice-bar { background: #eef4ff; color: #1e40af; border-radius: 14rpx; padding: 18rpx 24rpx; font-size: 24rpx; margin-bottom: 20rpx; }
.btn, .shortcut, .step, .pick, .option, .tile, .dining-entry {
  transition: transform 150ms ease-out, opacity 150ms, background-color 180ms, color 180ms;
}
.btn:active, .shortcut:active, .step:active, .pick:active, .option:active, .tile:active, .dining-entry:active {
  transform: scale(.972);
}
.input, .textarea { transition: border-color 180ms, box-shadow 180ms; }
.input:focus-within, .textarea:focus-within { border-color: #235be5; box-shadow: 0 0 0 5rpx #235be514; }
@media (prefers-reduced-motion: reduce) {
  .btn, .shortcut, .step, .pick, .option, .tile, .dining-entry, .input, .textarea {
    transition: none !important; transform: none !important;
  }
}
</style>
