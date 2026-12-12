package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import org.springframework.data.repository.query.Param
import java.util.UUID

/** No tenant filter: every query names the owner, so a person never reads another's conversation. */
interface PortfolioConversationRepository : Repository<PortfolioConversation, UUID> {
    fun save(conversation: PortfolioConversation): PortfolioConversation

    fun findByIdAndOwnerSub(id: UUID, ownerSub: String): PortfolioConversation?

    fun findByOwnerSubOrderByUpdatedAtDesc(ownerSub: String): List<PortfolioConversation>

    @Modifying
    @Query("delete from PortfolioConversation c where c.id = :id and c.ownerSub = :owner")
    fun deleteByIdAndOwner(@Param("id") id: UUID, @Param("owner") owner: String): Int
}

interface PortfolioMessageRepository : Repository<PortfolioMessage, UUID> {
    fun save(message: PortfolioMessage): PortfolioMessage

    fun findByConversationIdOrderByCreatedAtAscIdAsc(conversationId: UUID): List<PortfolioMessage>
}

interface PortfolioAuditRepository : Repository<PortfolioAuditEvent, UUID> {
    fun save(event: PortfolioAuditEvent): PortfolioAuditEvent
}
