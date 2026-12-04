// Run with: pnpm test
import { after, describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { checkEventConsumers, documentedConsumers, manifestConsumes, listenedEvents } from './check-event-consumers.mjs'

const root = resolve(import.meta.dirname, '..')

const catalogue = (rows) => `# Domain events

## Catalogue

| Event | Published by | Consumed by | Planned consumers | Fields | Issue |
|---|---|---|---|---|---|
${rows.join('\n')}

## Declaring events in the plugin
`

describe('documentedConsumers', () => {
  it('reads each event with its consumers, ignoring the notes in brackets and "none yet"', () => {
    const md = catalogue([
      '| `OrganizationRegistered` | organization | organization (automatic consultant assignment) | | `organizationId` | x |',
      '| `ConsultantAssigned` | organization | dashboard-reports, notifications ("new client assigned", the Designated Officer too) | | `organizationId` | x |',
      '| `TaskCompleted` | organization | none yet | notifications (#9) | `taskId` | x |',
      '| `JobCompleted` / `JobFailed` | core (`core.jobs`) | the plugin that dispatched the job (filter by `requestedBy`) | | `jobId` | x |',
    ])

    assert.deepEqual(documentedConsumers(md), [
      { event: 'OrganizationRegistered', consumers: ['organization'] },
      { event: 'ConsultantAssigned', consumers: ['dashboard-reports', 'notifications'] },
      { event: 'TaskCompleted', consumers: [] },
      { event: 'JobCompleted', consumers: ['the plugin that dispatched the job'] },
      { event: 'JobFailed', consumers: ['the plugin that dispatched the job'] },
    ])
  })

  it('fails when the catalogue table is missing, so a renamed heading cannot turn the check off', () => {
    assert.throws(() => documentedConsumers('# Domain events\n'), /catalogue table/)
  })
})

describe('manifestConsumes', () => {
  it('reads an empty list, a flow list and a block list', () => {
    assert.deepEqual(manifestConsumes('id: a\nconsumes: []      # events it consumes\npermissions: []\n'), [])
    assert.deepEqual(manifestConsumes('consumes: [RiskRegistered, ConsultantAssigned]\n'), ['RiskRegistered', 'ConsultantAssigned'])
    assert.deepEqual(
      manifestConsumes('consumes:         # read models\n  - AssessmentEvaluated\n  - RiskRegistered  # count\npermissions:\n  - x:read\n'),
      ['AssessmentEvaluated', 'RiskRegistered'],
    )
  })
})

describe('listenedEvents', () => {
  it('finds the parameter type of every annotated listener, and nothing else', () => {
    const source = `
      @Async
      @TransactionalEventListener
      fun on(event: ConsultantAssigned) = tenants.runAs(event) { }

      @ApplicationModuleListener
      fun handle(e: pt.alinha.assessment.events.AssessmentSubmitted) { }

      @EventListener
      fun onStartup(event: ApplicationReadyEvent) { }

      fun notAListener(event: RiskRegistered) { }
    `
    assert.deepEqual([...listenedEvents(source)].sort(), ['ApplicationReadyEvent', 'AssessmentSubmitted', 'ConsultantAssigned'])
  })
})

describe('listenedEvents, against false positives', () => {
  it('ignores a listener that is only commented out, documented or quoted', () => {
    const source = `
      /** Not a @TransactionalEventListener: called by the one below. */
      fun helper(event: RiskRegistered) { }

      // @EventListener
      // fun on(event: ConsultantAssigned) { }
      fun other(event: ConsultantAssigned) { }

      /*
      @ApplicationModuleListener
      fun on(event: AssessmentSubmitted) { }
      */
      val note = "@EventListener fun on(event: EvidenceCollected)"
    `
    assert.deepEqual([...listenedEvents(source)], [])
  })

  it('only takes the function the annotation is on', () => {
    const source = `
      @EventListener
      class NotAFunction

      fun plain(event: RiskRegistered) { }
    `
    assert.deepEqual([...listenedEvents(source)], [])
  })

  it('accepts arguments, further annotations, comments and modifiers between the annotation and the function', () => {
    const source = `
      @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, condition = "#e.isNew()")
      // runs after the commit
      @Async("events")
      @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = [Exception::class])
      internal fun on(e: RiskRegistered) { }

      @EventListener(classes = arrayOf(ConsultantAssigned::class))
      override fun handle(event: ConsultantAssigned) { }

      private val url = "https://example.test" // a "//" in a string is not a comment
      @ApplicationModuleListener fun inline(event: AssessmentSubmitted) { }
    `
    assert.deepEqual([...listenedEvents(source)].sort(), ['AssessmentSubmitted', 'ConsultantAssigned', 'RiskRegistered'])
  })
})

describe('checkEventConsumers', () => {
  const tmp = mkdtempSync(join(tmpdir(), 'alinha-events-'))
  after(() => rmSync(tmp, { recursive: true, force: true }))

  const plugin = (id, consumes, source) => {
    const dir = join(tmp, 'plugins/feature', id)
    mkdirSync(join(dir, 'backend/src/main/kotlin'), { recursive: true })
    writeFileSync(join(dir, 'plugin.yaml'), `id: ${id}\nconsumes: [${consumes.join(', ')}]\n`)
    writeFileSync(join(dir, 'backend/src/main/kotlin/Listeners.kt'), source)
  }
  plugin('notifications', ['ConsultantAssigned'], '@TransactionalEventListener\nfun on(event: ConsultantAssigned) {}\n')
  plugin('dashboard-reports', ['RiskRegistered'], '@TransactionalEventListener\nfun on(event: RiskRegistered) {}\n')
  plugin('assessment', [], '')
  mkdirSync(join(tmp, 'plugins/provider/not-initialised'), { recursive: true })

  const docs = (rows) => {
    mkdirSync(join(tmp, 'docs'), { recursive: true })
    writeFileSync(join(tmp, 'docs/events.md'), catalogue(rows))
  }

  it('passes when every documented consumer declares and listens to the event, and every declared one is documented', () => {
    docs([
      '| `ConsultantAssigned` | organization | notifications | | x | x |',
      '| `RiskRegistered` | risk-assets | dashboard-reports | | x | x |',
      '| `EvidenceCollected` | providers | none yet | assessment (assessment#10) | x | x |',
    ])
    assert.deepEqual(checkEventConsumers(tmp), [])
  })

  it('reports a documented consumer without a listener or without the event in consumes', () => {
    docs([
      '| `ConsultantAssigned` | organization | notifications, dashboard-reports | | x | x |',
      '| `RiskRegistered` | risk-assets | dashboard-reports | | x | x |',
      '| `EvidenceCollected` | providers | assessment | | x | x |',
    ])
    assert.deepEqual(checkEventConsumers(tmp), [
      'ConsultantAssigned: dashboard-reports has no listener for it',
      'ConsultantAssigned: dashboard-reports does not list it in plugin.yaml consumes',
      'EvidenceCollected: assessment has no listener for it',
      'EvidenceCollected: assessment does not list it in plugin.yaml consumes',
    ])
  })

  it('reports a consumed event that the catalogue does not name the plugin for', () => {
    docs(['| `ConsultantAssigned` | organization | notifications | | x | x |', '| `RiskRegistered` | risk-assets | none yet | | x | x |'])
    assert.deepEqual(checkEventConsumers(tmp), [
      'RiskRegistered: dashboard-reports consumes it (plugin.yaml) but docs/events.md does not list it as a consumer',
    ])
  })

  it('reports a consumer that is not a plugin of this checkout, so a typo cannot pass', () => {
    docs([
      '| `ConsultantAssigned` | organization | notifications, notification | | x | x |',
      '| `RiskRegistered` | risk-assets | dashboard-reports | | x | x |',
    ])
    assert.deepEqual(checkEventConsumers(tmp), ['ConsultantAssigned: "notification" is not a plugin (plugins/<kind>/<id>)'])
  })

  it('names an uninitialised submodule instead of reporting it as missing listeners', () => {
    docs(['| `ConsultantAssigned` | organization | not-initialised | | x | x |'])
    assert.deepEqual(checkEventConsumers(tmp).sort(), [
      'ConsultantAssigned: plugins/provider/not-initialised is empty: run git submodule update --init --recursive',
      'RiskRegistered: dashboard-reports consumes it (plugin.yaml) but docs/events.md does not list it as a consumer',
      'ConsultantAssigned: notifications consumes it (plugin.yaml) but docs/events.md does not list it as a consumer',
    ].sort())
  })
})

describe('docs/events.md in this checkout', () => {
  it('is true: the CLI exits 0', () => {
    const run = spawnSync(process.execPath, [join(root, 'scripts/check-event-consumers.mjs')], { cwd: root, encoding: 'utf8' })
    assert.equal(run.status, 0, run.stderr)
  })
})

describe('the command line', () => {
  // A space in the path is percent-encoded in import.meta.url, and a symlink differs from it too.
  const temp = mkdtempSync(join(tmpdir(), 'event consumers '))
  after(() => rmSync(temp, { recursive: true, force: true }))
  const repo = join(temp, 'repo')
  mkdirSync(join(repo, 'scripts'), { recursive: true })
  mkdirSync(join(repo, 'docs'))
  copyFileSync(join(root, 'scripts/check-event-consumers.mjs'), join(repo, 'scripts/check-event-consumers.mjs'))
  writeFileSync(join(repo, 'docs/events.md'), catalogue(['| `TaskCompleted` | organization | none yet | | `taskId` | x |']))
  symlinkSync(repo, join(temp, 'link'))

  const run = (script, cwd) => spawnSync(process.execPath, [script], { cwd, encoding: 'utf8' })

  for (const [name, script, cwd] of [
    ['a path with a space', join(repo, 'scripts/check-event-consumers.mjs'), temp],
    ['a relative path', 'scripts/check-event-consumers.mjs', repo],
    ['a symlinked path', join(temp, 'link/scripts/check-event-consumers.mjs'), temp],
  ]) {
    it(`runs the check when started by ${name}`, () => {
      const result = run(script, cwd)

      assert.equal(result.status, 0, result.stderr)
      assert.match(result.stdout, /every documented consumer has a listener/)
    })
  }
})
