// Started by SummaryBatchIntegrationTest. Real Vue panel + real polling, isolated test bridge/DB/Worker.
import { createServer } from 'vite'
import { chromium } from '@playwright/test'
import { mkdir, readFile, writeFile, appendFile } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'

const [bridge, output, roundsArg = '2', mode = 'mock'] = process.argv.slice(2)
if (!bridge || !output) throw Error('Run through scripts/test-summary-delivery.sh')
const rounds = Number(roundsArg)
if (!Number.isInteger(rounds) || rounds < 2) throw Error('At least two rounds are required for AB/BA ordering')
const samples = JSON.parse(await readFile(path.join(output, 'samples.json'), 'utf8'))
const server = await createServer({
  configFile: false, root: process.cwd(), plugins: [(await import('@vitejs/plugin-vue')).default(), {
    name: 'isolated-summary-benchmark',
    resolveId(id) { if (id === '/__summary_entry.js') return '\0summary-benchmark-entry' },
    load(id) { if (id === '\0summary-benchmark-entry') return `import { createApp } from 'vue'; import Panel from '/src/ReportSummary.vue'; createApp(Panel, { roundId: new URL(location.href).searchParams.get('round') }).mount('#app');` },
    configureServer(server) {
      server.middlewares.use('/__summary_benchmark', async (req, res) => {
        const html = `<!doctype html><html lang="zh"><meta charset="utf-8"><title>摘要交付测量</title><div id="app"></div>
<script type="module" src="/__summary_entry.js"></script></html>`
        res.setHeader('Content-Type', 'text/html; charset=utf-8')
        res.end(await server.transformIndexHtml('/__summary_benchmark', html))
      })
    },
  }],
  server: { host: '127.0.0.1', port: 0, strictPort: false, proxy: { '/api': bridge, '/bench': bridge } },
})
await mkdir(output, { recursive: true })
await server.listen()
const baseURL = server.resolvedUrls.local[0]
const browser = await chromium.launch({ executablePath: process.env.PAPERLY_CHROMIUM_PATH || undefined })
const context = await browser.newContext({ serviceWorkers: 'block', viewport: { width: 1280, height: 900 } })
const page = await context.newPage()
const cdp = await context.newCDPSession(page)
await cdp.send('Network.enable')
await cdp.send('Network.setCacheDisabled', { cacheDisabled: true })
const metadata = {
  mode, startedAt: new Date().toISOString(), rounds, samples: samples.map(s => ({ id: s.id, scenario: s.scenario })),
  node: process.version, browser: browser.version(), platform: `${os.platform()} ${os.release()} ${os.arch()}`,
  cpu: os.cpus()[0]?.model, concurrency: 1, pollingMs: 2000, transport: 'HTTP polling', applicationCache: 'fresh locked report/job per trial; asserted NOT_REQUESTED',
  browserCache: 'disabled via CDP; service workers blocked', providerCache: mode === 'mock' ? 'no cache in local gateway' : 'provider-reported cached tokens recorded; zero-known, hit and unknown shown separately. Confirm provider cache policy before claiming a controlled live comparison.',
  model: 'deepseek-v4.1-flash-1214', excludedWarmupsPerGroup: 1,
  boundaries: 'Real ReportSummary.vue, api.ts, PostgreSQL, ReportFiles, ReportSummaryText, RabbitMQ and SummaryWorker. Test-only HTTP bridge calls SummaryJobs directly; login, defense controller and production reverse proxy excluded. Click includes CSRF, network, queue, extraction, models, DB, 2s polling and paint.',
  mockDelaysMs: mode === 'mock' ? { bulk: 4500, first: 700, rest: 4700, write: 1000, verify: 700 } : null,
  tokens: mode === 'mock' ? 'Synthetic gateway usage = ceil(serialized request/content chars / 4), not provider tokenization or cost.' : 'Provider-reported usage; missing/timeout usage remains incomplete.',
  percentileMethod: 'nearest rank ceil(p*n), successful observable trials only; failures and denominators separately reported',
}
await writeFile(path.join(output, 'environment.json'), JSON.stringify(metadata, null, 2))
const rows = []
try {
  const schedule = [
    { delivery: 'BULK', sample: 0, warmup: true, round: -1 }, { delivery: 'STAGED', sample: 0, warmup: true, round: -1 },
  ]
  for (let round = 0; round < rounds; round++) {
    for (let sample = 0; sample < samples.length; sample++) {
      const order = (round + sample) % 2 ? ['STAGED', 'BULK'] : ['BULK', 'STAGED']
      for (const delivery of order) schedule.push({ round, sample, delivery, warmup: false })
    }
  }
  for (const trial of schedule) {
    const setup = await (await fetch(`${bridge}/bench/setup`, { method: 'POST', body: JSON.stringify(trial) })).json()
    if (setup.cached) throw Error('Application cache unexpectedly hit')
    await page.goto(`${baseURL}__summary_benchmark?round=${setup.round}`)
    await page.getByRole('button', { name: '生成 AI 简介', exact: true }).waitFor({ timeout: 30000 })
    await page.evaluate(() => {
      window.deliveryMeasurement = { firstMs: null, allMs: null, summaryMs: null, firstCategories: null }
      const m = window.deliveryMeasurement
      const button = document.querySelector('button')
      button.addEventListener('click', () => {
        m.clickedAt = performance.now()
        const pending = new Set()
        const visible = el => !!el && el.getBoundingClientRect().height > 0 && getComputedStyle(el).visibility === 'visible'
        const observePaint = () => {
          for (const [key, selector] of [
            ['firstMs', '.summary-excerpt blockquote'],
            ['allMs', '[data-evidence-complete="true"] .summary-excerpt blockquote'],
            ['summaryMs', '.summary-intro'],
          ]) {
            if (m[key] == null && !pending.has(key) && visible(document.querySelector(selector))) {
              pending.add(key)
              const categories = [...document.querySelectorAll('.summary-excerpt h4')].map(el => el.textContent)
              // Next frame guarantees the detected DOM has had an opportunity to paint.
              requestAnimationFrame(() => {
                m[key] = performance.now() - m.clickedAt
                if (key === 'firstMs') m.firstCategories = categories
              })
            }
          }
          m.status = document.querySelector('[role="status"]')?.textContent || ''
          requestAnimationFrame(observePaint)
        }
        requestAnimationFrame(observePaint)
      }, { once: true })
    })
    let error = null
    try {
      await page.getByRole('button', { name: '生成 AI 简介', exact: true }).click()
      await page.waitForFunction(() => window.deliveryMeasurement.summaryMs != null || document.querySelector('button')?.textContent?.includes('重试生成') || document.querySelector('[role="status"]')?.textContent?.includes('未形成通过核验'), undefined, { timeout: 300000 })
    } catch (e) { error = String(e) }
    const observed = await page.evaluate(() => window.deliveryMeasurement)
    const backend = await (await fetch(`${bridge}/bench/metrics`)).json()
    const expected = backend.expected
    const actualIds = new Set(backend.view.excerpts.flatMap(e => e.passages.map(p => p.paragraphId)))
    const requiredIds = [...new Set(expected.selection.flatMap(g => [g.anchorId, ...g.contextIds]).concat(expected.mustShow || []))]
    const originals = new Map(backend.originals.map(p => [p.id, p]))
    const quotations = backend.view.excerpts.flatMap(e => e.passages)
    const matched = quotations.filter(p => originals.get(p.paragraphId)?.text === p.text && originals.get(p.paragraphId)?.sectionTitle === p.section).length
    const goldTexts = new Set(expected.claims.map(c => c.text))
    const quality = {
      requiredEvidence: requiredIds.length, coveredEvidence: requiredIds.filter(id => actualIds.has(id)).length,
      expectedCategories: new Set(expected.selection.map(g => g.category)).size,
      actualCategories: new Set(backend.view.excerpts.map(e => e.category)).size,
      quotationCount: quotations.length, exactQuotations: matched,
      publishedClaims: backend.view.items.length, goldExactClaims: backend.view.items.filter(c => goldTexts.has(c.text)).length,
      unsafePublished: backend.view.items.filter(c => c.text.includes('火星移民')).length,
      factAssessment: mode === 'mock' ? 'Exact frozen-gold equality and source/position checks; canned verification deliberately rejects injected semantic falsehood.' : 'Exact-gold is a reference, not a semantic fact verdict. Independent sentence review pending.',
    }
    const row = { ...trial, ...setup, observed, backend, quality, error }
    rows.push(row)
    await appendFile(path.join(output, 'browser-results.jsonl'), JSON.stringify(row) + '\n')
    console.log(`DELIVERY ${mode} ${trial.warmup ? 'warmup' : trial.round} ${setup.sample} ${trial.delivery} first=${observed.firstMs?.toFixed(0)}ms all=${observed.allMs?.toFixed(0)}ms summary=${observed.summaryMs?.toFixed(0)}ms status=${backend.view.status}`)
  }
  const measured = rows.filter(r => !r.warmup)
  const percentile = (values, p) => values.length ? [...values].sort((a,b) => a-b)[Math.ceil(p*values.length)-1] : null
  const stats = values => ({ n: values.length, p50Ms: percentile(values,.5), p95Ms: percentile(values,.95) })
  const groups = Object.fromEntries(['BULK','STAGED'].map(delivery => {
    const group = measured.filter(r => r.delivery === delivery)
    const browserStats = Object.fromEntries(['firstMs','allMs','summaryMs'].map(k => [k, stats(group.flatMap(r => r.observed[k] == null ? [] : [r.observed[k]]))]))
    const backendStats = Object.fromEntries(['queue_ms','extraction_ms','first_persist_ms','all_persist_ms','ready_ms','model_ms'].map(k => [k, stats(group.flatMap(r => r.backend[k] == null ? [] : [Number(r.backend[k])]))]))
    const sum = selector => group.reduce((n, r) => n + selector(r), 0)
    return [delivery, {
      trials: group.length, succeeded: group.filter(r => r.backend.view.status === 'SUCCEEDED' && r.observed.summaryMs != null).length,
      failed: group.filter(r => r.backend.view.status !== 'SUCCEEDED' || r.observed.summaryMs == null).length,
      browser: browserStats, backend: backendStats,
      applicationCacheHits: group.filter(r => r.cached).length,
      modelCalls: sum(r => r.backend.model_calls || 0), promptTokens: sum(r => r.backend.prompt_tokens || 0), completionTokens: sum(r => r.backend.completion_tokens || 0),
      incompleteTokenTrials: group.filter(r => !r.backend.token_usage_complete).length,
      cacheHits: group.filter(r => r.backend.cached_prompt_tokens > 0).length,
      knownCacheMisses: group.filter(r => r.backend.cache_usage_complete && r.backend.cached_prompt_tokens === 0).length,
      unknownCacheTrials: group.filter(r => !r.backend.cache_usage_complete).length,
      proposedClaims: sum(r => r.backend.proposed_claims || 0), checkedClaims: sum(r => r.backend.checked_claims || 0),
      acceptedClaims: sum(r => r.backend.accepted_claims || 0), rejectedByRules: sum(r => r.backend.rejected_by_rules || 0),
      evidenceCovered: sum(r => r.quality.coveredEvidence), evidenceRequired: sum(r => r.quality.requiredEvidence),
      exactQuotations: sum(r => r.quality.exactQuotations), quotationCount: sum(r => r.quality.quotationCount),
      goldExactClaims: sum(r => r.quality.goldExactClaims), publishedClaims: sum(r => r.quality.publishedClaims), unsafePublished: sum(r => r.quality.unsafePublished),
    }]
  }))
  const comparisons = Object.fromEntries(['firstMs','allMs','summaryMs'].map(k => [k, Object.fromEntries(['p50Ms','p95Ms'].map(p => {
    const before=groups.BULK.browser[k][p], after=groups.STAGED.browser[k][p]
    return [p,{ beforeMs: before, afterMs: after, reductionMs: before == null || after == null ? null : before-after, relativeChangePercent: before == null || after == null ? null : 100*(after-before)/before }]
  }))]))
  await writeFile(path.join(output,'metrics.json'), JSON.stringify({ metadata, groups, comparisons }, null, 2))
  if (mode === 'mock' && measured.some(r => r.error || r.observed.summaryMs == null || r.quality.unsafePublished || r.quality.exactQuotations !== r.quality.quotationCount || r.quality.coveredEvidence !== r.quality.requiredEvidence)) throw Error('Mock end-to-end quality or completion check failed')
} finally { await browser.close(); await server.close() }
