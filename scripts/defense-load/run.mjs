import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import http from 'node:http'
import { performance } from 'node:perf_hooks'
import { gunzipSync } from 'node:zlib'

const [edge, overloadEdge, accountsPath, mode = 'booking'] = process.argv.slice(2)
assert.ok(['booking', 'journey', 'mixed-control', 'mixed'].includes(mode))
assert.equal(edge, 'http://nginx', 'The driver must use the isolated Compose network')
assert.equal(overloadEdge, 'http://nginx-overload')

const rows = (await readFile(accountsPath, 'utf8')).trim().split('\n')
const accounts = rows.map(line => {
  const [id, sessionId] = line.split(',')
  return { loginName: `LOAD-${id}`, sessionId, bookingKey: randomUUID(), cookie: '', csrf: null }
})
const mixedScenario = mode.startsWith('mixed')
assert.equal(accounts.length, mixedScenario ? 4201 : 2201)
assert.equal(new Set(accounts.map(account => account.loginName)).size, accounts.length)
assert.equal(new Set(accounts.slice(0, 2000).map(account => account.sessionId)).size, 250)
assert.equal(new Set(accounts.slice(2000, 2201).map(account => account.sessionId)).size, 1)
assert.ok(accounts.slice(2201).every(account => !account.sessionId))

const agent = new http.Agent({ keepAlive: true, maxFreeSockets: accounts.length })
const timeoutMs = mode === 'booking' ? 15_000 : 120_000
const csrfPath = '/api/v1/auth/csrf'
const bookingPath = '/api/v1/me/defense-assignments'
const managementPath = '/api/v1/me/defense-management'

function request(origin, path, { method = 'GET', body, account, bookingKey, onSent } = {}) {
  const payload = body === undefined ? undefined : JSON.stringify(body)
  const headers = {}
  if (payload !== undefined) {
    headers['Content-Type'] = 'application/json'
    headers['Content-Length'] = Buffer.byteLength(payload)
  }
  if (account?.cookie) headers.Cookie = account.cookie
  if (path === managementPath) headers['Accept-Encoding'] = 'gzip'
  if (method === 'POST' && account?.csrf) headers[account.csrf.headerName] = account.csrf.token
  if (bookingKey) headers['Idempotency-Key'] = bookingKey
  return new Promise((resolve, reject) => {
    const req = http.request(new URL(path, origin), {
      method, headers, agent, signal: AbortSignal.timeout(timeoutMs),
    }, res => {
      const chunks = []
      res.on('data', chunk => chunks.push(chunk))
      res.on('error', reject)
      res.on('end', () => {
        try {
          const body = Buffer.concat(chunks)
          const compressed = res.headers['content-encoding'] === 'gzip'
          const raw = (compressed ? gunzipSync(body) : body).toString('utf8')
          let data
          try { data = JSON.parse(raw) } catch { data = { code: raw ? 'NON_JSON' : 'EMPTY' } }
          resolve({ status: res.statusCode, data, headers: res.headers, bodyBytes: body.length, compressed })
        } catch (error) {
          reject(error)
        }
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

async function fetchCsrf(account, onSent) {
  const response = await request(edge, csrfPath, { account, onSent })
  if (response.status === 200) {
    saveCookie(account, response)
    assert.ok(response.data?.token && response.data?.headerName, 'Missing CSRF token')
    account.csrf = response.data
  }
  return response
}

async function sendLogin(account, onSent) {
  const response = await request(edge, '/api/v1/auth/login', {
    method: 'POST', body: { loginName: account.loginName, password: '123456' }, account, onSent,
  })
  if (response.status === 200) {
    assert.equal(response.data.loginName, account.loginName)
    saveCookie(account, response)
  }
  return response
}

async function login(account) {
  assert.equal((await fetchCsrf(account)).status, 200)
  const login = await sendLogin(account)
  assert.equal(login.status, 200, `${account.loginName} login: ${login.status} ${login.data.code ?? ''}`)
  assert.equal((await fetchCsrf(account)).status, 200)
}

async function loginAll(cohort) {
  const startedAt = performance.now()
  const loginLimit = Number(process.env.PAPERLY_AUTH_LOGIN_CONCURRENCY ?? 0)
  const workers = loginLimit ? Math.min(loginLimit, 24) : 24
  let next = 0
  let done = 0
  await Promise.all(Array.from({ length: workers }, async () => {
    while (next < cohort.length) {
      const account = cohort[next++]
      await login(account)
      done++
      if (done % 500 === 0) console.log(`已登录 ${done}/${cohort.length} 个合成账号`)
    }
  }))
  console.log(`共建立 ${done} 个真实登录会话，耗时 ${Math.round(performance.now() - startedAt)} ms`)
}

function sendBooking(account, origin = edge, onSent) {
  return request(origin, bookingPath, {
    method: 'POST', body: { sessionId: account.sessionId }, account, bookingKey: account.bookingKey, onSent,
  })
}

function percentile(sorted, quantile) {
  return Math.round(sorted[Math.ceil(sorted.length * quantile) - 1])
}

async function burst(name, cohort, send, waveStart = performance.now()) {
  const startedAtUtc = new Date().toISOString()
  const startedAt = performance.now()
  const results = await Promise.all(cohort.map(async account => {
    let sentAt
    try {
      const result = await send(account, () => { sentAt = performance.now() - waveStart })
      return { ...result, sentAt, latency: performance.now() - startedAt }
    } catch (error) {
      return { status: 0, data: { code: error.code ?? error.name }, sentAt, latency: performance.now() - startedAt, error: error.message }
    }
  }))
  const counts = {}
  for (const { status, data } of results) {
    const key = `${status} ${data.code ?? 'OK'}`
    counts[key] = (counts[key] ?? 0) + 1
  }
  const latencies = results.map(result => result.latency).sort((a, b) => a - b)
  const successful = results.filter(result => result.status >= 200 && result.status < 300)
    .map(result => result.latency).sort((a, b) => a - b)
  const sendTimes = results.map(result => result.sentAt).filter(Number.isFinite).sort((a, b) => a - b)
  const sendWindowMs = sendTimes.length ? Math.ceil(sendTimes.at(-1) - sendTimes[0]) : null
  console.log(JSON.stringify({
    scenario: name, requests: cohort.length, counts,
    startedAtUtc, finishedAtUtc: new Date().toISOString(),
    p95SendMs: sendTimes.length ? percentile(sendTimes, 0.95) : null,
    sent: sendTimes.length, sendWindowMs,
    p50Ms: percentile(latencies, 0.5), p95Ms: percentile(latencies, 0.95),
    p99Ms: percentile(latencies, 0.99), maxMs: percentile(latencies, 1),
    p95SuccessMs: successful.length ? percentile(successful, 0.95) : null,
    successWithin15s: successful.filter(latency => latency <= 15_000).length,
    responseBodyBytes: results.reduce((sum, result) => sum + (result.bodyBytes ?? 0), 0),
    gzipResponses: results.filter(result => result.compressed).length,
    firstClientError: results.find(result => result.error)?.error,
  }))
  return { counts, results, sendWindowMs, sent: sendTimes.length, firstSendMs: sendTimes[0], lastSendMs: sendTimes.at(-1) }
}

function checkSendWindow(result, expected) {
  assert.equal(result.sent, expected, '并发请求发送数量不足')
  assert.ok(result.sendWindowMs !== null && result.sendWindowMs <= 1000,
    `压测客户端需在 1 秒内发完请求，实际 ${result.sendWindowMs} ms`)
}

async function journeyPhase(name, cohort, send, { success = 200, validate, recoverLogins = false } = {}) {
  const wave = await burst(name, cohort, async (account, onSent) => {
    const response = await send(account, onSent)
    if (response.status === success) validate?.(account, response.data)
    return { status: response.status, data: { code: response.data?.code }, bodyBytes: response.bodyBytes, compressed: response.compressed }
  })
  checkSendWindow(wave, cohort.length)
  if (recoverLogins) {
    const failed = cohort.filter((_, index) => wave.results[index].status !== success)
    if (failed.length) {
      console.log(`登录高峰有 ${failed.length} 个账号失败，补登录另计，继续测后续阶段`)
      await loginAll(failed)
      return false
    }
  }
  assert.deepEqual(wave.counts, { [`${success} OK`]: cohort.length })
  return true
}

async function runJourney(cohort) {
  function management(account, onSent) {
    return request(edge, managementPath, { account, onSent })
  }

  await journeyPhase('2000 人领取登录令牌', cohort, fetchCsrf)
  const loginPassed = await journeyPhase('2000 人提交登录', cohort, sendLogin, { recoverLogins: true })
  await journeyPhase('2000 人领取预约令牌', cohort, fetchCsrf)
  await journeyPhase('2000 人查询可预约场次', cohort, management, {
    validate(account, data) {
      assert.equal(data.eligibility, 'ELIGIBLE')
      assert.equal(data.sessions.length, 251)
      const target = data.sessions.find(session => session.id === account.sessionId)
      assert.ok(target && target.assignedCount === 0, '未返回有空位的目标场次')
    },
  })
  await journeyPhase('2000 人分散预约', cohort, bookAt(edge), {
    success: 201,
    validate(account, data) {
      assert.equal(data.session.id, account.sessionId)
      assert.equal(data.state, 'ACTIVE')
      assert.ok(data.id)
      account.assignmentId = data.id
    },
  })
  await journeyPhase('2000 人查询预约结果', cohort, management, {
    validate(account, data) {
      assert.equal(data.eligibility, 'BOOKED')
      assert.equal(data.assignment.id, account.assignmentId)
      assert.equal(data.assignment.session.id, account.sessionId)
    },
  })
  await loginAll(accounts.slice(cohort.length))
  return loginPassed
}

const bookAt = origin => (account, onSent) => sendBooking(account, origin, onSent)

async function runMixed(bookers, newcomers) {
  await loginAll(accounts.slice(0, 2201))
  const profile = await request(edge, '/api/v1/me', { account: bookers[0] })
  assert.equal(profile.status, 200)
  assert.equal(profile.data.loginName, bookers[0].loginName)
  await journeyPhase('2000 位候选登录学生领取令牌', newcomers, fetchCsrf)
  const waveStart = performance.now()
  const bookings = burst('2000 位已登录学生提交预约', bookers, bookAt(edge), waveStart)
  const logins = mode === 'mixed' ? burst('同时提交的 2000 次登录', newcomers, sendLogin, waveStart) : null
  const [bookingWave, loginWave] = await Promise.all([bookings, logins])
  checkSendWindow(bookingWave, bookers.length)
  if (loginWave) {
    checkSendWindow(loginWave, newcomers.length)
    const totalSendWindow = Math.ceil(Math.max(bookingWave.lastSendMs, loginWave.lastSendMs)
      - Math.min(bookingWave.firstSendMs, loginWave.firstSendMs))
    console.log(JSON.stringify({ scenario: '登录与预约共同发送窗口', sendWindowMs: totalSendWindow }))
    assert.ok(totalSendWindow <= 1000, `登录和预约需在同一秒内发完，实际 ${totalSendWindow} ms`)
  }
  const booked = []
  for (const [index, { status, data }] of bookingWave.results.entries()) {
    if (status !== 201) continue
    assert.equal(data.session.id, bookers[index].sessionId)
    assert.equal(data.state, 'ACTIVE')
    bookers[index].assignmentId = data.id
    booked.push(bookers[index])
  }
  if (booked.length) {
    await journeyPhase('查询已确认的预约结果', booked,
      (account, onSent) => request(edge, managementPath, { account, onSent }), {
        validate(account, data) {
          assert.equal(data.assignment.id, account.assignmentId)
        },
      })
  }
  console.log(`已确认分散预约 ${booked.length} 次`)
  return booked.length === bookers.length && (!loginWave || loginWave.counts['200 OK'] === newcomers.length)
}

try {
  const spread = accounts.slice(0, 2000)
  let wavePassed = true
  if (mode === 'journey') {
    wavePassed = await runJourney(spread)
  } else if (mixedScenario) {
    wavePassed = await runMixed(spread, accounts.slice(2201))
  } else {
    await loginAll(accounts)
    const wave = await burst('2000 人分散预约', spread, bookAt(edge))
    assert.deepEqual(wave.counts, { '201 OK': 2000 })
    checkSendWindow(wave, spread.length)
  }

  const hot = await burst('200 人争抢空场', accounts.slice(2000, 2200), bookAt(edge))
  assert.deepEqual(hot.counts, { '201 OK': 9, '409 DEFENSE_SESSION_FULL': 191 })

  const repeated = await burst('Redis 同账号连续预约', Array(6).fill(accounts[2200]), bookAt(edge))
  assert.deepEqual(repeated.counts, { '409 DEFENSE_SESSION_FULL': 5, '429 DEFENSE_RATE_LIMITED': 1 })

  const [overload, read] = await Promise.all([
    burst('Nginx 入口限流', accounts.slice(0, 12), bookAt(overloadEdge)),
    request(overloadEdge, managementPath, { account: accounts[0] }),
  ])
  assert.equal(overload.counts['429 DEFENSE_EDGE_RATE_LIMITED'], 9)
  for (const response of overload.results.filter(result => result.status === 429)) {
    assert.equal(response.headers['x-trace-id'], response.data.traceId)
    assert.equal(response.headers['retry-after'], '1')
  }
  assert.equal(overload.counts['201 OK'], 3)
  assert.equal(read.status, 200)
  // Report wave failures after collecting the rest of the measurements.
  if (!wavePassed) process.exitCode = 2
} finally {
  agent.destroy()
}
