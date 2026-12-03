package com.sharewithus.transfer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class PrivateMessageHistoryRepositoryTest {

    @Autowired
    private PrivateMessageHistoryRepository repository;

    @Autowired
    private PrivateMessageHistoryService history;

    @BeforeEach
    void clearHistory() {
        repository.deleteAll();
    }

    @Test
    void conversationPersistsPendingSentFailedAndReceivedStatesLocally() {
        PrivateMessageHistory pending =
                history.recordPending("alice", "bob", "outgoing message");
        history.markSent(pending.getId());

        PrivateMessageHistory failed =
                history.recordPending("alice", "bob", "message with no ACK");
        history.markFailed(failed.getId(), "connection refused");

        PrivateMessageHistory received =
                history.recordReceived("bob", "alice", "incoming message");

        assertThat(history.loadConversation("alice", "bob"))
                .extracting(PrivateMessageHistory::getState)
                .containsExactly(
                        PrivateMessageHistory.State.SENT,
                        PrivateMessageHistory.State.FAILED,
                        PrivateMessageHistory.State.RECEIVED);
        assertThat(received.isSenderIdentityVerified()).isTrue();
        assertThat(received.getContent()).isEqualTo("incoming message");
        assertThat(received.toString()).doesNotContain("incoming message");
    }
}
