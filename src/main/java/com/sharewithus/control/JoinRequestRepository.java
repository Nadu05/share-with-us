package com.sharewithus.control;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface JoinRequestRepository extends JpaRepository<JoinRequest, String> {

    List<JoinRequest> findByRoomIdAndStatusOrderByRequestedAtAsc(String roomId, JoinRequest.Status status);

    Optional<JoinRequest> findFirstByRoomIdAndRequesterUserIdAndStatus(
            String roomId,
            String requesterUserId,
            JoinRequest.Status status
    );

    @Transactional
    void deleteByRoomId(String roomId);
}
