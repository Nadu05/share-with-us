package com.sharewithus.control;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface RoomMemberRepository extends JpaRepository<RoomMember, String> {

    List<RoomMember> findByRoomIdOrderByJoinedAtAsc(String roomId);

    Optional<RoomMember> findByRoomIdAndUserId(String roomId, String userId);

    boolean existsByRoomIdAndUserId(String roomId, String userId);

    long countByRoomId(String roomId);

    @Transactional
    void deleteByRoomIdAndUserId(String roomId, String userId);

    @Transactional
    void deleteByRoomId(String roomId);
}
