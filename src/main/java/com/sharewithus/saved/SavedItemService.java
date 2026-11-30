package com.sharewithus.saved;

import com.sharewithus.common.DownloadFileDescriptor;
import com.sharewithus.config.AppProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages permanent user-scoped local snapshots of messages and files.
 */
@Service
public class SavedItemService {

    private static final int MAX_MESSAGE_TITLE_LENGTH = 72;

    private final SavedItemRepository savedItemRepository;
    private final AppProperties appProperties;

    public SavedItemService(SavedItemRepository savedItemRepository, AppProperties appProperties) {
        this.savedItemRepository = savedItemRepository;
        this.appProperties = appProperties;
    }

    @Transactional
    public SaveOutcome saveMessage(
            String userId,
            String sourceItemId,
            String title,
            String content,
            String sourceContext,
            String senderName,
            Instant originalTimestamp) {
        requireNonBlank(userId, "userId");
        requireNonBlank(content, "message content");

        String normalizedSourceId = normalizeNullable(sourceItemId);
        if (normalizedSourceId != null) {
            Optional<SavedItem> existing = savedItemRepository
                    .findByUserIdAndSourceItemId(userId, normalizedSourceId);
            if (existing.isPresent()) {
                return new SaveOutcome(existing.get(), true);
            }
        }

        String resolvedTitle = (title == null || title.isBlank())
                ? deriveMessageTitle(content)
                : title.trim();
        long sizeBytes = content.getBytes(StandardCharsets.UTF_8).length;

        SavedItem saved = savedItemRepository.save(SavedItem.messageSnapshot(
                userId,
                normalizedSourceId,
                resolvedTitle,
                content,
                sizeBytes,
                fallback(sourceContext, "Local Room"),
                fallback(senderName, "Unknown"),
                originalTimestamp != null ? originalTimestamp : Instant.now()
        ));
        return new SaveOutcome(saved, false);
    }

    @Transactional
    public SaveOutcome saveFile(
            String userId,
            String sourceItemId,
            Path sourceFilePath,
            String originalName,
            String contentType,
            String sha256Hash,
            String sourceContext,
            String senderName,
            Instant originalTimestamp) {
        requireNonBlank(userId, "userId");
        if (sourceFilePath == null || !Files.isRegularFile(sourceFilePath) || !Files.isReadable(sourceFilePath)) {
            throw new IllegalArgumentException("Source file does not exist or is not readable: " + sourceFilePath);
        }

        String normalizedSourceId = normalizeNullable(sourceItemId);
        if (normalizedSourceId != null) {
            Optional<SavedItem> existing = savedItemRepository
                    .findByUserIdAndSourceItemId(userId, normalizedSourceId);
            if (existing.isPresent()) {
                return new SaveOutcome(existing.get(), true);
            }
        }

        String resolvedName = (originalName == null || originalName.isBlank())
                ? sourceFilePath.getFileName().toString()
                : Path.of(originalName).getFileName().toString();

        Path savedDir = Path.of(appProperties.getSaved().getDir()).toAbsolutePath().normalize();
        Path snapshotTarget = savedDir.resolve(UUID.randomUUID().toString());
        try {
            Files.createDirectories(savedDir);
            Files.copy(sourceFilePath, snapshotTarget, StandardCopyOption.REPLACE_EXISTING);
            long sizeBytes = Files.size(snapshotTarget);
            String resolvedContentType = resolveContentType(contentType, sourceFilePath, resolvedName);

            SavedItem saved = savedItemRepository.save(SavedItem.fileSnapshot(
                    userId,
                    normalizedSourceId,
                    resolvedName,
                    snapshotTarget.toString(),
                    resolvedContentType,
                    sizeBytes,
                    normalizeNullable(sha256Hash),
                    fallback(sourceContext, "Local Room"),
                    fallback(senderName, "Unknown"),
                    originalTimestamp != null ? originalTimestamp : Instant.now()
            ));
            return new SaveOutcome(saved, false);
        } catch (IOException ex) {
            deleteSnapshotAfterFailure(snapshotTarget, ex);
            throw new IllegalStateException("Failed to snapshot file into Saved Area", ex);
        } catch (RuntimeException ex) {
            deleteSnapshotAfterFailure(snapshotTarget, ex);
            throw ex;
        }
    }

    private static void deleteSnapshotAfterFailure(Path snapshotTarget, Exception failure) {
        try {
            Files.deleteIfExists(snapshotTarget);
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    @Transactional(readOnly = true)
    public List<SavedItem> listForUser(
            String userId,
            SavedItem.SavedItemType filterType,
            String searchQuery) {
        requireNonBlank(userId, "userId");
        String query = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);

        return savedItemRepository.findByUserIdOrderBySavedAtDesc(userId).stream()
                .filter(item -> filterType == null || item.getType() == filterType)
                .filter(item -> query.isEmpty() || matchesQuery(item, query))
                .toList();
    }

    @Transactional(readOnly = true)
    public SavedMetrics getMetrics(String userId) {
        requireNonBlank(userId, "userId");
        List<SavedItem> all = savedItemRepository.findByUserIdOrderBySavedAtDesc(userId);
        long msgCount = 0;
        long fileCount = 0;
        long fileBytes = 0;
        for (SavedItem item : all) {
            if (item.getType() == SavedItem.SavedItemType.MESSAGE) {
                msgCount++;
            } else {
                fileCount++;
                fileBytes += item.getSizeBytes();
            }
        }
        return new SavedMetrics(msgCount, fileCount, fileBytes);
    }

    @Transactional(readOnly = true)
    public Optional<DownloadFileDescriptor> resolveSavedFile(String savedItemId) {
        if (savedItemId == null || savedItemId.isBlank()) {
            return Optional.empty();
        }
        return savedItemRepository.findById(savedItemId)
                .filter(item -> item.getType() == SavedItem.SavedItemType.FILE)
                .filter(item -> item.getSnapshotFilePath() != null)
                .map(item -> new DownloadFileDescriptor(
                        item.getId(),
                        item.getOriginalName() != null ? item.getOriginalName() : item.getTitle(),
                        item.getSnapshotFilePath(),
                        item.getSizeBytes(),
                        item.getContentType() != null ? item.getContentType() : "application/octet-stream",
                        item.getSha256Hash()
                ));
    }

    @Transactional
    public void removeItem(String userId, String itemId) {
        requireNonBlank(userId, "userId");
        requireNonBlank(itemId, "itemId");

        SavedItem item = savedItemRepository.findByIdAndUserId(itemId, userId)
                .orElseThrow(() -> new IllegalArgumentException("Saved item not found for user."));

        savedItemRepository.delete(item);
        if (item.getType() == SavedItem.SavedItemType.FILE && item.getSnapshotFilePath() != null) {
            try {
                Files.deleteIfExists(Path.of(item.getSnapshotFilePath()));
            } catch (IOException ignored) {
            }
        }
    }

    @Transactional(readOnly = true)
    public int exportSelection(String userId, List<String> itemIds, Path targetDirectory) throws IOException {
        requireNonBlank(userId, "userId");
        if (targetDirectory == null) {
            throw new IllegalArgumentException("Target directory is required.");
        }
        Files.createDirectories(targetDirectory);

        int exported = 0;
        for (String itemId : itemIds) {
            Optional<SavedItem> itemOpt = savedItemRepository.findByIdAndUserId(itemId, userId);
            if (itemOpt.isEmpty()) {
                continue;
            }
            SavedItem item = itemOpt.get();
            if (item.getType() == SavedItem.SavedItemType.FILE && item.getSnapshotFilePath() != null) {
                Path source = Path.of(item.getSnapshotFilePath());
                if (Files.isRegularFile(source)) {
                    String safeName = sanitizeFilename(
                            item.getOriginalName() != null ? item.getOriginalName() : item.getTitle());
                    Path dest = resolveUniquePath(targetDirectory, safeName);
                    Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
                    exported++;
                }
            } else if (item.getType() == SavedItem.SavedItemType.MESSAGE) {
                String baseName = sanitizeFilename(item.getTitle());
                if (!baseName.toLowerCase(Locale.ROOT).endsWith(".txt")) {
                    baseName = baseName + ".txt";
                }
                Path dest = resolveUniquePath(targetDirectory, baseName);
                String transcript = "Sender: " + item.getSenderName() + System.lineSeparator()
                        + "Source: " + item.getSourceContext() + System.lineSeparator()
                        + "Original Time: " + item.getOriginalTimestamp() + System.lineSeparator()
                        + "Saved At: " + item.getSavedAt() + System.lineSeparator()
                        + "---" + System.lineSeparator()
                        + (item.getSnapshotContent() != null ? item.getSnapshotContent() : "");
                Files.writeString(dest, transcript, StandardCharsets.UTF_8);
                exported++;
            }
        }
        return exported;
    }

    private static boolean matchesQuery(SavedItem item, String query) {
        return containsIgnoreCase(item.getTitle(), query)
                || containsIgnoreCase(item.getOriginalName(), query)
                || containsIgnoreCase(item.getSnapshotContent(), query)
                || containsIgnoreCase(item.getSourceContext(), query)
                || containsIgnoreCase(item.getSenderName(), query);
    }

    private static boolean containsIgnoreCase(String value, String lowerQuery) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    private static String deriveMessageTitle(String content) {
        String singleLine = content.replaceAll("\\s+", " ").trim();
        if (singleLine.length() <= MAX_MESSAGE_TITLE_LENGTH) {
            return singleLine;
        }
        return singleLine.substring(0, MAX_MESSAGE_TITLE_LENGTH - 3) + "...";
    }

    private static String resolveContentType(String provided, Path sourceFilePath, String fileName) {
        if (provided != null && !provided.isBlank()) {
            return provided.trim();
        }
        try {
            String probed = Files.probeContentType(sourceFilePath);
            if (probed != null && !probed.isBlank()) {
                return probed;
            }
        } catch (IOException ignored) {
        }
        return probeByExtension(fileName);
    }

    public static String probeByExtension(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log")) return "text/plain; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    private static Path resolveUniquePath(Path directory, String fileName) {
        Path candidate = directory.resolve(fileName);
        if (!Files.exists(candidate)) {
            return candidate;
        }
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        int index = 1;
        while (Files.exists(candidate)) {
            candidate = directory.resolve(stem + " (" + index + ")" + ext);
            index++;
        }
        return candidate;
    }

    private static String sanitizeFilename(String name) {
        String cleaned = (name == null || name.isBlank()) ? "saved-item" : name.trim();
        cleaned = cleaned.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
        return cleaned.isBlank() ? "saved-item" : cleaned;
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank.");
        }
    }

    private static String normalizeNullable(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String fallback(String value, String defaultValue) {
        return (value == null || value.isBlank()) ? defaultValue : value.trim();
    }
}
