package pt.alinha.core.aigateway.internal.conversation

/** A field the request got wrong, with its message in European Portuguese for the form. */
class InvalidConversationInputException(val field: String, override val message: String) : RuntimeException(message)

/** Not a conversation the caller may see in this organization (or none at all): always a plain 404. */
class ConversationNotFoundException : RuntimeException("conversation not found")

/** A review asked for a conversation that is not waiting for one. */
class NotAwaitingReviewException : RuntimeException("conversation is not awaiting review")

/** A reviewer asked to approve their own conversation: a person never approves the AI's drafts to themselves. */
class SelfReviewException : RuntimeException("a conversation cannot be reviewed by its owner")

/** A policy draft asked in a conversation that is not a `policy_draft`, or while a consultant is in the thread. */
class NotPolicyDraftException : RuntimeException("conversation does not take a policy draft now")

/** The rated message is not an assistant reply the owner can read in this conversation. */
class MessageNotRatableException : RuntimeException("only an assistant reply can be rated")

/** The AI Service could not give a policy draft or an excerpt (an outage, or an answer that failed the checks): a 502. */
class AssistantUpstreamException : RuntimeException("the AI Service could not answer")

/** A reference the knowledge base does not list: a plain 404. */
class SourceNotFoundException : RuntimeException("source not found")

/** A consultant wrote or handed back a conversation that is not handed off to a consultant (ADR 0018). */
class NotHandedOffException : RuntimeException("conversation is not handed off")

/** The action is not in this conversation (or its reply is still held): a plain 404. */
class ActionNotFoundException : RuntimeException("proposed action not found")

/** What the person did with a proposed action was already reported: a state is final (ADR 0019). */
class ActionResultFinalException : RuntimeException("proposed action already settled")

/** Not a message of this conversation the owner can read: a plain 404. */
class MessageNotFoundException : RuntimeException("message not found")

/** The card was not executed, or the assistant has already gone on after it (ADR 0023, amendment): a 409. */
class ActionNotContinuableException : RuntimeException("proposed action cannot continue")

/** A reply was asked for in a conversation where the client has asked nothing yet (ADR 0024): a 409. */
class NothingToAnswerException : RuntimeException("conversation has no question to answer")

/** The assistant could not suggest a reply: the legislation does not cover the question, or the answer failed the checks (ADR 0024). */
class SuggestionNotAvailableException : RuntimeException("no reply could be suggested")
