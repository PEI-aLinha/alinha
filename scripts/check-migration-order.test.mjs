import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'check-migration-order.sh')
const DIR = 'src/main/resources/db/migration/risk'
const migration = (version, name = 'change') => `${DIR}/V${version}__risk_${name}.sql`

// A repo whose origin/main already has one migration; the PR is committed on top of it.
function repository(t) {
  const root = mkdtempSync(join(tmpdir(), 'migration-order-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const git = (...args) =>
    execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', '-c', 'commit.gpgsign=false', ...args], {
      cwd: root,
      stdio: 'pipe',
    })
  const commit = (files) => {
    for (const [path, content] of Object.entries(files)) {
      mkdirSync(dirname(join(root, path)), { recursive: true })
      if (content === null) rmSync(join(root, path))
      else writeFileSync(join(root, path), content)
    }
    git('add', '-A')
    git('commit', '-q', '-m', 'change')
  }
  git('init', '-q')
  mkdirSync(join(root, 'scripts'))
  copyFileSync(SCRIPT, join(root, 'scripts/check.sh'))
  commit({ [migration('20261130130000', 'first')]: 'select 1;\n' })
  git('update-ref', 'refs/remotes/origin/main', 'HEAD')
  return {
    commit,
    mainIsHere: () => git('update-ref', 'refs/remotes/origin/main', 'HEAD'),
    check: (...args) => spawnSync('bash', [join(root, 'scripts/check.sh'), ...args], { encoding: 'utf8' }),
    root,
  }
}

test('accepts a new migration newer than the highest on main', (t) => {
  const repo = repository(t)
  repo.commit({ [migration('20261201090000')]: 'select 2;\n' })

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('refuses a new migration older than one already on main', (t) => {
  const repo = repository(t)
  repo.commit({ [migration('20261126200000')]: 'select 2;\n' })

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /V20261126200000__risk_change\.sql/)
  assert.match(result.stdout, /V20261130130000/)
})

test('refuses a new migration with the same version as one on main', (t) => {
  const repo = repository(t)
  repo.commit({ [migration('20261130130000', 'other')]: 'select 2;\n' })

  assert.equal(repo.check().status, 1)
})

test('refuses a change to a migration that is already on main', (t) => {
  const repo = repository(t)
  repo.commit({ [migration('20261130130000', 'first')]: 'select 3;\n' })

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /already on main/)
})

test('ignores changes that touch no migration', (t) => {
  const repo = repository(t)
  repo.commit({ 'README.md': 'hello\n' })

  assert.equal(repo.check().status, 0)
})

test('uses the highest version on main after main has moved', (t) => {
  const repo = repository(t)
  repo.commit({ [migration('20261201090000', 'mine')]: 'select 2;\n' })
  repo.mainIsHere() // simulates main moving: only the PR's own migration is "added" relative to this
  repo.commit({ [migration('20261126200000', 'late')]: 'select 4;\n' })

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /V20261126200000__risk_late\.sql/)
})

const renameFirst = { [migration('20261130130000', 'first')]: null, [migration('20261201090000', 'first')]: 'select 1;\n' }

test('accepts the rename of a migration listed in the exceptions file', (t) => {
  const repo = repository(t)
  repo.commit({ ...renameFirst, 'scripts/migration-exceptions.txt': `# why\n${migration('20261130130000', 'first')}\n` })

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('matches an exception under the repository path passed as argument', (t) => {
  const repo = repository(t)
  const path = `${repo.root}/${migration('20261130130000', 'first')}`
  repo.commit({ ...renameFirst, 'scripts/migration-exceptions.txt': `${path}\n` })

  const result = repo.check(repo.root)

  assert.equal(result.status, 0, result.stdout + result.stderr)
})
