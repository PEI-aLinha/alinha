#!/usr/bin/env node
// The pass/fail rules of the security scans (alinha#38, docs/security-checks.md), kept here so they have tests:
//
//   node scripts/security-gates.mjs semgrep <semgrep.json>
//   node scripts/security-gates.mjs zap <zap-report.json> <deploy/zap/rules.tsv>
//
// Prints one line per finding, blocking ones first, then a summary. Exit code 1 when the gate fails.
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'

/**
 * Semgrep rules use ERROR/WARNING/INFO, or the newer CRITICAL/HIGH/MEDIUM/LOW. The rule sets are fetched at run time and
 * not pinned, and WARNING is the bulk of the OWASP set: blocking on it would let a new upstream rule turn any PR red.
 * WARNING and below are printed for review, not blocking.
 */
export const SEMGREP_BLOCKING = new Set(['ERROR', 'CRITICAL', 'HIGH'])

/** `{ lines, ok, error }` for a Semgrep JSON report. A scan that read no file fails: a broken checkout, not a pass. */
export function semgrepGate(report) {
  const scanned = report.paths?.scanned?.length ?? 0
  const results = report.results ?? []
  const blocking = (r) => SEMGREP_BLOCKING.has(r.extra.severity)
  const sorted = [...results].sort((a, b) =>
    Number(blocking(b)) - Number(blocking(a)) || a.path.localeCompare(b.path) || a.start.line - b.start.line)
  const lines = sorted.map((r) => `${r.extra.severity.padEnd(8)} ${r.path}:${r.start.line}  ${r.check_id}`)
  const errors = results.filter(blocking).length
  lines.push(`Semgrep: ${scanned} files, ${results.length} findings, ${errors} blocking (${[...SEMGREP_BLOCKING].join(', ')})`)
  if (scanned === 0) return { lines, ok: false, error: 'Semgrep scanned no file: a broken checkout or exclude pattern, not a clean result' }
  if (errors > 0) return { lines, ok: false, error: 'fix each blocking finding above, or mark a false positive (docs/security-checks.md)' }
  return { lines, ok: true }
}

const RISK = { 3: 'High', 2: 'Medium', 1: 'Low', 0: 'Info' }

/** Rule ids marked IGNORE in deploy/zap/rules.tsv (`<id>\tIGNORE\t(<why>)`; `#` starts a comment line). */
export function ignoredZapRules(tsv) {
  return new Set(
    tsv.split('\n')
      .filter((line) => line.trim() && !line.startsWith('#'))
      .map((line) => line.split('\t'))
      .filter(([, action]) => action?.trim() === 'IGNORE')
      .map(([id]) => id.trim()),
  )
}

/**
 * `{ lines, ok, error }` for a ZAP JSON report. Its alerts include those of IGNOREd rules (`-c` only changes
 * zap-baseline.py's own summary), so they are dropped here. A High alert blocks, and so does a report with no site: the
 * spider reached nothing, which is a broken target, not a clean result.
 */
export function zapGate(report, rulesTsv) {
  const ignored = ignoredZapRules(rulesTsv)
  const sites = report.site ?? []
  const alerts = sites.flatMap((site) => site.alerts ?? []).filter((a) => !ignored.has(String(a.pluginid)))
  const sorted = [...alerts].sort((a, b) => Number(b.riskcode) - Number(a.riskcode))
  const lines = sorted.map((a) => `${RISK[a.riskcode].padEnd(6)} ${String(a.pluginid).padStart(6)}  ${a.name} (${a.count})`)
  const high = alerts.filter((a) => String(a.riskcode) === '3').length
  lines.push(`ZAP baseline: ${alerts.length} alerts, ${high} High (blocking)`)
  if (sites.length === 0) return { lines, ok: false, error: 'ZAP scanned no site: the target was not reached, not a clean result' }
  if (high > 0) return { lines, ok: false, error: 'fix each High alert above, or IGNORE its rule in deploy/zap/rules.tsv with the reason' }
  return { lines, ok: true }
}

function main([scan, report, rules]) {
  const json = JSON.parse(readFileSync(report, 'utf8'))
  let result
  if (scan === 'semgrep') result = semgrepGate(json)
  else if (scan === 'zap') result = zapGate(json, readFileSync(rules, 'utf8'))
  else throw new Error(`unknown scan "${scan}": semgrep or zap`)
  result.lines.forEach((line) => console.log(line))
  if (!result.ok) {
    console.error(`ERROR: ${result.error}`)
    process.exit(1)
  }
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) main(process.argv.slice(2))
