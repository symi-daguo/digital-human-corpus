/**
 * symi-corpus —— 让 DeepSeek Harness 读到本机数字人 App 的语料。
 *
 * ## 数据来源
 * 数字人 App 在本机起了一个 HTTP 服务（默认 http://127.0.0.1:8089），
 * 除 /health 外都要 X-API-Key。三个端点：
 *
 *   GET /api/v1/report/{yyyy-MM-dd}   → {raw, clean, summary, summary_cards}
 *   GET /api/v1/search?q=&limit=      → 关键词检索
 *   GET /api/v1/segments?limit=&offset= → 最近段（含 speaker/status）
 *
 * ## 配置
 * 两个值从环境变量读，避免硬编码：
 *   SYMI_CORPUS_BASE  （默认 http://127.0.0.1:8089）
 *   SYMI_CORPUS_KEY   （必填，App 设置页「Agent 接入 → API 密钥」）
 *
 * ## ⚠️ 待验证
 * `ctx.commands.register` 的签名是按 dsh-plugin 0.15 schema 推断的，
 * 尚未在真机 DSH 上跑通。装之前先看 docs/plugin-admission-and-development.md
 * 或 ds-harness-remote 的 packages/plugin/dist/index.js 确认真实 API。
 */

const BASE = process.env.SYMI_CORPUS_BASE || 'http://127.0.0.1:8089'
const KEY = process.env.SYMI_CORPUS_KEY || ''

async function api(path) {
  const res = await fetch(`${BASE}${path}`, { headers: { 'X-API-Key': KEY } })
  if (!res.ok) throw new Error(`HTTP ${res.status}: ${await res.text()}`)
  return res.json()
}

function today() {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

export default function apply(ctx) {
  ctx.commands.register('symi.corpus', {
    description: '查询数字人语料：日报 / 检索 / 最近段',
    async handler(args) {
      const sub = (args[0] || 'today').toLowerCase()

      if (sub === 'today' || /^\d{4}-\d{2}-\d{2}$/.test(sub)) {
        const date = sub === 'today' ? today() : sub
        const r = await api(`/api/v1/report/${date}`)
        return {
          date,
          raw: r.raw || '',
          clean: r.clean || '',
          summary: r.summary || '',
          cards: r.summary_cards || '',
        }
      }

      if (sub === 'search') {
        const q = args.slice(1).join(' ') || args[1] || ''
        if (!q) throw new Error('用法: /symi.corpus search <关键词>')
        const r = await api(`/api/v1/search?q=${encodeURIComponent(q)}&limit=20`)
        return r
      }

      if (sub === 'recent') {
        const n = Number(args[1]) || 10
        const r = await api(`/api/v1/segments?limit=${n}`)
        return r
      }

      throw new Error('用法: /symi.corpus [today|YYYY-MM-DD|search <词>|recent <n>]')
    },
  })
}
