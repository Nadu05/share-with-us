package com.sharewithus.gateway;

import com.sharewithus.common.DownloadFileDescriptor;
import com.sharewithus.common.DownloadFileResolver;
import com.sharewithus.config.AppProperties;
import com.sharewithus.saved.SavedItemService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Issues and validates short-lived HTTP 8080 download tokens against H2 and file resolvers.
 */
@Service
public class DownloadTokenService {

    public sealed interface TokenResolution permits TokenResolution.Valid, TokenResolution.Forbidden, TokenResolution.NotFound {
        record Valid(DownloadFileDescriptor descriptor) implements TokenResolution {}
        record Forbidden(String reason) implements TokenResolution {}
        record NotFound(String reason) implements TokenResolution {}
    }

    private final DownloadTokenRepository tokenRepository;
    private final SavedItemService savedItemService;
    private final List<DownloadFileResolver> fileResolvers;
    private final LanAddressResolver lanAddressResolver;
    private final AppProperties appProperties;

    public DownloadTokenService(
            DownloadTokenRepository tokenRepository,
            SavedItemService savedItemService,
            List<DownloadFileResolver> fileResolvers,
            LanAddressResolver lanAddressResolver,
            AppProperties appProperties) {
        this.tokenRepository = tokenRepository;
        this.savedItemService = savedItemService;
        this.fileResolvers = fileResolvers;
        this.lanAddressResolver = lanAddressResolver;
        this.appProperties = appProperties;
    }

    @Transactional
    public DownloadToken createTokenForSavedItem(String savedItemId, String createdByUserId) {
        if (savedItemService.resolveSavedFile(savedItemId).isEmpty()) {
            throw new IllegalArgumentException("Saved file snapshot not found: " + savedItemId);
        }
        return persistToken(DownloadToken.TargetType.SAVED_ITEM, savedItemId, createdByUserId);
    }

    @Transactional
    public DownloadToken createTokenForFileRecord(String fileId, String createdByUserId) {
        if (resolveFileRecord(fileId).isEmpty()) {
            throw new IllegalArgumentException("FileRecord not found: " + fileId);
        }
        return persistToken(DownloadToken.TargetType.FILE_RECORD, fileId, createdByUserId);
    }

    /** LAN IP advertised inside generated download URLs (site-local IPv4, else 127.0.0.1). */
    public String resolveAdvertisedHost() {
        return lanAddressResolver.resolveHostAddress();
    }

    public String buildDownloadUrl(DownloadToken token) {
        return buildDownloadUrl(token.getToken(), lanAddressResolver.resolveHostAddress(), appProperties.getPorts().getHttp());
    }

    public String buildDownloadUrl(String token, String hostIp, int httpPort) {
        String effectiveHost = (hostIp == null || hostIp.isBlank())
                ? lanAddressResolver.resolveHostAddress()
                : hostIp.trim();
        return "http://" + effectiveHost + ":" + httpPort + "/download?token=" + token;
    }

    @Transactional(readOnly = true)
    public TokenResolution resolveToken(String tokenValue) {
        if (tokenValue == null || tokenValue.isBlank()) {
            return new TokenResolution.Forbidden("Missing download token.");
        }
        Optional<DownloadToken> tokenOpt = tokenRepository.findById(tokenValue.trim());
        if (tokenOpt.isEmpty()) {
            return new TokenResolution.Forbidden("Invalid download token.");
        }
        DownloadToken token = tokenOpt.get();
        if (token.isExpired(Instant.now())) {
            return new TokenResolution.Forbidden("Download token has expired.");
        }

        Optional<DownloadFileDescriptor> descriptorOpt = switch (token.getTargetType()) {
            case SAVED_ITEM -> savedItemService.resolveSavedFile(token.getTargetId());
            case FILE_RECORD -> resolveFileRecord(token.getTargetId());
        };
        if (descriptorOpt.isEmpty()) {
            return new TokenResolution.NotFound("Target file metadata no longer exists.");
        }

        DownloadFileDescriptor descriptor = descriptorOpt.get();
        if (descriptor.storedPath() == null) {
            return new TokenResolution.NotFound("Target file path is missing.");
        }
        Path filePath = Path.of(descriptor.storedPath());
        if (!Files.isRegularFile(filePath) || !Files.isReadable(filePath)) {
            return new TokenResolution.NotFound("Target file could not be read from disk.");
        }
        return new TokenResolution.Valid(descriptor);
    }

    private DownloadToken persistToken(DownloadToken.TargetType targetType, String targetId, String createdByUserId) {
        int ttlMinutes = Math.max(1, appProperties.getHttp().getTokenTtlMinutes());
        Instant expiresAt = Instant.now().plus(Duration.ofMinutes(ttlMinutes));
        return tokenRepository.save(new DownloadToken(
                targetType,
                targetId,
                createdByUserId != null && !createdByUserId.isBlank() ? createdByUserId : "local",
                expiresAt
        ));
    }

    private Optional<DownloadFileDescriptor> resolveFileRecord(String fileId) {
        for (DownloadFileResolver resolver : fileResolvers) {
            Optional<DownloadFileDescriptor> found = resolver.resolveFile(fileId);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }
}
