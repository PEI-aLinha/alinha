import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'check-submodules.sh')
const GIT = ['-c', 'user.name=t', '-c', 'user.email=t@example.test', '-c', 'commit.gpgsign=false', '-c', 'protocol.file.allow=always']

const run = (cwd, ...args) => execFileSync('git', [...GIT, ...args], { cwd, stdio: 'pipe', encoding: 'utf8' })

// A plugin repo with two commits on main, and a root repo whose submodule points at the first one.
function repositories(t) {
  const base = mkdtempSync(join(tmpdir(), 'submodules-'))
  t.after(() => rmSync(base, { recursive: true, force: true }))
  const plugin = join(base, 'plugin')
  mkdirSync(plugin)
  run(plugin, 'init', '-q', '-b', 'main')
  writeFileSync(join(plugin, 'a.txt'), '1\n')
  run(plugin, 'add', '-A')
  run(plugin, 'commit', '-q', '-m', 'first')
  const first = run(plugin, 'rev-parse', 'HEAD').trim()

  const root = join(base, 'root')
  mkdirSync(join(root, 'scripts'), { recursive: true })
  run(root, 'init', '-q', '-b', 'main')
  copyFileSync(SCRIPT, join(root, 'scripts/check-submodules.sh'))
  run(root, 'submodule', 'add', '-q', plugin, 'plugins/feature/demo')

  const advance = (message) => {
    writeFileSync(join(plugin, `${message}.txt`), `${message}\n`)
    run(plugin, 'add', '-A')
    run(plugin, 'commit', '-q', '-m', message)
  }
  const check = (...args) => spawnSync('bash', [join(root, 'scripts/check-submodules.sh'), ...args], {
    cwd: root, encoding: 'utf8', env: { ...process.env, GIT_CONFIG_COUNT: '1', GIT_CONFIG_KEY_0: 'protocol.file.allow', GIT_CONFIG_VALUE_0: 'always' },
  })
  return { advance, check, first, pluginDir: join(root, 'plugins/feature/demo') }
}

test('accepts a pointer that is the plugin main', (t) => {
  const repo = repositories(t)

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stdout, /ok .*plugins\/feature\/demo/)
})

test('refuses a pointer that is not on the plugin main', (t) => {
  const repo = repositories(t)
  run(repo.pluginDir, 'checkout', '-q', '-b', 'local')
  writeFileSync(join(repo.pluginDir, 'b.txt'), 'x\n')
  run(repo.pluginDir, 'add', '-A')
  run(repo.pluginDir, 'commit', '-q', '-m', 'local only')

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /is not on the plugin repo's main/)
})

test('warns about a pointer behind main, listing the missing commits, and passes on a PR (alinha#203)', (t) => {
  const repo = repositories(t)
  repo.advance('second change')

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stdout, /behind/)
  assert.match(result.stdout, /second change/)
})

test('fails a release when a pointer is behind main, listing the missing commits (alinha#203)', (t) => {
  const repo = repositories(t)
  repo.advance('second change')

  const result = repo.check('--release')

  assert.equal(result.status, 1)
  assert.match(result.stdout, /behind/)
  assert.match(result.stdout, /second change/)
})

test('a release passes when every pointer is current', (t) => {
  const repo = repositories(t)

  assert.equal(repo.check('--release').status, 0)
})

test('refuses an unknown option', (t) => {
  const repo = repositories(t)

  assert.equal(repo.check('--nope').status, 2)
})
