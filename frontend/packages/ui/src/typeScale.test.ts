// @vitest-environment node
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

const here = fileURLToPath(new URL('.', import.meta.url))
const ROOTS = [here, join(here, '../../../shell/src')]
/** DESIGN.md keeps one 14px use: the large risk badge in detail headers. */
const ALLOWED_14PX = new Set(['Badge.tsx'])

function sources(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name)
    if (statSync(path).isDirectory()) return sources(path)
    return /\.(tsx|css)$/.test(name) && !/\.test\.tsx?$/.test(name) ? [path] : []
  })
}

function offenders(pattern: RegExp, allowed: Set<string> = new Set()): string[] {
  return ROOTS.flatMap(sources)
    .filter((file) => !allowed.has(file.split('/').pop() ?? ''))
    .flatMap((file) => [...readFileSync(file, 'utf8').matchAll(pattern)].map((m) => `${file}: ${m[0]}`))
}

describe('type scale (DESIGN.md: body 15px, body small 13px, no 14px step)', () => {
  it('maps text-sm to body small (13px)', () => {
    const theme = readFileSync(join(here, 'theme.css'), 'utf8')
    expect(theme).toMatch(/--text-sm:\s*0\.8125rem;/)
  })

  it('never hard-codes 14px', () => {
    expect(offenders(/text-\[0\.875rem\]/g, ALLOWED_14PX)).toEqual([])
  })

  it('uses only the loaded weights (400, 600, 700, 800)', () => {
    expect(offenders(/\bfont-(?:thin|extralight|light|medium|black)\b/g)).toEqual([])
  })
})
