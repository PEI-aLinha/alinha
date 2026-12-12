import { Fragment, type ReactNode } from 'react'

/**
 * A small, safe Markdown subset for the assistant's text: **bold**, *italic*, `code`, bullet and numbered lists and
 * line breaks. Everything is built as React elements (escaped); no HTML, no links, no images.
 */

const INLINE = /(`[^`\n]+`|\*\*[^*\n]+\*\*|\*[^*\s][^*\n]*\*)/

function inline(text: string): ReactNode[] {
  return text.split(INLINE).map((part, i) => {
    if (part.length > 2 && part.startsWith('`') && part.endsWith('`')) {
      return <code key={i} className="rounded bg-paper-soft px-1 py-0.5 font-mono text-[0.85em]">{part.slice(1, -1)}</code>
    }
    if (part.length > 4 && part.startsWith('**') && part.endsWith('**')) return <strong key={i}>{inline(part.slice(2, -2))}</strong>
    if (part.length > 2 && part.startsWith('*') && part.endsWith('*') && !part.startsWith('**')) return <em key={i}>{inline(part.slice(1, -1))}</em>
    return <Fragment key={i}>{part}</Fragment>
  })
}

const BULLET = /^\s*[-*•]\s+(.*)$/
const NUMBER = /^\s*\d+[.)]\s+(.*)$/

type Block = { kind: 'p'; lines: string[] } | { kind: 'ul' | 'ol'; items: string[] }

function parse(text: string): Block[] {
  const blocks: Block[] = []
  for (const line of text.replace(/\r\n?/g, '\n').split('\n')) {
    const bullet = BULLET.exec(line)
    const number = bullet ? null : NUMBER.exec(line)
    const item = bullet ?? number
    const last = blocks.at(-1)
    if (item) {
      const kind = bullet ? 'ul' : 'ol'
      if (last?.kind === kind) last.items.push(item[1])
      else blocks.push({ kind, items: [item[1]] })
    } else if (!line.trim()) {
      blocks.push({ kind: 'p', lines: [] })
    } else if (last?.kind === 'p') {
      last.lines.push(line)
    } else {
      blocks.push({ kind: 'p', lines: [line] })
    }
  }
  return blocks
    .filter((b) => b.kind !== 'p' || b.lines.length > 0)
    .reduce<Block[]>((merged, block) => {
      // Blank lines between the items of a list do not end it: the numbers would start again at 1.
      const before = merged.at(-1)
      if (block.kind !== 'p' && before?.kind === block.kind) before.items.push(...block.items)
      else merged.push(block)
      return merged
    }, [])
}

export function Markdown({ text }: { text: string }) {
  return (
    <div className="flex flex-col gap-2">
      {parse(text).map((b, i) => {
        if (b.kind === 'p') {
          return (
            <p key={i}>
              {b.lines.map((l, j) => <Fragment key={j}>{j > 0 && <br />}{inline(l)}</Fragment>)}
            </p>
          )
        }
        const List = b.kind
        return (
          <List key={i} className={b.kind === 'ul' ? 'list-disc pl-5' : 'list-decimal pl-5'}>
            {b.items.map((it, j) => <li key={j}>{inline(it)}</li>)}
          </List>
        )
      })}
    </div>
  )
}
