# Legal assistant (RF21)

The panel "Perguntar ao assistente" answers a free-form legal question in plain European Portuguese, using **only**
the platform's reference legislation, marks the answer as AI-generated and lists the excerpts it used. When the
legislation does not cover the question, it says so and offers to ask the consultant.

## Flow

1. A page mounts the `LegalAssistant` panel from `@alinha/ui` (`assessment`'s question page and `organization`'s
   regulatory scope do). It is presentational: the host page passes `onAsk`, which calls
   `POST /api/ai/assistant/ask` with `useHost().api`.
2. `AiAssistantController` trims the question, refuses one that is empty or over 1000 characters (`422`,
   `VALIDATION_FAILED`), and calls `AiGateway.ask`.
3. `QuestionContextBuilder` resolves the page's `framework` and `controlId` from the catalogues and adds the control's
   title and the text of its requirements. An unknown framework or control is a `422` (`UNKNOWN_CONTROL`): the ids are
   typed request fields, never taken from the question.
4. The gateway redacts the context (RNF13) and calls the AI Service's `POST /v1/drafts` with task `question`.
5. The AI Service searches its legislation index, sends the excerpts with the question, and answers with `question.v1`.
   `sources` holds the references of the excerpts the answer cites — and nothing else. When it cites none, the service
   replaces the text with its own "não tenho essa informação; pergunte ao seu consultor" and sets `notAnswered`.
6. `AiOutputChecks` refuses an answer whose `notAnswered` is `true` with sources or with a blank text; everything else
   keeps the checks of a draft.

## Why a not-answered answer carries no sources

An answer without sources is a failure, not a fallback, and a "not sure" answer that still cites something would be a
guess dressed as an answer. The AI Service produces that text itself; the core does not compare it with a copy of the
constant (an LLM reply never matches byte for byte), it checks the flag, that `sources` is empty and that `text` is
not blank.

## What is audited

One event per answer: action `ai.assistant-answered`, entity type `assistant`, a fresh `entityId`, and the provenance
(model, prompt version, sources, generation date) plus `notAnswered`. **Never the question or the answer**: the
question is what the person typed and may hold personal data. Answers are ephemeral — nothing is stored, there is no
history and no follow-up memory.

## Permission

`assistant:ask`, owned by the core (`CorePermissions`), granted to `consultant`, `responsible` and `analyst` — see
`docs/rbac.md`. The analyst is the person answering the questionnaire, and asking what a control means is the point of
the feature; the panel only exposes what the legislation says and what they can already read.

## When the AI is down

The AI Service unreachable, or an answer that fails the checks, is a `503` (`ASSISTANT_UNAVAILABLE`) with the
Portuguese message "O assistente não está disponível de momento. Tente mais tarde ou pergunte ao seu consultor." The
page keeps working: the panel shows the error, the question stays in the box and the consultant action is still there.

## Configuration

`alinha.assistant.consultant-email` (from `secret/alinha/app`, optional) is the address behind "Perguntar ao
consultor": the panel opens a `mailto:` with the question in the body. Without it, the action copies the question and
tells the person to send it to their consultant. It is runtime configuration, not a build-time `VITE_*` value.
