/// <reference types="node" />
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { CLIENT_ROLES, isClientUser, isConsultant, needsOnboarding } from './permissions'

/** The shell's side of contracts/access/roles.json; the core's `Roles` is tested against the same file (alinha#112). */
const contract: Record<string, string> = JSON.parse(
  readFileSync(resolve(process.cwd(), '../../contracts/access/roles.json'), 'utf8'),
).roles

const rolesOf = (area: string) => Object.entries(contract).filter(([, a]) => a === area).map(([role]) => role)

describe('roles contract (alinha#112)', () => {
  it('lists as client roles exactly the roles the contract sends to the client area', () => {
    expect([...CLIENT_ROLES].sort()).toEqual(rolesOf('client').sort())
  })

  it.each(Object.entries(contract))('treats %s as the contract says (area %s)', (role, area) => {
    expect(isConsultant([role])).toBe(area === 'consultant')
    expect(isClientUser([role])).toBe(area === 'client')
    expect(needsOnboarding([role], [])).toBe(area === 'onboarding')
  })
})
