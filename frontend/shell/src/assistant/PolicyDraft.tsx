import { useId, useState } from 'react'
import { FileText } from 'lucide-react'
import { errorMessage } from '@alinha/plugin-sdk'
import { Button, ErrorState, SkeletonRows, TextArea, controlClass } from '@alinha/ui'
import { MAX_ANSWER_LENGTH, usePolicies, type PolicyDraftBody } from './api'

export const POLICY_PENDING = 'O rascunho da política foi enviado para a equipa de consultoria. Só lhe é mostrado depois de ser aprovado.'

/** Shown to the owner once the draft is held: AI drafts, a consultant decides. */
export function PolicyPending() {
  return (
    <div role="status" className="flex items-start gap-2.5 rounded-[12px] border border-amber-200 bg-amber-50 px-3.5 py-3 text-[0.8125rem] leading-normal text-amber-900">
      <FileText className="mt-0.5 size-4 flex-none" aria-hidden />
      <p><strong>À espera de aprovação.</strong> {POLICY_PENDING}</p>
    </div>
  )
}

/**
 * The guided policy draft (RF23): the person picks a policy and answers its questions in a few words, and the assistant
 * drafts it. The draft is always held for the consultant. Answers are kept short and must not hold personal data.
 */
export function PolicyDraftForm({ onSubmit }: { onSubmit: (draft: PolicyDraftBody) => Promise<unknown> }) {
  const policies = usePolicies(true)
  const [policyId, setPolicyId] = useState('')
  const [answers, setAnswers] = useState<Readonly<Record<string, string>>>({})
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const baseId = useId()

  if (policies.isPending) return <SkeletonRows rows={2} label="A carregar as políticas…" />
  if (policies.isError) return <ErrorState error={policies.error} onRetry={() => void policies.refetch()} />

  const policy = policies.data.find((p) => p.id === policyId)
  const filled = policy?.questions.filter((q) => answers[q.id]?.trim()) ?? []

  const submit = async () => {
    if (!policy || filled.length === 0 || busy) return
    setBusy(true)
    setError(null)
    try {
      await onSubmit({ policyType: policy.id, answers: filled.map((q) => ({ questionId: q.id, answer: answers[q.id]!.trim() })) })
    } catch (e) {
      setError(errorMessage(e))
      setBusy(false)
    }
  }

  return (
    <form noValidate aria-label="Redigir uma política" className="flex flex-col gap-3.5 rounded-[12px] border border-brand-soft bg-paper px-3.5 py-3.5"
      onSubmit={(e) => { e.preventDefault(); void submit() }}>
      <div className="flex flex-col gap-1">
        <label htmlFor={`${baseId}-policy`} className="text-[0.8125rem] font-bold">Que política quer redigir?</label>
        <select id={`${baseId}-policy`} className={controlClass(false, 'sm')} value={policyId} disabled={busy}
          onChange={(e) => { setPolicyId(e.target.value); setAnswers({}) }}>
          <option value="" disabled>Escolher política</option>
          {policies.data.map((p) => <option key={p.id} value={p.id}>{p.title}</option>)}
        </select>
        {policy && <p className="text-[0.75rem] text-ink-soft">{policy.description}</p>}
      </div>
      {policy?.questions.map((q) => {
        const id = `${baseId}-${q.id}`
        const value = answers[q.id] ?? ''
        return (
          <div key={q.id} className="flex flex-col gap-1">
            <label htmlFor={id} className="text-[0.8125rem] font-bold">{q.label}</label>
            <TextArea id={id} rows={2} value={value} maxLength={MAX_ANSWER_LENGTH} disabled={busy}
              onChange={(e) => setAnswers((a) => ({ ...a, [q.id]: e.target.value }))} aria-describedby={`${id}-count`}
              className="resize-none text-[0.8125rem]" />
            <span id={`${id}-count`} className="self-end text-[0.6875rem] tabular-nums text-muted">{value.length}/{MAX_ANSWER_LENGTH}</span>
          </div>
        )
      })}
      {policy && <p className="text-[0.75rem] text-muted">Não escreva dados pessoais (nomes, contactos, números de identificação). O rascunho é revisto pela equipa de consultoria antes de lhe ser mostrado.</p>}
      {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
      <div><Button type="submit" size="sm" disabled={!policy || filled.length === 0 || busy} loading={busy}>Pedir rascunho</Button></div>
    </form>
  )
}
