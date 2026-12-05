import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createServer } from 'node:http'
import { dirname, join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'smoke-test.sh')

// A stand-in for the public URL: `routes` maps a path to [status, body].
async function withServer(routes, run) {
  const server = createServer((request, response) => {
    const [status, body] = routes[request.url] ?? [404, '']
    response.writeHead(status).end(body)
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    return await run(`http://127.0.0.1:${server.address().port}`)
  } finally {
    server.close()
  }
}

const smoke = (base) =>
  new Promise((resolve) => {
    let out = ''
    const child = spawn('bash', [SCRIPT, base, '1'])
    child.stdout.on('data', (chunk) => (out += chunk))
    child.on('close', (status) => resolve({ status, out }))
  })

const healthy = {
  '/': [200, '<div id="root"></div>'],
  '/api/me': [401, ''],
  '/kc/realms/alinha': [200, '{}'],
}

test('passes when the shell, the BFF and Keycloak answer', async () => {
  const { status, out } = await withServer(healthy, smoke)

  assert.equal(status, 0, out)
})

test('fails when the BFF cannot reach the app (502 on /api/me)', async () => {
  const { status, out } = await withServer({ ...healthy, '/api/me': [502, ''] }, smoke)

  assert.equal(status, 1)
  assert.match(out, /ERROR .*\/api\/me answered 502, expected 401/)
})

test('fails when / is not the shell', async () => {
  const { status, out } = await withServer({ ...healthy, '/': [200, '<h1>Welcome to nginx</h1>'] }, smoke)

  assert.equal(status, 1)
  assert.match(out, /the shell is served/)
})

test('fails when Keycloak is down', async () => {
  const { status } = await withServer({ ...healthy, '/kc/realms/alinha': [503, ''] }, smoke)

  assert.equal(status, 1)
})
