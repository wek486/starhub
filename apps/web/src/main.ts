import './insecure-context'
import { createApp } from 'vue'
import App from './App.vue'
import './style.css'
import './account.css'

// The online demo (VITE_DEMO=1) answers /api/v1 inside the browser; normal builds drop this branch.
if (import.meta.env.VITE_DEMO === '1') {
  const { installDemo } = await import('./demo/server')
  installDemo()
  const bar = document.createElement('div')
  bar.className = 'demo-banner'
  bar.innerHTML = '在线体验版 · 数据保存在本机浏览器，没有真实后端 · <a href="https://github.com/wek486/starhub">完整项目与本地部署</a>'
  document.body.prepend(bar)
}
createApp(App).mount('#app')
