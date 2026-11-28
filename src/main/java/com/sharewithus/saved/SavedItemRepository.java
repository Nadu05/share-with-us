package com.sharewithus.saved;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SavedItemRepository extends JpaRepository<SavedItem, String> {

    List<SavedItem> findByUserIdOrderBySavedAtDesc(String userId);

    Optional<SavedItem> findByUserIdAndSourceItemId(String userId, String sourceItemId);

    Optional<SavedItem> findByIdAndUserId(String id, String userId);
}
