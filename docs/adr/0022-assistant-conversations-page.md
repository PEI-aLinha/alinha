# ADR 0022 — The assistant is also a page («Conversas»)

- **Status:** accepted
- **Date:** 2026-12-11
- **Supersedes:** none (amends ADR 0016: where the chat is shown)
- **Refs:** technical report RF21; `docs/ai-assistant.md`

## Context
ADR 0016 put the chat on every page as a floating panel, with a full-screen mode. That suits a quick question without
leaving a screen. Working through several conversations, long answers and the cards the assistant proposes needs more
room, an address of its own and a place in the menu.

## Decision
- **The chat has a page in each organization area**: `/org/:org/assistant/:conversationId?` and
  `/portfolio/:org/assistant/:conversationId?`, in the menu as «Conversas», with `conversation:read`. The list of
  conversations is on the left (tabs on small screens), one composer stays at the bottom, and only the messages scroll.
  There is no page on `/portfolio` itself: a conversation belongs to an organization.
- **The page is the primary way in; the floating panel stays** on every other page, so a question can be asked without
  leaving a screen. On the page there is no panel and no button for it: never two chats at once.
- **The address says which conversation is open.** Without an id it is a new one; the first question creates it and
  replaces the address. An unknown id is asked for again and, if still missing, says that the conversation no longer
  exists and goes back to the new one.
- **Links to a conversation open the page.** `?chat=<id>` on an area's index (the notifications' links) redirects to
  it, and the consultant's inbox links to it directly. On other pages the panel still handles `?chat=`.
- **The page sends no page route** with a question: being on the chat says nothing about what the person is working on.
- `assistant` and everything below it is reserved for the shell: a plugin that uses it stops the app at start-up.
- Panel and page share one state hook (`assistant/useAssistantChat.tsx`), so they behave the same. The API, the
  permissions and what is stored (ADR 0016) do not change.

## Considered options
- **Replace the floating panel with the page.** One chat only, but asking about the screen being looked at would mean
  leaving it.
- **Only the full-screen mode of the panel.** No address, no menu entry, and the browser's back button does not work.

## Consequences
- A draft that was not sent is lost on leaving the page (the panel keeps its own while the shell is open).
- A question asked on the page reaches the assistant without a route, so "this page" style questions belong to the
  panel.
