package com.sharewithus.transfer;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Spring Data JPA repository for private {@link Message} entities in H2.
 * All rows are private messages ({@code recipient_id} is never null).
 */
@Repository
public interface MessageRepository extends JpaRepository<Message, String> {

    /** Messages sent by {@code senderId} to {@code recipientId}, oldest first. */
    List<Message> findBySenderIdAndRecipientIdOrderByCreatedAtAsc(String senderId, String recipientId);

    /** Messages received by {@code recipientId} from {@code senderId}, oldest first. */
    List<Message> findByRecipientIdAndSenderIdOrderByCreatedAtAsc(String recipientId, String senderId);

    /** Full local conversation between two peers, both directions, oldest first. */
    @Query("SELECT m FROM Message m WHERE (m.senderId = :a AND m.recipientId = :b) "
            + "OR (m.senderId = :b AND m.recipientId = :a) ORDER BY m.createdAt ASC")
    List<Message> findConversation(@Param("a") String userA, @Param("b") String userB);
}
