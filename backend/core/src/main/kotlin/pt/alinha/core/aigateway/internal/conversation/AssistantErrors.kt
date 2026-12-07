package pt.alinha.core.aigateway.internal.conversation

/** A field the request got wrong, with its message in European Portuguese for the form. */
class InvalidConversationInputException(val field: String, override val message: String) : RuntimeException(message)

/** Not a conversation the caller may see in this organization (or none at all): always a plain 404. */
class ConversationNotFoundException : RuntimeException("conversation not found")

/** A review asked for a conversation that is not waiting for one. */
class NotAwaitingReviewException : RuntimeException("conversation is not awaiting review")

/** A reviewer asked to approve their own conversation: a person never approves the AI's drafts to themselves. */
class SelfReviewException : RuntimeException("a conversation cannot be reviewed by its owner")

/** `kind=policy_draft` is reserved for RF23's policy-draft flow (#355), not available yet. */
class PolicyDraftNotAvailableException : RuntimeException("policy drafts are not available yet")
