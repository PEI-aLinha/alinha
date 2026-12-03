import { cn } from './cn'
import { levelClass, type Level } from './Badge'

/** One value of a likelihood or impact scale, lowest first (`RiskScaleStep` in the contract). */
export interface ScaleStep {
  value: number
  label: string
  description?: string
}

/** Scores from `minScore` to `maxScore` (inclusive) have this level (`RiskBand` in the contract). */
export interface RiskBand {
  level: Level
  minScore: number
  maxScore: number
}

export interface MatrixCell {
  likelihood: number
  impact: number
}

const LEVEL_LABEL: Record<Level, string> = { low: 'Baixo', medium: 'Médio', high: 'Alto' }
const NEUTRAL_CELL = 'bg-paper-deep text-ink-soft'

/**
 * The level of a score in the bands the server sent (`GET /risk-matrix`), or null when no band holds it. The server
 * stays the source of truth for a stored risk's level: use this only where no risk exists yet (the matrix cells, a
 * form preview).
 */
export function levelForScore(score: number, bands: readonly RiskBand[]): Level | null {
  return bands.find((b) => score >= b.minScore && score <= b.maxScore)?.level ?? null
}

interface RiskMatrixProps {
  likelihood: readonly ScaleStep[]
  impact: readonly ScaleStep[]
  bands: readonly RiskBand[]
  /** How many risks sit in a cell. */
  count: (likelihood: number, impact: number) => number
  selected?: MatrixCell | null
  /** Without it the cells are not clickable. Called with null when the selected cell is pressed again. */
  onSelect?: (cell: MatrixCell | null) => void
}

/**
 * Likelihood × impact heat map, drawn from the scales and bands it receives: a 5×5 configuration needs no code
 * change. Likelihood in rows (highest at the top), impact in columns (lowest on the left).
 */
export function RiskMatrix({ likelihood, impact, bands, count, selected, onSelect }: RiskMatrixProps) {
  const rows = [...likelihood].reverse()
  return (
    <div className="flex gap-3">
      <div className="flex items-center">
        <span aria-hidden className="eyebrow rotate-180 text-[0.6875rem] text-muted [writing-mode:vertical-rl]">Probabilidade</span>
      </div>
      <div className="min-w-0 flex-1">
        <table className="w-full table-fixed border-separate border-spacing-1.5">
          <caption className="sr-only">Matriz de risco: probabilidade por impacto, com o número de riscos em cada quadrado</caption>
          {/* table-fixed takes column widths from here: the sr-only thead leaves the first row without any. */}
          <colgroup>
            <col className="w-16" />
            {impact.map((i) => <col key={i.value} />)}
          </colgroup>
          <thead className="sr-only">
            <tr>
              <th scope="col">Probabilidade</th>
              {impact.map((i) => <th key={i.value} scope="col">Impacto {i.label}</th>)}
            </tr>
          </thead>
          <tbody>
            {rows.map((l) => (
              <tr key={l.value}>
                <th scope="row" className="pr-1 text-right text-[0.75rem] font-semibold text-ink-soft">{l.label}</th>
                {impact.map((i) => (
                  <td key={i.value} className="p-0">
                    <MatrixCellView
                      likelihood={l}
                      impact={i}
                      level={levelForScore(l.value * i.value, bands)}
                      n={count(l.value, i.value)}
                      isSelected={selected?.likelihood === l.value && selected?.impact === i.value}
                      onSelect={onSelect}
                    />
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
          {/* Visible impact axis; the sr-only thead already names the columns. */}
          <tfoot aria-hidden>
            <tr>
              <td />
              {impact.map((i) => <td key={i.value} className="pt-1 text-center text-[0.75rem] font-semibold text-ink-soft">{i.label}</td>)}
            </tr>
          </tfoot>
        </table>
        <p aria-hidden className="eyebrow mt-1 pl-[70px] text-center text-[0.6875rem] text-muted">Impacto</p>
      </div>
    </div>
  )
}

interface MatrixCellProps {
  likelihood: ScaleStep
  impact: ScaleStep
  level: Level | null
  n: number
  isSelected: boolean
  onSelect?: (cell: MatrixCell | null) => void
}

function MatrixCellView({ likelihood, impact, level, n, isSelected, onSelect }: MatrixCellProps) {
  const levelText = level ? LEVEL_LABEL[level] : 'sem nível'
  const label = `Probabilidade ${likelihood.label}, impacto ${impact.label}: nível ${levelText}, ${n} ${n === 1 ? 'risco' : 'riscos'}`
  const className = cn(
    'relative flex h-[72px] w-full flex-col items-center justify-center rounded-[10px]',
    // An empty cell loses its level colour; fading it would take the text under the AA contrast ratio.
    level && n > 0 ? levelClass(level) : NEUTRAL_CELL,
  )
  const content = (
    <>
      <span className="text-[1.125rem] font-extrabold leading-none">{n}</span>
      {level && <span className={cn('mt-1 text-[0.6875rem] font-bold', n > 0 && 'opacity-80')}>{LEVEL_LABEL[level]}</span>}
    </>
  )
  // A read-only cell is not a disabled button: its count and level are the content, so a screen reader must read them.
  if (!onSelect) {
    return (
      <div data-level={level ?? 'none'} className={className}>
        <span className="sr-only">{label}</span>
        <span aria-hidden className="flex flex-col items-center">{content}</span>
      </div>
    )
  }
  return (
    <button
      type="button"
      aria-pressed={isSelected}
      aria-label={label}
      data-level={level ?? 'none'}
      onClick={() => onSelect(isSelected ? null : { likelihood: likelihood.value, impact: impact.value })}
      className={cn(
        className,
        'transition-[transform,box-shadow] duration-150 hover:-translate-y-px hover:shadow-[0_4px_12px_rgb(var(--shadow-rgb)/0.1)]',
        isSelected && 'ring-2 ring-ink ring-offset-2 ring-offset-paper',
      )}
    >
      {content}
    </button>
  )
}
