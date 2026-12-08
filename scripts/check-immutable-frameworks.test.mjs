import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'check-immutable-frameworks.sh')
const CATALOGUE = 'frameworks/nis2-qnrcs/v1/catalogue.yaml'

// A repo with one released version on origin/main; `main` then moves as the test says, and the PR is on top of it.
function repository(t) {
  const root = mkdtempSync(join(tmpdir(), 'immutable-'))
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
  commit({ [CATALOGUE]: 'one\n', 'frameworks/RELEASES': '# released\nnis2-qnrcs/v1\n' })
  return {
    commit,
    mainIsHere: () => git('update-ref', 'refs/remotes/origin/main', 'HEAD'),
    check: () => spawnSync('bash', [join(root, 'scripts/check.sh')], { encoding: 'utf8' }),
  }
}

test('refuses a change to a released version', (t) => {
  const repo = repository(t)
  repo.mainIsHere()
  repo.commit({ [CATALOGUE]: 'two\n' })

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /released version 'nis2-qnrcs\/v1'/)
})

test('keeps protecting a version that main no longer lists', (t) => {
  const repo = repository(t)
  repo.commit({ 'frameworks/RELEASES': '# unlisted\n' })
  repo.mainIsHere()
  repo.commit({ [CATALOGUE]: null })

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /released version 'nis2-qnrcs\/v1'/)
})

const MAP = 'frameworks/nis2-qnrcs/evidence-v1.yaml'
const map = (mappingVersion, check) => `framework: nis2-qnrcs\ncatalogueVersion: 1\nmappingVersion: ${mappingVersion}\n# ${check}\n`

test('refuses a changed evidence map that keeps its mappingVersion', (t) => {
  const repo = repository(t)
  repo.commit({ [MAP]: map(1, 'branch_protection') })
  repo.mainIsHere()
  repo.commit({ [MAP]: map(1, 'required_reviews') })

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /evidence-v1\.yaml changed but its mappingVersion did not go up \(1 -> 1\)/)
})

test('accepts a changed evidence map with a higher mappingVersion, and a new map', (t) => {
  const repo = repository(t)
  repo.commit({ [MAP]: map(1, 'branch_protection') })
  repo.mainIsHere()
  repo.commit({ [MAP]: map(2, 'required_reviews'), 'frameworks/soc-cmm/evidence-v1.yaml': map(1, 'new') })

  assert.equal(repo.check().status, 0)
})

test('accepts a new version next to a released one', (t) => {
  const repo = repository(t)
  repo.mainIsHere()
  repo.commit({ 'frameworks/nis2-qnrcs/v2/catalogue.yaml': 'new\n' })

  assert.equal(repo.check().status, 0)
})
