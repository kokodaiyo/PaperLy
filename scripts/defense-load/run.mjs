import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import http from 'node:http'
import { performance } from 'node:perf_hooks'

const [edge, overloadEdge, accountsPath] = process.argv.slice(2)
for (const origin of [edge, overloadEdge]) {
  const url = new URL(origin)
  assert.equal(url.protocol, 'http:')
  assert.equal(url.hostname, '127.0.0.1', 'Only the loopback test stack is supported')
}

const rows = (await readFile(accountsPath, 'utf8')).trim().split('\n')
const accounts = rows.map(line => {
  const [id, sessionId] = line.split(',')
  return { loginName: `LOAD-${id}`, sessionId, cookie: '', csrf: null }
})
assert.equal(accounts.length, 2201)
assert.equal(new Set(accounts.map(account => account.loginName)).size, 2201)
assert.equal(new Set(accounts.slice(0, 2000).map(account => account.sessionId)).size, 250)
assert.equal(new Set(accounts.slice(2000).map(account => account.sessionId)).size, 1)

const agent = new http.Agent({ keepAlive: true, maxFreeSockets: 64 })
const csrfPath = '/api/v1/auth/csrf'
const bookingPath = '/api/v1/me/defense-assignments'

function request(origin, path, { method = 'GET', body, account, onSent } = {}) {
  const payload = body === undefined ? undefined : JSON.stringify(body)
  const headers = {}
  if (payload !== undefined) {
    headers['Content-Type'] = 'application/json'
    headers['Content-Length'] = Buffer.byteLength(payload)
  }
  if (account?.cookie) headers.Cookie = account.cookie
  if (method === 'POST' && account?.csrf) headers[account.csrf.headerName] = account.csrf.token
  return new Promise((resolve, reject) => {
    const req = http.request(new URL(path, origin), {
      method, headers, agent, signal: AbortSignal.timeout(15000),
    }, res => {
      const chunks = []
      res.on('data', chunk => chunks.push(chunk))
      res.on('error', reject)
      res.on('end', () => {
        const raw = Buffer.concat(chunks).toString('utf8')
        let data
        try { data = JSON.parse(raw) } catch { data = { code: raw ? 'NON_JSON' : 'EMPTY' } }
        resolve({ status: res.statusCode, data, headers: res.headers })
      })
    })
    req.on('error', reject)
    if (onSent) req.on('finish', onSent)
    req.end(payload)
  })
}

function saveCookie(account, response) {
  const session = response.headers['set-cookie']?.find(cookie => cookie.startsWith('SESSION=') || cookie.startsWith('PAPERLY_SESSION='))
  if (session) account.cookie = session.split(';', 1)[0]
  assert.ok(account.cookie, 'Spring Session cookie was not received')
}

async function login(account) {
  const csrf = await request(edge, csrfPath, { account })
  assert.equal(csrf.status, 200)
  saveCookie(account, csrf)
  account.csrf = csrf.data
  const login = await request(edge, '/api/v1/auth/login', {
    method: 'POST', body: { loginName: account.loginName, password: '123456' }, account,
  })
  assert.equal(login.status, 200, `${account.loginName} login: ${login.status} ${login.data.code ?? ''}`)
  saveCookie(account, login)
  const freshCsrf = await request(edge, csrfPath, { account })
  assert.equal(freshCsrf.status, 200)
  account.csrf = freshCsrf.data
}

async function loginAll() {
  const startedAt = performance.now()
  let next = 0
  let done = 0
  await Promise.all(Array.from({ length: 24 }, async () => {
    while (next < accounts.length) {
      const account = accounts[next++]
      await login(account)
      done++
      if (done % 500 === 0) console.log(`已登录 ${done}/${accounts.length} 个合成账号`)
    }
  }))
  console.log(`共建立 ${done} 个真实登录会话，耗时 ${Math.round(performance.now() - startedAt)} ms`)
}

function sendBooking(account, origin = edge, onSent) {
  return request(origin, bookingPath, {
    method: 'POST', body: { sessionId: account.sessionId }, account, onSent,
  })
}

function percentile(sorted, quantile) {
  return Math.round(sorted[Math.ceil(sorted.length * quantile) - 1])
}

async function burst(name, cohort, origin) {
  const startedAt = performance.now()
  const results = await Promise.all(cohort.map(async account => {
    let sentAt
    try {
      const result = await sendBooking(account, origin, () => { sentAt = performance.now() - startedAt })
      return { ...result, sentAt, latency: performance.now() - startedAt }
    } catch (error) {
      return { status: 0, data: { code: error.code ?? error.name }, sentAt, latency: performance.now() - startedAt }
    }
  }))
  const counts = {}
  for (const { status, data } of results) {
    const key = `${status} ${data.code ?? 'OK'}`
    counts[key] = (counts[key] ?? 0) + 1
  }
  const latencies = results.map(result => result.latency).sort((a, b) => a - b)
  const sendTimes = results.map(result => result.sentAt).filter(Number.isFinite).sort((a, b) => a - b)
  console.log(JSON.stringify({
    scenario: name, requests: cohort.length, counts,
    p95SendMs: sendTimes.length ? percentile(sendTimes, 0.95) : null,
    p50Ms: percentile(latencies, 0.5), p95Ms: percentile(latencies, 0.95),
    p99Ms: percentile(latencies, 0.99), maxMs: percentile(latencies, 1),
  }))
  return { counts, results }
}

try {
  await loginAll()
  const spread = await burst('2000 人分散预约', accounts.slice(0, 2000), edge)
  assert.deepEqual(spread.counts, { '201 OK': 2000 })

  const hot = await burst('200 人争抢空场', accounts.slice(2000, 2200), edge)
  assert.deepEqual(hot.counts, { '201 OK': 9, '409 DEFENSE_SESSION_FULL': 191 })

  const repeated = await burst('Redis 同账号连续预约', Array(6).fill(accounts[2200]), edge)
  assert.deepEqual(repeated.counts, { '409 DEFENSE_SESSION_FULL': 5, '429 DEFENSE_RATE_LIMITED': 1 })

  const [overload, read] = await Promise.all([
    burst('Nginx 入口限流', accounts.slice(0, 12), overloadEdge),
    request(overloadEdge, '/api/v1/me/defense-management', { account: accounts[0] }),
  ])
  assert.equal(overload.counts['429 DEFENSE_EDGE_RATE_LIMITED'], 9)
  for (const response of overload.results.filter(result => result.status === 429)) {
    assert.equal(response.headers['x-trace-id'], response.data.traceId)
    assert.equal(response.headers['retry-after'], '1')
  }
  assert.equal(overload.counts['201 OK'], 3)
  assert.equal(read.status, 200)
} finally {
  agent.destroy()
}
