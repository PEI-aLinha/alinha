import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createServer } from 'node:http'
import { dirname, join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'smoke-test.sh')
const HEALTHY = {
  '/': [200, '<!doctype html><div id="root"></div>'],
  '/api/me': [401, '{}'],
  '/kc/realms/alinha': [200, '{"realm":"alinha"}'],
}

// A fake deployment: `answers` maps a path to [status, body]; anything else is a 404.
async function deployment(t, answers) {
  const server = createServer((req, res) => {
    const [status, body] = answers[req.url] ?? [404, 'not found']
    res.writeHead(status, { 'Content-Type': 'text/html' }).end(body)
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const url = `http://127.0.0.1:${server.address().port}`
  // spawn, not spawnSync: the fake server lives in this process and must keep answering while the script runs.
  return () =>
    new Promise((resolve) => {
      const child = spawn('bash', [SCRIPT, url], { encoding: 'utf8' })
      let stdout = ''
      child.stdout.on('data', (chunk) => (stdout += chunk))
      child.on('close', (status) => resolve({ status, stdout }))
    })
}

test('passes on a healthy deployment', async (t) => {
  const run = await deployment(t, HEALTHY)

  const result = await run()

  assert.equal(result.status, 0, result.stdout)
})

test('fails when the BFF cannot reach the app (502 on /api/me)', async (t) => {
  const run = await deployment(t, { ...HEALTHY, '/api/me': [502, 'bad gateway'] })

  const result = await run()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /FAIL .*\/api\/me answered 502, expected 401/)
})

test('fails when the root is not the shell', async (t) => {
  const run = await deployment(t, { ...HEALTHY, '/': [200, '<h1>Welcome to nginx</h1>'] })

  const result = await run()

  assert.equal(result.status, 1)
  assert.match(result.stdout, /not with the expected content/)
})

test('fails when Keycloak does not know the realm', async (t) => {
  const run = await deployment(t, { ...HEALTHY, '/kc/realms/alinha': [404, 'x'] })

  assert.equal((await run()).status, 1)
})

test('asks for the URL', async () => {
  const status = await new Promise((resolve) => spawn('bash', [SCRIPT]).on('close', resolve))

  assert.equal(status, 2)
})
