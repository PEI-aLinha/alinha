import { test } from 'node:test'
import assert from 'node:assert/strict'
import { check, lineCounters, parseArgs, underPrefix } from './check-coverage.mjs'

const pkg = (name, missed, covered) => `<package name="${name}">
  <class name="${name}/A"><counter type="LINE" missed="${missed}" covered="${covered}"/></class>
  <counter type="INSTRUCTION" missed="1" covered="1"/>
  <counter type="LINE" missed="${missed}" covered="${covered}"/>
</package>`
const report = (...packages) => `<?xml version="1.0"?><report name="x">${packages.join('')}<counter type="LINE" missed="0" covered="0"/></report>`

test('reads each package line counter, not its classes twice', () => {
  const { packages, total } = lineCounters(report(pkg('pt/alinha/core/audit', 1, 9), pkg('pt/alinha/core/tenant', 5, 5)))
  assert.deepEqual(packages.get('pt/alinha/core/audit'), { missed: 1, covered: 9 })
  assert.deepEqual(total, { missed: 6, covered: 14 })
})

test('a package bar covers its subpackages, not a sibling with the same prefix', () => {
  const { packages } = lineCounters(report(pkg('pt/alinha/core/tenant', 0, 10), pkg('pt/alinha/core/tenant/internal', 10, 0), pkg('pt/alinha/core/tenantx', 0, 100)))
  assert.deepEqual(underPrefix(packages, 'pt/alinha/core/tenant'), { missed: 10, covered: 10 })
})

test('passes and fails against the bars, and a package with no lines fails', () => {
  const xml = report(pkg('pt/alinha/core/audit', 1, 9), pkg('pt/alinha/core/tenant', 5, 5))
  const results = check(xml, { min: 70, packages: { 'pt/alinha/core/audit': 90, 'pt/alinha/core/tenant': 90, 'pt/alinha/core/nope': 90 } })
  assert.deepEqual(results.map((r) => [r.scope, r.ok]), [
    ['all', true], ['pt/alinha/core/audit', true], ['pt/alinha/core/tenant', false], ['pt/alinha/core/nope', false],
  ])
  assert.equal(results.at(-1).actual, null)
})

test('reads the command line', () => {
  assert.deepEqual(parseArgs(['r.xml', '--min', '70', '--package', 'pt/a=90']), { report: 'r.xml', options: { min: 70, packages: { 'pt/a': 90 } } })
  assert.throws(() => parseArgs(['r.xml', '--max', '1']), /Unknown option/)
  assert.throws(() => parseArgs([]), /Usage/)
})
