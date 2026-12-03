#!/usr/bin/env node
// Keeps docs/events.md true (alinha#217): every plugin named in the catalogue's "Consumed by" column lists the
// event in its plugin.yaml `consumes` and has a listener for it (a function annotated with
// @TransactionalEventListener, @EventListener or @ApplicationModuleListener whose parameter is the event), and every
// event a plugin consumes names that plugin in the catalogue. Consumers still to be built go in "Planned consumers",
// which is not checked. Run from the repo root, with the submodules initialised: node scripts/check-event-consumers.mjs
import { existsSync, readdirSync, readFileSync, realpathSync, statSync } from 'node:fs'
import { join, relative, resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

/** Strings and comments, matched together so that "//" inside a string does not start a comment. */
const STRING_OR_COMMENT = /"""[^]*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\/\*[^]*?\*\/|\/\/.*/g
/** Annotation arguments, with one level of nested parentheses, e.g. `(classes = arrayOf(X::class))`. */
const ARGUMENTS = String.raw`(?:\s*\((?:[^()]|\([^()]*\))*\))?`
const MODIFIERS = String.raw`(?:(?:public|internal|private|protected|open|override|final|suspend)\s+)*`
/** A listener annotation, then only further annotations and modifiers up to the function it is on. */
const LISTENER = new RegExp(
  String.raw`@(?:TransactionalEventListener|EventListener|ApplicationModuleListener)\b` + ARGUMENTS +
    String.raw`(?:\s*@[\w.:]+` + ARGUMENTS + String.raw`)*\s*` + MODIFIERS +
    String.raw`fun\s+\w+\s*\(\s*\w+\s*:\s*(?:[\w.]+\.)?(\w+)`,
  'g',
)
const PLUGIN_ID = /^[a-z0-9]+(?:-[a-z0-9]+)*$/
const CONSUMED_BY = 'Consumed by'

/** Splits on commas outside brackets and quotes: "a, b (x, y)" -> ["a", "b (x, y)"]. */
function splitTopLevel(text) {
  const parts = []
  let depth = 0
  let quoted = false
  let current = ''
  for (const ch of text) {
    if (ch === '"') quoted = !quoted
    else if (!quoted && ch === '(') depth++
    else if (!quoted && ch === ')') depth = Math.max(0, depth - 1)
    if (ch === ',' && depth === 0 && !quoted) {
      parts.push(current)
      current = ''
    } else current += ch
  }
  parts.push(current)
  return parts.map((p) => p.trim()).filter(Boolean)
}

const cells = (line) => line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim())

/** The catalogue's events with the consumers named in "Consumed by", notes in brackets dropped. */
export function documentedConsumers(markdown) {
  const lines = markdown.split('\n')
  const header = lines.findIndex((l) => l.trim().startsWith('|') && cells(l).includes(CONSUMED_BY))
  if (header < 0) throw new Error(`docs/events.md: no catalogue table with a "${CONSUMED_BY}" column`)
  const column = cells(lines[header]).indexOf(CONSUMED_BY)
  const rows = []
  for (const line of lines.slice(header + 2)) {
    if (!line.trim().startsWith('|')) break
    const row = cells(line)
    const events = [...row[0].matchAll(/`(\w+)`/g)].map((m) => m[1])
    const consumers = splitTopLevel(row[column])
      .map((c) => c.replace(/\s*\(.*$/, '').trim())
      .filter((c) => c && c !== 'none yet')
    for (const event of events) rows.push({ event, consumers })
  }
  return rows
}

/** The `consumes` list of a plugin.yaml: `[]`, `[A, B]` or a block list of `- A` lines. */
export function manifestConsumes(yaml) {
  const lines = yaml.split('\n')
  const start = lines.findIndex((l) => /^consumes:/.test(l))
  if (start < 0) return []
  const inline = lines[start].replace(/^consumes:/, '').replace(/#.*$/, '').trim()
  if (inline.startsWith('[')) {
    return inline.replace(/^\[|\]$/g, '').split(',').map((s) => s.trim()).filter(Boolean)
  }
  const items = []
  for (const line of lines.slice(start + 1)) {
    const item = line.match(/^\s+-\s*([\w.]+)/)
    if (item) items.push(item[1])
    else if (line.trim() && !line.trim().startsWith('#')) break
  }
  return items
}

/** The simple names of the event types that annotated listener functions in [source] take. */
export function listenedEvents(source) {
  const code = source.replace(STRING_OR_COMMENT, (found) => (found.startsWith('/') ? ' ' : '""'))
  return new Set([...code.matchAll(LISTENER)].map((m) => m[1]))
}

function kotlinFiles(dir) {
  if (!existsSync(dir)) return []
  return readdirSync(dir, { recursive: true })
    .map((f) => join(dir, f))
    .filter((f) => f.endsWith('.kt') && statSync(f).isFile())
}

/** plugins/<kind>/<id> directories by id; null for an uninitialised (empty) submodule. */
function plugins(root) {
  const found = new Map()
  const base = join(root, 'plugins')
  for (const kind of existsSync(base) ? readdirSync(base) : []) {
    const kindDir = join(base, kind)
    if (!statSync(kindDir).isDirectory()) continue
    for (const id of readdirSync(kindDir)) {
      const dir = join(kindDir, id)
      if (!statSync(dir).isDirectory()) continue
      const manifest = join(dir, 'plugin.yaml')
      found.set(id, existsSync(manifest) ? { dir, manifest } : { dir, manifest: null })
    }
  }
  return found
}

/** Every way docs/events.md and the plugins disagree; empty when the catalogue is true. */
export function checkEventConsumers(root) {
  const documented = documentedConsumers(readFileSync(join(root, 'docs/events.md'), 'utf8'))
  const all = plugins(root)
  const errors = []
  const uninitialised = new Set()
  const info = new Map()
  const pluginInfo = (id) => {
    if (!info.has(id)) {
      const { dir, manifest } = all.get(id)
      const sources = kotlinFiles(join(dir, 'backend/src/main/kotlin')).map((f) => readFileSync(f, 'utf8')).join('\n')
      info.set(id, { consumes: manifestConsumes(readFileSync(manifest, 'utf8')), listens: listenedEvents(sources) })
    }
    return info.get(id)
  }

  for (const { event, consumers } of documented) {
    for (const consumer of consumers) {
      if (!PLUGIN_ID.test(consumer)) continue // free text, e.g. "the plugin that dispatched the job"
      const plugin = all.get(consumer)
      if (!plugin) {
        errors.push(`${event}: "${consumer}" is not a plugin (plugins/<kind>/<id>)`)
        continue
      }
      if (!plugin.manifest) {
        uninitialised.add(consumer)
        errors.push(`${event}: ${relative(root, plugin.dir)} is empty: run git submodule update --init --recursive`)
        continue
      }
      const { consumes, listens } = pluginInfo(consumer)
      if (!listens.has(event)) errors.push(`${event}: ${consumer} has no listener for it`)
      if (!consumes.includes(event)) errors.push(`${event}: ${consumer} does not list it in plugin.yaml consumes`)
    }
  }

  const documentedPairs = new Set(documented.flatMap(({ event, consumers }) => consumers.map((c) => `${event}/${c}`)))
  for (const [id, { manifest }] of all) {
    if (!manifest || uninitialised.has(id)) continue
    for (const event of pluginInfo(id).consumes) {
      if (!documentedPairs.has(`${event}/${id}`)) {
        errors.push(`${event}: ${id} consumes it (plugin.yaml) but docs/events.md does not list it as a consumer`)
      }
    }
  }
  return errors
}

// Compared as real file URLs: a path with a space, a relative path or a symlink must not skip the check silently.
if (process.argv[1] && import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href) {
  const errors = checkEventConsumers(resolve(import.meta.dirname, '..'))
  if (errors.length) {
    console.error('docs/events.md does not match the plugins (alinha#217):')
    for (const e of errors) console.error(`  - ${e}`)
    console.error('Add the listener and the plugin.yaml entry, or move the consumer to "Planned consumers".')
    process.exit(1)
  }
  console.log('docs/events.md: every documented consumer has a listener')
}
