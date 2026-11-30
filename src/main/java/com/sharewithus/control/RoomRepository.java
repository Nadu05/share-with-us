package com.sharewithus.control;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface RoomRepository extends JpaRepository<Room, String> {

    Optional<Room> findByInviteCodeIgnoreCase(String inviteCode);

    List<Room> findByHostUserIdOrderByCreatedAtDesc(String hostUserId);
}
