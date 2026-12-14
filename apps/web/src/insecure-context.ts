// Plain-HTTP deployments (a bare server IP without a certificate) are not a secure context, so the
// browser leaves out navigator.locks, crypto.randomUUID and crypto.subtle. These fallbacks keep the
// app working there; on HTTPS and localhost the native APIs are used and nothing here runs.

type LockCallback<T> = () => Promise<T> | T

if (!('locks' in navigator) || !navigator.locks) {
  // One queue per lock name inside this tab. Tabs no longer coordinate refreshes with each other;
  // the server still rejects a replayed refresh token, so the worst case is one extra sign-in.
  const tails = new Map<string, Promise<unknown>>()
  const request = <T>(name: string, ...rest: unknown[]): Promise<T> => {
    const callback = rest[rest.length - 1] as LockCallback<T>
    const previous = tails.get(name) ?? Promise.resolve()
    const run = previous.catch(() => undefined).then(() => callback())
    tails.set(name, run)
    return run
  }
  Object.defineProperty(navigator, 'locks', { value: { request }, configurable: true })
}

if (typeof crypto.randomUUID !== 'function') {
  Object.defineProperty(crypto, 'randomUUID', {
    configurable: true,
    value: () => {
      const b = crypto.getRandomValues(new Uint8Array(16))
      b[6] = (b[6] & 0x0f) | 0x40
      b[8] = (b[8] & 0x3f) | 0x80
      const h = Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('')
      return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`
    },
  })
}

/** SHA-256 of the bytes: WebCrypto when available, a small pure implementation otherwise. */
export async function sha256(data: ArrayBuffer): Promise<ArrayBuffer> {
  if (crypto.subtle) return crypto.subtle.digest('SHA-256', data)
  const K = new Uint32Array([
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
  ])
  const H = new Uint32Array([0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19])
  const src = new Uint8Array(data)
  const len = src.length
  const total = Math.ceil((len + 9) / 64) * 64
  const msg = new Uint8Array(total)
  msg.set(src)
  msg[len] = 0x80
  const view = new DataView(msg.buffer)
  view.setUint32(total - 8, Math.floor(len / 0x20000000))
  view.setUint32(total - 4, (len << 3) >>> 0)
  const W = new Uint32Array(64)
  const rot = (x: number, n: number) => (x >>> n) | (x << (32 - n))
  for (let off = 0; off < total; off += 64) {
    for (let i = 0; i < 16; i++) W[i] = view.getUint32(off + i * 4)
    for (let i = 16; i < 64; i++) {
      const s0 = rot(W[i - 15], 7) ^ rot(W[i - 15], 18) ^ (W[i - 15] >>> 3)
      const s1 = rot(W[i - 2], 17) ^ rot(W[i - 2], 19) ^ (W[i - 2] >>> 10)
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) >>> 0
    }
    let [a, b, c, d, e, f, g, h] = H
    for (let i = 0; i < 64; i++) {
      const t1 = (h + (rot(e, 6) ^ rot(e, 11) ^ rot(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + W[i]) >>> 0
      const t2 = ((rot(a, 2) ^ rot(a, 13) ^ rot(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) >>> 0
      h = g; g = f; f = e; e = (d + t1) >>> 0; d = c; c = b; b = a; a = (t1 + t2) >>> 0
    }
    H[0] += a; H[1] += b; H[2] += c; H[3] += d; H[4] += e; H[5] += f; H[6] += g; H[7] += h
  }
  const out = new DataView(new ArrayBuffer(32))
  H.forEach((v, i) => out.setUint32(i * 4, v))
  return out.buffer
}
