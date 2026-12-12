import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ChatComposer } from './ChatComposer'

const setup = (props: Partial<React.ComponentProps<typeof ChatComposer>> = {}) => {
  const onSubmit = vi.fn()
  const onChange = vi.fn()
  const onTyping = vi.fn()
  render(<ChatComposer value="Olá" onChange={onChange} onSubmit={onSubmit} onTyping={onTyping} label="Escrever" maxLength={100} {...props} />)
  return { onSubmit, onChange, onTyping, box: screen.getByRole('textbox', { name: 'Escrever' }) }
}

describe('ChatComposer', () => {
  it('sends on Enter and keeps Shift+Enter for a new line', () => {
    const { onSubmit, box } = setup()
    fireEvent.keyDown(box, { key: 'Enter', shiftKey: true })
    expect(onSubmit).not.toHaveBeenCalled()
    fireEvent.keyDown(box, { key: 'Enter' })
    expect(onSubmit).toHaveBeenCalledOnce()
  })

  it('sends with the arrow button, but not when blank, busy or disabled', () => {
    const first = setup()
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
    expect(first.onSubmit).toHaveBeenCalledOnce()
  })

  it('disables the button when blank, busy or disabled', () => {
    for (const props of [{ value: '  ' }, { busy: true }, { disabled: true }]) {
      const { unmount } = render(<ChatComposer value="x" onChange={() => {}} onSubmit={() => {}} label="Escrever" maxLength={10} {...props} />)
      expect(screen.getByRole('button', { name: 'Enviar mensagem' })).toBeDisabled()
      unmount()
    }
  })

  it('reports typing only while there is text', () => {
    const { onTyping, onChange, box } = setup()
    fireEvent.change(box, { target: { value: 'Olá!' } })
    expect(onChange).toHaveBeenCalledWith('Olá!')
    expect(onTyping).toHaveBeenCalledOnce()
    fireEvent.change(box, { target: { value: '' } })
    expect(onTyping).toHaveBeenCalledOnce()
  })

  it('shows the counter only near the limit, and the hint always', () => {
    const { unmount } = render(<ChatComposer value="abc" onChange={() => {}} onSubmit={() => {}} label="Escrever" maxLength={100} />)
    expect(screen.queryByText('3/100')).not.toBeInTheDocument()
    expect(screen.getByText('Enter envia. Shift+Enter muda de linha.')).toBeInTheDocument()
    unmount()
    render(<ChatComposer value={'a'.repeat(85)} onChange={() => {}} onSubmit={() => {}} label="Escrever" maxLength={100} />)
    expect(screen.getByText('85/100')).toBeInTheDocument()
  })
})
