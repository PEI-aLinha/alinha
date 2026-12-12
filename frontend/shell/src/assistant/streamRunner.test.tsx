import { describe, expect, it } from 'vitest'
import { act, renderHook } from '@testing-library/react'
import { useStreamRunner, type Stage } from './stream'

describe('useStreamRunner', () => {
  it('ticks the fixed stages as well once the core moves on, and clears at the end', async () => {
    const { result } = renderHook(() => useStreamRunner())
    let finish: () => void = () => {}
    let emit: (s: Stage) => void = () => {}
    let running: Promise<string> = Promise.resolve('')
    act(() => {
      running = result.current.run((onStage) => { emit = onStage; return new Promise<string>((r) => { finish = () => r('ok') }) }, async () => 'plain')
    })
    act(() => emit('retrieving'))
    act(() => emit({ consulting: 'A consultar: ativos', step: 1 }))
    act(() => emit('drafting'))
    expect(result.current.done).toEqual(['A procurar na legislação…', 'A consultar: ativos'])
    await act(async () => { finish(); await running })
    expect(result.current.stage).toBeNull()
    expect(result.current.done).toEqual([])
  })
})
