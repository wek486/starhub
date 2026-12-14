// Repository hygiene, run in CI and before every push: node tests/repo-check.mjs
// - no tracked local state, build output, keys, env files or installers
// - PowerShell scripts are ASCII only (Windows PowerShell 5.1 reads BOM-less files as ANSI)
// - no cloud keys, private keys or GitHub tokens in tracked text files
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'

const files = execFileSync('git', ['ls-files', '-z'], { encoding: 'utf8' }).split('\0').filter(Boolean)
const problems = []
const forbidden = [
  /(^|\/)\.local\//, /(^|\/)\.env(\.|$)/, /\.key$/, /\.pem$/, /\.p12$/, /\.pfx$/, /(^|\/)node_modules\//,
  /(^|\/)dist\//, /(^|\/)target\//, /\.(msi|exe|dmg|apk)$/i, /session\.bin$/,
]
const secrets = [
  [/AKIA[0-9A-Z]{16}/, 'AWS access key'],
  [/LTAI[0-9A-Za-z]{12,30}/, 'Alibaba Cloud AccessKey ID'],
  [/-----BEGIN (RSA |EC |OPENSSH |)PRIVATE KEY-----/, 'private key'],
  [/gh[pousr]_[0-9A-Za-z]{36}/, 'GitHub token'],
  [/xox[baprs]-[0-9A-Za-z-]{10,}/, 'Slack token'],
]
const binary = /\.(png|jpe?g|gif|ico|icns|woff2?|ttf|jar|zip|gz)$/i
for (const f of files) {
  if (forbidden.some((r) => r.test(f))) problems.push(`tracked file that must stay local: ${f}`)
  if (binary.test(f)) continue
  let text
  try { text = readFileSync(f) } catch { continue }
  if (f.endsWith('.ps1') && text.some((b) => b > 127)) problems.push(`non-ASCII PowerShell script: ${f}`)
  const s = text.toString('utf8')
  for (const [re, what] of secrets) if (re.test(s)) problems.push(`${what} pattern in ${f}`)
}
if (problems.length) {
  console.error(problems.join('\n'))
  process.exit(1)
}
console.log(`repo-check: ${files.length} tracked files OK`)
