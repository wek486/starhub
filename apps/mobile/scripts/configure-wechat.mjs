import { readFileSync, writeFileSync } from 'node:fs'

// Set the public AppID only in generated output. The secret belongs to Core.
const appid = process.env.STARHUB_WECHAT_APP_ID?.trim()
if (appid) {
  if (!/^wx[0-9a-f]{16}$/i.test(appid)) throw new Error('请检查 STARHUB_WECHAT_APP_ID')
  const file = new URL('../dist/build/mp-weixin/project.config.json', import.meta.url)
  const config = JSON.parse(readFileSync(file, 'utf8'))
  config.appid = appid
  writeFileSync(file, JSON.stringify(config, null, 2) + '\n')
}
