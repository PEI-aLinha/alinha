import { describe, expect, it } from 'vitest'
import { plugins } from '../plugins.generated'
import { makeCan } from '../session/permissions'
import { integrationNav, pluginNav } from './plugins'

// What each role holds, as the plugins' manifests grant it (the backend refuses anything else). A menu entry
// must follow these: the prototype's menus are in alinha#209 and #215.
const ANALYST = makeCan([
  'task:read', 'asset:read', 'asset:create', 'asset:edit', 'service:read',
  'organization:read', 'assessment:read', 'assessment:answer', 'code-repository:read',
])
const RESPONSIBLE = makeCan([
  'organization:read', 'organization:edit', 'task:read', 'member:read', 'member:manage',
  'assessment:read', 'assessment:start', 'assessment:answer', 'assessment:submit',
  'asset:read', 'asset:create', 'asset:edit', 'service:read', 'code-repository:read',
])

const labels = (can: ReturnType<typeof makeCan>) => pluginNav(plugins, 'client', can).map((n) => n.label)

describe('side menu per role (alinha#209)', () => {
  it('shows the analyst only the tasks, the assets and the integrations', () => {
    expect(labels(ANALYST)).toEqual(['As minhas tarefas', 'Ativos'])
    expect(integrationNav(plugins, 'client', ANALYST).length).toBeGreaterThan(0)
  })

  it('does not show the analyst the pages of the Designated Officer', () => {
    for (const hidden of ['Início', 'Organização', 'Avaliação', 'Notificações', 'Equipa']) {
      expect(labels(ANALYST)).not.toContain(hidden)
    }
  })

  it('shows the Designated Officer the organization, the assessment and the team', () => {
    expect(labels(RESPONSIBLE)).toEqual(expect.arrayContaining(['Início', 'Organização', 'Avaliação', 'Equipa', 'Ativos', 'Notificações']))
  })
})
