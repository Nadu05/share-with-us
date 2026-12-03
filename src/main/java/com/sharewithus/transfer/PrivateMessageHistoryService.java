package com.sharewithus.transfer;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class PrivateMessageHistoryService {

    private final PrivateMessageHistoryRepository repository;

    public PrivateMessageHistoryService(PrivateMessageHistoryRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public PrivateMessageHistory recordPending(String senderId, String recipientId, String content) {
        return repository.save(PrivateMessageHistory.pending(senderId, recipientId, content));
    }

    @Transactional
    public void markSent(String id) {
        updatePending(id, null);
    }

    @Transactional
    public void markFailed(String id, String reason) {
        updatePending(id, reason);
    }

    private void updatePending(String id, String failureReason) {
        PrivateMessageHistory message = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Private message history entry not found"));
        if (failureReason == null) {
            message.markSent();
        } else {
            message.markFailed(failureReason);
        }
        repository.save(message);
    }

    @Transactional
    public PrivateMessageHistory recordReceived(String senderId, String recipientId, String content) {
        return repository.save(PrivateMessageHistory.received(senderId, recipientId, content));
    }

    @Transactional(readOnly = true)
    public List<PrivateMessageHistory> loadConversation(String firstUserId, String secondUserId) {
        if (firstUserId == null || firstUserId.isBlank()
                || secondUserId == null || secondUserId.isBlank()) {
            return List.of();
        }
        return repository.findConversation(firstUserId.trim(), secondUserId.trim());
    }
}
