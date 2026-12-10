import { test } from 'node:test'
import assert from 'node:assert/strict'
import { ignoredZapRules, semgrepGate, zapGate } from './security-gates.mjs'

const finding = (severity, path = 'a.kt', line = 1) => ({ check_id: `rule.${severity}`, path, start: { line }, extra: { severity } })
const semgrep = (results, scanned = 10) => ({ paths: { scanned: Array.from({ length: scanned }, (_, i) => `f${i}`) }, results })

test('Semgrep blocks ERROR, HIGH and CRITICAL findings', () => {
  for (const severity of ['ERROR', 'HIGH', 'CRITICAL']) {
    const result = semgrepGate(semgrep([finding(severity)]))
    assert.equal(result.ok, false, severity)
  }
})

test('Semgrep prints WARNING, MEDIUM, LOW and INFO findings without blocking', () => {
  const result = semgrepGate(semgrep(['WARNING', 'MEDIUM', 'LOW', 'INFO'].map((s) => finding(s))))
  assert.equal(result.ok, true)
  assert.equal(result.lines.length, 5)
  assert.match(result.lines.at(-1), /4 findings, 0 blocking/)
})

test('Semgrep lists blocking findings first, then by file and line', () => {
  const result = semgrepGate(semgrep([finding('WARNING', 'a.kt'), finding('ERROR', 'b.kt', 9), finding('ERROR', 'b.kt', 2)]))
  assert.deepEqual(result.lines.slice(0, 3).map((l) => l.split(/\s+/)[1]), ['b.kt:2', 'b.kt:9', 'a.kt:1'])
})

test('a Semgrep scan that read no file fails, even with no finding', () => {
  const result = semgrepGate(semgrep([], 0))
  assert.equal(result.ok, false)
  assert.match(result.error, /scanned no file/)
})

const alert = (pluginid, riskcode) => ({ pluginid: String(pluginid), riskcode: String(riskcode), name: `rule ${pluginid}`, count: '1' })
const zap = (...alerts) => ({ site: [{ alerts }] })
const RULES = '# comment\n10055\tIGNORE\t(accepted CSP)\n10020\tWARN\t(not ignored)\n\n'

test('reads only the IGNOREd rule ids, not comments, blank lines or other actions', () => {
  assert.deepEqual([...ignoredZapRules(RULES)], ['10055'])
})

test('ZAP blocks a High alert, and not Medium, Low or Info', () => {
  assert.equal(zapGate(zap(alert(40012, 3)), '').ok, false)
  const result = zapGate(zap(alert(1, 2), alert(2, 1), alert(3, 0)), '')
  assert.equal(result.ok, true)
  assert.match(result.lines.at(-1), /3 alerts, 0 High/)
})

test('an IGNOREd rule is dropped, even when High', () => {
  const result = zapGate(zap(alert(10055, 3), alert(10020, 2)), RULES)
  assert.equal(result.ok, true)
  assert.equal(result.lines.length, 2)
})

test('a ZAP report with no site fails: the target was not reached', () => {
  for (const report of [{}, { site: [] }]) {
    const result = zapGate(report, '')
    assert.equal(result.ok, false)
    assert.match(result.error, /scanned no site/)
  }
})

test('a site with no alert is a pass', () => {
  assert.equal(zapGate({ site: [{ alerts: [] }] }, '').ok, true)
})
