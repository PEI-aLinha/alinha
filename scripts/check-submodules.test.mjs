import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'check-submodules.sh')
const PLUGIN = 'plugins/feature/demo'
const MIGRATION = 'backend/src/main/resources/db/migration/demo/V20260101000000__demo_init.sql'
const RENAMED = 'backend/src/main/resources/db/migration/demo/V20260102000000__demo_init.sql'

function git(cwd, ...args) {
  const config = ['user.name=t', 'user.email=t@example.test', 'commit.gpgsign=false', 'protocol.file.allow=always']
  return execFileSync('git', [...config.flatMap((entry) => ['-c', entry]), ...args], {
    cwd,
    stdio: 'pipe',
    encoding: 'utf8',
  }).trim()
}

function commit(cwd, files) {
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(dirname(join(cwd, path)), { recursive: true })
    if (content === null) rmSync(join(cwd, path))
    else writeFileSync(join(cwd, path), content)
  }
  git(cwd, 'add', '-A')
  git(cwd, 'commit', '-q', '--allow-empty', '-m', 'change')
  return git(cwd, 'rev-parse', 'HEAD')
}

// A plugin repo with one migration on its main, and a root repo whose origin/main points at that commit.
function repositories(t) {
  const sandbox = mkdtempSync(join(tmpdir(), 'submodules-'))
  t.after(() => rmSync(sandbox, { recursive: true, force: true }))
  const plugin = join(sandbox, 'plugin')
  const root = join(sandbox, 'root')
  mkdirSync(plugin)
  mkdirSync(join(root, 'scripts'), { recursive: true })

  git(plugin, 'init', '-q', '-b', 'main')
  const first = commit(plugin, { 'README.md': 'demo\n' })
  const released = commit(plugin, { [MIGRATION]: 'create table demo ();\n' })

  git(root, 'init', '-q', '-b', 'main')
  copyFileSync(SCRIPT, join(root, 'scripts/check-submodules.sh'))
  git(root, 'submodule', 'add', '-q', plugin, PLUGIN)
  commit(root, {})
  git(root, 'update-ref', 'refs/remotes/origin/main', 'HEAD')

  const checkout = join(root, PLUGIN)
  return {
    first,
    released,
    pluginCommit: (files) => commit(plugin, files),
    pluginGit: (...args) => git(plugin, ...args),
    rootCommit: (files) => commit(root, files),
    rootGit: (...args) => git(root, ...args),
    pointAt: (sha) => {
      git(checkout, 'fetch', '-q', 'origin')
      git(checkout, 'checkout', '-q', sha)
      git(root, 'add', PLUGIN)
      git(root, 'commit', '-q', '--allow-empty', '-m', 'pointer')
    },
    // Moves only the base branch's pointer; the submodule checkout stays where it is.
    baseAt: (sha) => {
      git(root, 'update-index', '--cacheinfo', `160000,${sha},${PLUGIN}`)
      git(root, 'commit', '-q', '-m', 'base pointer')
      git(root, 'update-ref', 'refs/remotes/origin/main', 'HEAD')
    },
    check: (env = {}, ...args) =>
      spawnSync('bash', [join(root, 'scripts/check-submodules.sh'), ...args], {
        cwd: root,
        encoding: 'utf8',
        env: { ...process.env, ...env },
      }),
  }
}

test('accepts a pointer that moves forward and keeps the migrations', (t) => {
  const repo = repositories(t)
  repo.pointAt(repo.pluginCommit({ 'README.md': 'more\n' }))

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('refuses a pointer that is not on the plugin main', (t) => {
  const repo = repositories(t)
  repo.pluginGit('switch', '-q', '-c', 'feat/unmerged')
  const unmerged = repo.pluginCommit({ 'README.md': 'unmerged\n' })
  repo.pluginGit('switch', '-q', 'main')
  repo.pointAt(unmerged)

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /is not on the plugin repo's main/)
})

test('refuses a pointer that moves backwards', (t) => {
  const repo = repositories(t)
  repo.pointAt(repo.first)

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /does not contain .* the pointer on the base branch/)
})

test('accepts a rollback listed as a pointer exception', (t) => {
  const repo = repositories(t)
  repo.rootCommit({ 'scripts/migration-exceptions.txt': `pointer ${PLUGIN} ${repo.first}\n${PLUGIN}/${MIGRATION}\n` })
  repo.pointAt(repo.first)

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('still checks the migrations of a listed rollback', (t) => {
  const repo = repositories(t)
  repo.rootCommit({ 'scripts/migration-exceptions.txt': `pointer ${PLUGIN} ${repo.first}\n` })
  repo.pointAt(repo.first)

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /V20260101000000__demo_init\.sql was removed, renamed or edited/)
})

test('refuses an older branch commit that only later reached the plugin main', (t) => {
  const repo = repositories(t)
  repo.pluginGit('switch', '-q', '-c', 'feat/old', repo.first)
  const old = repo.pluginCommit({ 'old.txt': 'old\n' })
  repo.pluginGit('switch', '-q', 'main')
  repo.pluginGit('merge', '-q', '--no-ff', '-m', 'merge', 'feat/old')
  repo.pointAt(old)

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /does not contain/)
})

test('refuses a newer pointer that renames a migration', (t) => {
  const repo = repositories(t)
  repo.pointAt(repo.pluginCommit({ [MIGRATION]: null, [RENAMED]: 'create table demo ();\n' }))

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /V20260101000000__demo_init\.sql was removed, renamed or edited/)
})

test('refuses a newer pointer that edits a migration', (t) => {
  const repo = repositories(t)
  repo.pointAt(repo.pluginCommit({ [MIGRATION]: 'create table other ();\n' }))

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /was removed, renamed or edited/)
})

test('accepts an edit to a repeatable migration', (t) => {
  const repo = repositories(t)
  const repeatable = 'backend/src/main/resources/db/migration/demo/R__demo_view.sql'
  repo.pointAt(repo.pluginCommit({ [repeatable]: 'one\n' }))
  repo.rootGit('update-ref', 'refs/remotes/origin/main', 'HEAD')
  repo.pointAt(repo.pluginCommit({ [repeatable]: 'two\n' }))

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('accepts a migration change that is listed as an exception', (t) => {
  const repo = repositories(t)
  repo.rootCommit({ 'scripts/migration-exceptions.txt': `# why\n${PLUGIN}/${MIGRATION}\n` })
  repo.pointAt(repo.pluginCommit({ [MIGRATION]: null, [RENAMED]: 'create table demo ();\n' }))

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('accepts a branch that is behind the base and did not touch the pointer', (t) => {
  const repo = repositories(t)
  repo.rootGit('switch', '-q', '-c', 'feat/behind')
  repo.rootCommit({ 'notes.txt': 'work\n' })
  repo.rootGit('switch', '-q', 'main')
  repo.pointAt(repo.pluginCommit({ 'README.md': 'newer\n' }))
  repo.rootGit('update-ref', 'refs/remotes/origin/main', 'HEAD')
  repo.rootGit('switch', '-q', 'feat/behind')
  repo.rootGit('submodule', 'update', '-q')

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('compares with POINTER_BASE when it is set', (t) => {
  const repo = repositories(t)
  repo.pointAt(repo.first)

  const result = repo.check({ POINTER_BASE: 'HEAD' })

  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('fetches the base pointer commit when the clone does not have it', (t) => {
  const repo = repositories(t)
  repo.pluginGit('switch', '-q', '-c', 'feat/side')
  const side = repo.pluginCommit({ 'side.txt': 'side\n' })
  repo.pluginGit('switch', '-q', 'main')
  repo.baseAt(side)

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /does not contain/)
})

test('says so when the base pointer commit cannot be fetched', (t) => {
  const repo = repositories(t)
  repo.baseAt('deadbeef'.repeat(5))

  const result = repo.check()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /deadbeef, the pointer on the base branch, cannot be fetched/)
})

test('fails when the base revision is missing', (t) => {
  const repo = repositories(t)

  const result = repo.check({ POINTER_BASE: 'origin/nowhere' })

  assert.equal(result.status, 1)
  assert.match(result.stdout, /origin\/nowhere/)
})

test('reports an error when the migration diff fails', (t) => {
  const repo = repositories(t)
  repo.pointAt(repo.pluginCommit({ 'README.md': 'more\n' }))
  // A git on PATH that fails only for diff, as it does when the base commit's trees are missing.
  const bin = mkdtempSync(join(tmpdir(), 'git-bin-'))
  t.after(() => rmSync(bin, { recursive: true, force: true }))
  const realGit = execFileSync('sh', ['-c', 'command -v git'], { encoding: 'utf8' }).trim()
  writeFileSync(
    join(bin, 'git'),
    `#!/bin/sh\nfor arg in "$@"; do [ "$arg" = diff ] && { echo "fatal: bad object" >&2; exit 128; }; done\nexec "${realGit}" "$@"\n`,
    { mode: 0o755 },
  )

  const result = repo.check({ PATH: `${bin}:${process.env.PATH}` })

  assert.equal(result.status, 1)
  assert.match(result.stdout, /ERROR {2}plugins\/feature\/demo: cannot compare the migrations of \w+ and \w+ \(git diff failed\)/)
})

test('a pointer behind the plugin main is only a warning on a pull request', (t) => {
  const repo = repositories(t)
  repo.pluginCommit({ 'README.md': 'newer\n' })

  const result = repo.check()

  assert.equal(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stdout, /WARN .*behind the plugin's main \(1 commit/)
})

test('--release refuses a pointer behind the plugin main and lists the missing commits', (t) => {
  const repo = repositories(t)
  repo.pluginCommit({ 'README.md': 'newer\n' })

  const result = repo.check({}, '--release')

  assert.equal(result.status, 1)
  assert.match(result.stdout, /is behind the plugin's main; the release would miss:\n\s+[0-9a-f]+ change/)
})

test('--release accepts a pointer that is the plugin main', (t) => {
  const repo = repositories(t)

  const result = repo.check({}, '--release')

  assert.equal(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stdout, /^ok /m)
})

test('refuses an unknown argument', (t) => {
  const result = repositories(t).check({}, '--bogus')

  assert.equal(result.status, 2)
})
