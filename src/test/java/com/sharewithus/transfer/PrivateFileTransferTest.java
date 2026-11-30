package com.sharewithus.transfer;

import com.sharewithus.crypto.CryptoHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PrivateFileTransferTest {

    private static final long MAX = 26_214_400L;

    @TempDir
    Path tempDir;

    private CryptoHelper cryptoHelper;

    @BeforeEach
    void setUp() {
        cryptoHelper = new CryptoHelper();
    }

    private static Path writeFile(Path dir, String name, byte[] data) throws IOException {
        Path p = dir.resolve(name);
        Files.write(p, data);
        return p;
    }

    private static byte[] sampleData(int size) {
        byte[] d = new byte[size];
        java.util.Arrays.fill(d, (byte) 'a');
        return d;
    }

    // ---------------- Chunking ----------------

    @Test
    @DisplayName("forEachChunk streams file in bounded sequential chunks")
    void chunking_streamsSequentially() throws Exception {
        Path f = writeFile(tempDir, "in.bin", sampleData(PrivateFileTransfer.CHUNK_SIZE_BYTES * 2 + 100));
        List<Integer> seqs = new ArrayList<>();
        List<Integer> lens = new ArrayList<>();
        AtomicInteger total = new AtomicInteger();

        PrivateFileTransfer.forEachChunk(f, PrivateFileTransfer.CHUNK_SIZE_BYTES,
                (chunk, seq, len) -> {
                    seqs.add(seq);
                    lens.add(len);
                    total.addAndGet(len);
                });

        assertThat(seqs).containsExactly(0, 1, 2);
        assertThat(lens).containsExactly(
                PrivateFileTransfer.CHUNK_SIZE_BYTES,
                PrivateFileTransfer.CHUNK_SIZE_BYTES, 100);
        assertThat(total.get()).isEqualTo(Files.size(f));
    }

    @Test
    @DisplayName("empty file yields zero chunks")
    void chunking_emptyFile() throws Exception {
        Path f = writeFile(tempDir, "empty.bin", new byte[0]);
        AtomicInteger count = new AtomicInteger();
        PrivateFileTransfer.forEachChunk(f, 1024, (c, s, l) -> count.incrementAndGet());
        assertThat(count.get()).isZero();
    }

    @Test
    @DisplayName("outbound preflight measures safe name, size, and SHA-256")
    void outboundPreflightMeasuresMetadata() throws Exception {
        Path file = writeFile(tempDir, "outbound.bin", sampleData(4097));

        PrivateFileTransfer.PreparedFile prepared =
                PrivateFileTransfer.preflightOutbound(file, MAX);

        assertThat(prepared.fileName()).isEqualTo("outbound.bin");
        assertThat(prepared.sizeBytes()).isEqualTo(4097);
        assertThat(prepared.sha256Hex())
                .isEqualTo(cryptoHelper.computeSha256(Files.readAllBytes(file)));
        PrivateFileTransfer.verifyUnchanged(prepared);
    }

    @Test
    @DisplayName("outbound preflight accepts empty files and enforces the size limit")
    void outboundPreflightHandlesEmptyAndOversizeFiles() throws Exception {
        Path empty = writeFile(tempDir, "empty-outbound.bin", new byte[0]);
        PrivateFileTransfer.PreparedFile prepared =
                PrivateFileTransfer.preflightOutbound(empty, MAX);
        assertThat(prepared.sizeBytes()).isZero();
        assertThat(prepared.sha256Hex())
                .isEqualTo(cryptoHelper.computeSha256(new byte[0]));

        Path tooLarge = writeFile(tempDir, "too-large.bin", sampleData(10));
        assertThatThrownBy(() -> PrivateFileTransfer.preflightOutbound(tooLarge, 9))
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("exceeds configured limit");
    }

    @Test
    @DisplayName("outbound preflight detects file changes before or during chunking")
    void outboundPreflightDetectsChanges() throws Exception {
        Path file = writeFile(tempDir, "mutable.bin", sampleData(64));
        PrivateFileTransfer.PreparedFile prepared =
                PrivateFileTransfer.preflightOutbound(file, MAX);

        Files.write(file, sampleData(63));
        assertThatThrownBy(() -> PrivateFileTransfer.verifyUnchanged(prepared))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("changed");

        PrivateFileTransfer.PreparedFile changed =
                PrivateFileTransfer.preflightOutbound(file, MAX);
        AtomicInteger chunks = new AtomicInteger();
        assertThatThrownBy(() -> PrivateFileTransfer.forEachChunk(changed, 16, (chunk, seq, len) -> {
            chunks.incrementAndGet();
            if (seq == 0) {
                Files.write(file, sampleData(62));
            }
        })).isInstanceOf(IOException.class)
                .hasMessageContaining("changed");
        assertThat(chunks.get()).isGreaterThan(0);
    }

    // ---------------- Filename safety ----------------

    @Test
    @DisplayName("sanitizeFileName strips paths and rejects traversal")
    void sanitizeFileName_cases() {
        assertThat(PrivateFileTransfer.sanitizeFileName("a/b/c.txt")).isEqualTo("c.txt");
        // Basename extraction keeps the result inside the target dir.
        assertThat(PrivateFileTransfer.sanitizeFileName("..\\evil.txt")).isEqualTo("evil.txt");
        assertThat(PrivateFileTransfer.sanitizeFileName("../evil.txt")).isEqualTo("evil.txt");
        assertThat(PrivateFileTransfer.sanitizeFileName("..")).isNull();
        assertThat(PrivateFileTransfer.sanitizeFileName(".")).isNull();
        assertThat(PrivateFileTransfer.sanitizeFileName("C:\\x")).isEqualTo("x");
        assertThat(PrivateFileTransfer.sanitizeFileName("")).isNull();
        assertThat(PrivateFileTransfer.sanitizeFileName(null)).isNull();
        assertThat(PrivateFileTransfer.sanitizeFileName("  ok.txt  ")).isEqualTo("ok.txt");
    }

    // ---------------- Reassembly ----------------

    private PrivateFileTransfer.Reassembler beginOk(Path dir, Path src, String name)
            throws Exception {
        String sha = cryptoHelper.computeSha256(Files.readAllBytes(src));
        return PrivateFileTransfer.Reassembler.begin(dir, name, Files.size(src), sha, MAX);
    }

    @Test
    @DisplayName("reassembly round-trip verifies SHA-256 and publishes file")
    void reassembly_roundTrip() throws Exception {
        Path src = writeFile(tempDir, "doc.pdf", sampleData(100_000));
        Path outDir = tempDir.resolve("out");
        PrivateFileTransfer.Reassembler r = beginOk(outDir, src, "doc.pdf");

        byte[] data = Files.readAllBytes(src);
        int off = 0, seq = 0;
        while (off < data.length) {
            int len = Math.min(4096, data.length - off);
            r.acceptChunk(seq++, java.util.Arrays.copyOfRange(data, off, off + len));
            off += len;
        }
        Path fin = r.complete();
        assertThat(fin).isEqualTo(outDir.resolve("doc.pdf"));
        assertThat(Files.readAllBytes(fin)).isEqualTo(data);
    }

    @Test
    @DisplayName("corrupted plaintext fails SHA-256 verification and cleans temp")
    void reassembly_corruptionFails() throws Exception {
        Path src = writeFile(tempDir, "f.bin", sampleData(10_000));
        Path outDir = tempDir.resolve("out");
        PrivateFileTransfer.Reassembler r = beginOk(outDir, src, "f.bin");

        byte[] data = Files.readAllBytes(src);
        data[5000] ^= 0x55; // corrupt one byte
        r.acceptChunk(0, data);

        assertThatThrownBy(r::complete)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("SHA-256");
        r.abort();
        // Temp file removed; no final file.
        assertThat(Files.list(outDir).count()).isZero();
    }

    @Test
    @DisplayName("out-of-order and duplicate chunks are rejected")
    void reassembly_sequenceEnforced() throws Exception {
        Path src = writeFile(tempDir, "f.bin", sampleData(5000));
        Path outDir = tempDir.resolve("out");
        PrivateFileTransfer.Reassembler r = beginOk(outDir, src, "f.bin");

        assertThatThrownBy(() -> r.acceptChunk(1, new byte[]{1}))
                .isInstanceOf(GeneralSecurityException.class);
        r.acceptChunk(0, new byte[]{1, 2});
        assertThatThrownBy(() -> r.acceptChunk(0, new byte[]{3}))
                .isInstanceOf(GeneralSecurityException.class);
        r.abort();
    }

    @Test
    @DisplayName("declared size over 25 MB is rejected")
    void reassembly_oversizeRejected() {
        assertThatThrownBy(() -> PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("o"), "big.bin", MAX + 1, "0".repeat(64), Long.MAX_VALUE))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("unsafe names are rejected; traversal names are contained by sanitization")
    void reassembly_nameSafety() throws Exception {
        // Names that cannot be sanitized to a safe component are rejected.
        assertThatThrownBy(() -> PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("o"), "..", 10, "0".repeat(64), MAX))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("o"), "C:evil.dll", 10, "0".repeat(64), MAX))
                .isInstanceOf(GeneralSecurityException.class);

        // "../evil.txt" sanitizes to "evil.txt" and lands inside targetDir.
        Path outDir = tempDir.resolve("out");
        PrivateFileTransfer.Reassembler r = beginOk(outDir, writeFile(tempDir, "e.bin", sampleData(50)),
                "../evil.txt");
        r.acceptChunk(0, Files.readAllBytes(tempDir.resolve("e.bin")));
        assertThat(r.complete()).isEqualTo(outDir.resolve("evil.txt"));
    }

    @Test
    @DisplayName("incomplete transfer cannot complete and abort cleans up")
    void reassembly_incompleteAborted() throws Exception {
        Path src = writeFile(tempDir, "part.bin", sampleData(8000));
        Path outDir = tempDir.resolve("out");
        PrivateFileTransfer.Reassembler r = beginOk(outDir, src, "part.bin");
        r.acceptChunk(0, new byte[4000]);

        assertThatThrownBy(r::complete)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("Incomplete");
        r.abort();
        assertThat(Files.list(outDir).count()).isZero();
    }

    @Test
    @DisplayName("existing final file is never overwritten")
    void reassembly_noOverwrite() throws Exception {
        Path src = writeFile(tempDir, "dup.bin", sampleData(5000));
        Path outDir = tempDir.resolve("out");
        Files.createDirectories(outDir);
        Files.write(outDir.resolve("dup.bin"), "preexisting".getBytes());

        PrivateFileTransfer.Reassembler r = beginOk(outDir, src, "dup.bin");
        r.acceptChunk(0, Files.readAllBytes(src));
        assertThatThrownBy(r::complete).isInstanceOf(IOException.class);
        r.abort();
        assertThat(new String(Files.readAllBytes(outDir.resolve("dup.bin"))))
                .isEqualTo("preexisting");
    }

    @Test
    @DisplayName("chunks exceeding declared size are rejected")
    void reassembly_sizeOverflowRejected() throws Exception {
        Path src = writeFile(tempDir, "s.bin", sampleData(100));
        Path outDir = tempDir.resolve("out");
        PrivateFileTransfer.Reassembler r = beginOk(outDir, src, "s.bin");
        assertThatThrownBy(() -> r.acceptChunk(0, new byte[101]))
                .isInstanceOf(GeneralSecurityException.class);
        r.abort();
    }

    @Test
    @DisplayName("zero-byte file reassembles and publishes with correct empty SHA-256")
    void reassembly_emptyFile() throws Exception {
        Path src = writeFile(tempDir, "empty.bin", new byte[0]);
        String emptySha = cryptoHelper.computeSha256(new byte[0]);
        Path outDir = tempDir.resolve("empty-out");

        // Chunking emits nothing for an empty file — no infinite loop.
        java.util.concurrent.atomic.AtomicInteger chunks =
                new java.util.concurrent.atomic.AtomicInteger();
        PrivateFileTransfer.forEachChunk(src, PrivateFileTransfer.CHUNK_SIZE_BYTES,
                (chunk, seq, len) -> chunks.incrementAndGet());
        assertThat(chunks.get()).isZero();

        PrivateFileTransfer.Reassembler r = PrivateFileTransfer.Reassembler.begin(
                outDir, "empty.bin", 0L, emptySha, 25L * 1024 * 1024);
        Path published = r.complete(); // no acceptChunk calls needed
        assertThat(Files.size(published)).isZero();
        assertThat(cryptoHelper.computeSha256(Files.readAllBytes(published)))
                .isEqualTo(emptySha);
    }
}
