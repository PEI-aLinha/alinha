import { describe, expect, it, vi } from 'vitest'
import { reloadWhenRestored } from './restoredPage'

const pageshow = (persisted: boolean) => Object.assign(new Event('pageshow'), { persisted })

describe('reloadWhenRestored', () => {
  it('reloads when the browser restores the page from the back/forward cache (alinha#303)', () => {
    const reload = vi.fn()
    const target = new EventTarget()
    reloadWhenRestored(target, reload)

    target.dispatchEvent(pageshow(true))

    expect(reload).toHaveBeenCalledOnce()
  })

  it('does nothing on a normal page load', () => {
    const reload = vi.fn()
    const target = new EventTarget()
    reloadWhenRestored(target, reload)

    target.dispatchEvent(pageshow(false))

    expect(reload).not.toHaveBeenCalled()
  })

  it('stops listening once the returned function is called', () => {
    const reload = vi.fn()
    const target = new EventTarget()
    const stop = reloadWhenRestored(target, reload)

    stop()
    target.dispatchEvent(pageshow(true))

    expect(reload).not.toHaveBeenCalled()
  })
})
