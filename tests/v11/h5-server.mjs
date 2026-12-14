// Serves the built H5 client (apps/mobile/dist/build/h5) on 127.0.0.1:H5_PORT (default 5185) and proxies
// /api to the test gateway (H5_GATEWAY or V11_GATEWAY), like a production reverse proxy: one origin for page and API.
import http from 'node:http'
import { readFile } from 'node:fs/promises'
import { extname, join, normalize } from 'node:path'

const root = normalize(join(import.meta.dirname, '../../apps/mobile/dist/build/h5'))
const gateway = new URL(process.env.H5_GATEWAY ?? process.env.V11_GATEWAY ?? 'http://127.0.0.1:8085')
const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml', '.json': 'application/json' }

http.createServer(async (req, res) => {
  if (req.url.startsWith('/api/')) {
    const upstream = http.request({ host: gateway.hostname, port: gateway.port, path: req.url, method: req.method, headers: req.headers },
      (up) => { res.writeHead(up.statusCode, up.headers); up.pipe(res) })
    upstream.on('error', () => { res.writeHead(502); res.end() })
    req.pipe(upstream)
    return
  }
  const path = normalize(join(root, decodeURIComponent(new URL(req.url, 'http://x').pathname)))
  const file = path.startsWith(root) && extname(path) ? path : join(root, 'index.html')
  try {
    const body = await readFile(file)
    res.writeHead(200, { 'Content-Type': types[extname(file)] ?? 'application/octet-stream' })
    res.end(body)
  } catch {
    res.writeHead(404)
    res.end()
  }
}).listen(Number(process.env.H5_PORT ?? 5185), '127.0.0.1')
