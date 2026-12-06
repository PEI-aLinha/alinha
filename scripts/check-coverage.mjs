#!/usr/bin/env node
// Checks line coverage in a Kover (JaCoCo-format) XML report: the whole report, and packages that need a higher bar
// (RNF19, #41). Kover's own rules cannot set a bar per package, so CI runs this after `koverXmlReport`.
//
//   node scripts/check-coverage.mjs <report.xml> [--min 70] [--package pt/alinha/core/audit=90 ...]
//
// A package bar covers the package and its subpackages. A package with no lines in the report fails: a typo must not
// pass silently. Exit code 1 when any bar is missed, with one line per result.
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'

/** Line counters per package (`pt/alinha/core/audit` → { missed, covered }) and for the whole report. */
export function lineCounters(xml) {
  const packages = new Map()
  for (const match of xml.matchAll(/<package name="([^"]+)">([\s\S]*?)<\/package>/g)) {
    const [, name, body] = match
    // The package's own LINE counter is the last direct <counter type="LINE"> in its body.
    const counters = [...body.matchAll(/<counter type="LINE" missed="(\d+)" covered="(\d+)"\/>/g)]
    const last = counters.at(-1)
    if (last) packages.set(name, { missed: Number(last[1]), covered: Number(last[2]) })
  }
  const total = [...packages.values()].reduce((t, c) => ({ missed: t.missed + c.missed, covered: t.covered + c.covered }), { missed: 0, covered: 0 })
  return { packages, total }
}

const percent = ({ missed, covered }) => (missed + covered === 0 ? null : (100 * covered) / (missed + covered))

/** Sums every package under `prefix` (the package itself and its subpackages). */
export function underPrefix(packages, prefix) {
  let missed = 0
  let covered = 0
  for (const [name, c] of packages) {
    if (name === prefix || name.startsWith(`${prefix}/`)) {
      missed += c.missed
      covered += c.covered
    }
  }
  return { missed, covered }
}

/** One result per bar: `{ scope, actual, min, ok }`; `actual` is null when the scope has no lines. */
export function check(xml, { min, packages: bars = {} }) {
  const { packages, total } = lineCounters(xml)
  const results = []
  if (min != null) {
    const actual = percent(total)
    results.push({ scope: 'all', actual, min, ok: actual != null && actual >= min })
  }
  for (const [prefix, bar] of Object.entries(bars)) {
    const actual = percent(underPrefix(packages, prefix))
    results.push({ scope: prefix, actual, min: bar, ok: actual != null && actual >= bar })
  }
  return results
}

export function parseArgs(argv) {
  const [report, ...rest] = argv
  const options = { min: null, packages: {} }
  for (let i = 0; i < rest.length; i += 2) {
    const [flag, value] = [rest[i], rest[i + 1]]
    if (flag === '--min') options.min = Number(value)
    else if (flag === '--package') {
      const [prefix, bar] = value.split('=')
      options.packages[prefix] = Number(bar)
    } else throw new Error(`Unknown option ${flag}`)
  }
  if (!report) throw new Error('Usage: check-coverage.mjs <report.xml> [--min N] [--package prefix=N ...]')
  return { report, options }
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { report, options } = parseArgs(process.argv.slice(2))
  const results = check(readFileSync(report, 'utf8'), options)
  for (const r of results) {
    const actual = r.actual == null ? 'no lines' : `${r.actual.toFixed(1)}%`
    console.log(`${r.ok ? 'ok  ' : 'FAIL'} ${r.scope}: ${actual} (min ${r.min}%)`)
  }
  if (results.some((r) => !r.ok)) process.exit(1)
}
