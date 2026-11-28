package com.sharewithus.transfer;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileChunkAndMetadataTest {

    @Test
    void shouldEncodeAndDecodeFileChunk() {
        String transferId = UUID.randomUUID().toString();
        int chunkIndex = 42;
        byte[] payload = "Test file chunk binary payload".getBytes(StandardCharsets.UTF_8);

        FileChunk chunk = new FileChunk(transferId, chunkIndex, payload);
        byte[] encoded = chunk.encode();

        assertThat(encoded.length).isEqualTo(FileChunk.HEADER_BYTES + payload.length);

        FileChunk decoded = FileChunk.decode(encoded);
        assertThat(decoded.transferId()).isEqualTo(transferId);
        assertThat(decoded.chunkIndex()).isEqualTo(chunkIndex);
        assertThat(decoded.data()).isEqualTo(payload);
        assertThat(decoded).isEqualTo(chunk);
    }

    @Test
    void shouldRejectInvalidFileChunk() {
        assertThatThrownBy(() -> new FileChunk("short-id", 0, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new FileChunk(UUID.randomUUID().toString(), -1, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> FileChunk.decode(new byte[10]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldSerializeAndDeserializeFileMetadata() {
        String transferId = UUID.randomUUID().toString();
        FileMetadata meta = FileMetadata.create(
                transferId,
                "room-101",
                "user-alice",
                "report.docx",
                150_000L,
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        );

        byte[] jsonBytes = meta.toBytes();
        FileMetadata restored = FileMetadata.fromBytes(jsonBytes);

        assertThat(restored.transferId()).isEqualTo(transferId);
        assertThat(restored.roomId()).isEqualTo("room-101");
        assertThat(restored.senderId()).isEqualTo("user-alice");
        assertThat(restored.fileName()).isEqualTo("report.docx");
        assertThat(restored.sizeBytes()).isEqualTo(150_000L);
        assertThat(restored.sha256Hash()).isEqualTo(meta.sha256Hash());
        assertThat(restored.chunkSize()).isEqualTo(GroupFileConstants.CHUNK_SIZE_BYTES);
        assertThat(restored.totalChunks()).isEqualTo((int) Math.ceil(150_000.0 / GroupFileConstants.CHUNK_SIZE_BYTES));
    }
}
