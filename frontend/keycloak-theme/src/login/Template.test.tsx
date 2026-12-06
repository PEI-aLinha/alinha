import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, describe, expect, it } from 'vitest'
import KcPage from './KcPage'
import { getKcContextMock } from './mock'

// React's act() needs this flag outside a testing library.
;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true

// jsdom has no matchMedia. Reduced motion on keeps the animated particles out of the test.
window.matchMedia = (query: string) =>
  ({ matches: query.includes('reduce'), media: query, addEventListener() {}, removeEventListener() {} }) as unknown as MediaQueryList

let root: Root | undefined

async function renderPage(pageId: 'register.ftl' | 'login-verify-email.ftl') {
  const container = document.body.appendChild(document.createElement('div'))
  root = createRoot(container)
  await act(async () => root!.render(<KcPage kcContext={getKcContextMock({ pageId })} />))
  // The page components are lazy: wait until the brand panel's steps are there.
  for (let i = 0; i < 50 && !container.querySelector('ol[aria-label="Passos do registo"]'); i++) {
    await act(() => new Promise((resolve) => setTimeout(resolve, 20)))
  }
  return container
}

const panelSteps = (container: HTMLElement) => [
  ...container.querySelectorAll<HTMLLIElement>('ol[aria-label="Passos do registo"] > li'),
]

/** A step's visible name: without the number badge (aria-hidden) and the screen-reader status. */
const stepName = (li: HTMLLIElement) => li.querySelector('span:not([aria-hidden])')?.firstChild?.textContent

/** The current step on the brand panel. */
function currentPanelStep(container: HTMLElement) {
  const current = panelSteps(container).find((li) => li.getAttribute('aria-current') === 'step')
  return current && stepName(current)
}

afterEach(() => {
  act(() => root?.unmount())
  root = undefined
  document.body.innerHTML = ''
})

describe('registration steps on the Keycloak pages (#216)', () => {
  it('shows "Conta" as the current step on the registration page', async () => {
    const container = await renderPage('register.ftl')

    expect(currentPanelStep(container)).toBe('Conta')
  })

  it('shows "Conta" as the current step on the verify-email page: confirming the email is part of the account', async () => {
    const container = await renderPage('login-verify-email.ftl')

    expect(currentPanelStep(container)).toBe('Conta')
    expect(panelSteps(container).map(stepName)).toEqual([
      'Conta',
      'Segurança',
      'Organização',
    ])
  })
})
