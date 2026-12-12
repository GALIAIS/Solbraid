#!/usr/bin/env node
// Pool samples from a single device, build, runner and compilation mode.
import { readFileSync } from 'node:fs'
import { parseArgs } from 'node:util'

const { values, positionals: files } = parseArgs({
  options: { 'budget-ns': { type: 'string' } },
  allowPositionals: true,
})
const budget = Number(values['budget-ns'])
if (!files.length || (values['budget-ns'] !== undefined && !(Number.isSafeInteger(budget) && budget > 0))) {
  throw new Error('Usage: node tools/catalog-frames.mjs [--budget-ns 13666666] frames-1.tsv ...')
}

const seen = new Set()
const frames = []
let lost = 0
for (const file of files) {
  const [header, ...lines] = readFileSync(file, 'utf8').replace(/[\r\n]+$/, '').split(/\r?\n/)
  const keys = header.split('\t')
  if (!lines.length) throw new Error(`Empty run: ${file}`)
  const required = ['intendedVsyncNs', 'totalNs', 'deadlineNs', 'lostReports']
  if (new Set(keys).size !== keys.length || !required.every(k => keys.includes(k))) {
    throw new Error(`Invalid header: ${file}`)
  }
  for (const line of lines) {
    const items = line.split('\t')
    const { intendedVsyncNs: id, totalNs, deadlineNs, lostReports } =
      Object.fromEntries(keys.map((key, i) => [key, items[i]]))
    // Keep timestamps as strings. Nanoseconds since boot can exceed Number.MAX_SAFE_INTEGER.
    const total = Number(totalNs), deadline = Number(deadlineNs), drops = Number(lostReports)
    if (items.length !== keys.length || !/^[1-9]\d*$/.test(id) ||
        !/^[1-9]\d*$/.test(totalNs) || !Number.isSafeInteger(total) ||
        !/^-?\d+$/.test(deadlineNs) || !Number.isSafeInteger(deadline) ||
        !/^\d+$/.test(lostReports) || !Number.isSafeInteger(drops)) {
      throw new Error(`Invalid frame in ${file}: ${line}`)
    }
    if (seen.has(id)) throw new Error(`Duplicate vsync ${id} in ${file}`)
    seen.add(id)
    lost += drops
    frames.push({ total, deadline })
  }
}

const ms = frames.map(frame => frame.total / 1e6).sort((a, b) => a - b)
const percentile = q => Number(ms[Math.ceil(q * ms.length) - 1].toFixed(3))
const eligible = frames.filter(frame => frame.deadline > 0)
function misses(group, over) {
  const count = group.filter(over).length
  return {
    samples: group.length,
    over: count,
    percent: group.length ? Number((100 * count / group.length).toFixed(3)) : null,
  }
}
console.log(JSON.stringify({
  runs: files.length, frames: frames.length, lostReports: lost,
  durationMs: { p50: percentile(0.5), p90: percentile(0.9), p95: percentile(0.95), p99: percentile(0.99), max: percentile(1) },
  system: misses(eligible, f => f.total > f.deadline),
  fixed: budget ? { budgetNs: budget, ...misses(frames, f => f.total > budget) } : undefined,
}, null, 2))
