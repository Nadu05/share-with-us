package com.sharewithus.transfer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Repository tests for the private {@link Message} entity. Verifies private
 * rows are always stored with a non-null recipient, conversation queries
 * return both directions, and content columns hold ciphertext only.
 */
@SpringBootTest
@Transactional
class MessageRepositoryTest {

    @Autowired
    private MessageRepository repository;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
    }

    @Test
    void shouldSaveAndQueryPrivateMessagesByConversation() {
        String alice = "user-alice";
        String bob = "user-bob";

        Message m1 = Message.forPrivate(alice, bob, new byte[12], new byte[]{1, 2, 3});
        Message m2 = Message.forPrivate(bob, alice, new byte[12], new byte[]{4, 5});
        Message other = Message.forPrivate(alice, "user-carol", new byte[12], new byte[]{9});
        repository.saveAll(List.of(m1, m2, other));

        List<Message> conversation = repository.findConversation(alice, bob);
        assertThat(conversation).hasSize(2);
        assertThat(conversation).extracting(Message::getSenderId)
                .containsExactlyInAnyOrder(alice, bob);

        // Direction-specific queries also work.
        assertThat(repository.findBySenderIdAndRecipientIdOrderByCreatedAtAsc(alice, bob))
                .hasSize(1);
        assertThat(repository.findByRecipientIdAndSenderIdOrderByCreatedAtAsc(alice, bob))
                .hasSize(1);
    }

    @Test
    void privateMessagesAlwaysHaveNonNullRecipient() {
        Message msg = repository.save(Message.forPrivate("a", "b", new byte[12], new byte[]{1}));
        assertThat(msg.getRecipientId()).isEqualTo("b");
        assertThat(msg.getCreatedAt()).isNotNull();

        // There is intentionally no group/public message variant: the factory
        // and constructor both require a recipient.
        assertThatThrownBy(() -> Message.forPrivate("a", null, new byte[12], new byte[]{1}))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void contentColumnsStoreCiphertextAndNeverPlaintextOrKeys() {
        byte[] iv = new byte[12];
        byte[] ciphertext = new byte[]{10, 20, 30, 40};
        Message msg = repository.save(Message.forPrivate("a", "b", iv, ciphertext));

        Message loaded = repository.findById(msg.getId()).orElseThrow();
        assertThat(loaded.getIv()).isEqualTo(iv);
        assertThat(loaded.getEncryptedContent()).isEqualTo(ciphertext);

        // Defensive copies: mutating a returned array must not corrupt the
        // entity's internal state or what a fresh load returns.
        byte[] returnedIv = loaded.getIv();
        returnedIv[0] = 99;
        assertThat(loaded.getIv()[0]).isEqualTo((byte) 0);
        assertThat(repository.findById(msg.getId()).orElseThrow().getIv()[0])
                .isEqualTo((byte) 0);

        byte[] returnedContent = loaded.getEncryptedContent();
        returnedContent[0] = 99;
        assertThat(loaded.getEncryptedContent()[0]).isEqualTo((byte) 10);
        assertThat(repository.findById(msg.getId()).orElseThrow().getEncryptedContent()[0])
                .isEqualTo((byte) 10);

        // toString must not leak content material.
        assertThat(loaded.toString()).doesNotContain("10, 20").doesNotContain("iv=");
    }

    @Test
    void constructorAndFactoryDefensivelyCopyInputArrays() {
        byte[] iv = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        byte[] ciphertext = new byte[]{50, 60, 70};

        Message msg = Message.forPrivate("a", "b", iv, ciphertext);

        // Mutating the caller's arrays after construction must not affect
        // the entity's stored data.
        iv[0] = 99;
        ciphertext[0] = 99;

        assertThat(msg.getIv()[0]).isEqualTo((byte) 1);
        assertThat(msg.getEncryptedContent()[0]).isEqualTo((byte) 50);

        // Same guarantee through the setters.
        msg.setIv(iv);
        msg.setEncryptedContent(ciphertext);
        iv[0] = 77;
        ciphertext[0] = 77;
        assertThat(msg.getIv()[0]).isEqualTo((byte) 99);
        assertThat(msg.getEncryptedContent()[0]).isEqualTo((byte) 99);
    }
}
