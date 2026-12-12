import { render, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { Markdown } from './Markdown'

describe('Markdown subset', () => {
  it('renders bold, italic, code, lists and line breaks as elements', () => {
    const { container } = render(<Markdown text={'Isto é **importante** e *útil* com `código`.\nOutra linha\n\n- um\n- dois\n\n1. primeiro\n2. segundo'} />)
    expect(container.querySelector('strong')).toHaveTextContent('importante')
    expect(container.querySelector('em')).toHaveTextContent('útil')
    expect(container.querySelector('code')).toHaveTextContent('código')
    expect(container.querySelector('br')).toBeInTheDocument()
    expect(within(container.querySelector('ul') as HTMLElement).getAllByRole('listitem')).toHaveLength(2)
    expect(container.querySelector('ol')?.children).toHaveLength(2)
  })

  it('accepts the other list markers and Windows line endings', () => {
    const { container } = render(<Markdown text={'* um\r\n• dois\r\n1) primeiro\r\nTexto depois'} />)
    expect(container.querySelector('ul')?.children).toHaveLength(2)
    expect(container.querySelector('ol')?.children).toHaveLength(1)
    expect(container.querySelector('p')).toHaveTextContent('Texto depois')
  })

  it('never injects HTML and does not make links', () => {
    const { container } = render(<Markdown text={'<img src=x onerror="alert(1)"> <script>x</script> [site](https://evil.example) **<b>x</b>**'} />)
    expect(container.querySelector('img, script, b, a')).toBeNull()
    expect(container).toHaveTextContent('<img src=x onerror="alert(1)">')
    expect(container).toHaveTextContent('[site](https://evil.example)')
  })
})
