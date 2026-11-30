package com.sharewithus.control;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Repository
public interface GroupMessageRepository extends JpaRepository<GroupMessage, String> {

    List<GroupMessage> findByRoomIdOrderBySentAtAsc(String roomId);

    List<GroupMessage> findByRoomIdAndSentAtAfterOrderBySentAtAsc(String roomId, Instant cutoff);

    @Transactional
    int deleteByRoomIdAndSentAtBefore(String roomId, Instant cutoff);

    @Transactional
    void deleteByRoomId(String roomId);
}
