package com.sharewithus.transfer;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PrivateMessageHistoryRepository
        extends JpaRepository<PrivateMessageHistory, String> {

    @Query("SELECT m FROM PrivateMessageHistory m "
            + "WHERE (m.senderId = :first AND m.recipientId = :second) "
            + "OR (m.senderId = :second AND m.recipientId = :first) "
            + "ORDER BY m.createdAt ASC")
    List<PrivateMessageHistory> findConversation(
            @Param("first") String firstUserId,
            @Param("second") String secondUserId);
}
