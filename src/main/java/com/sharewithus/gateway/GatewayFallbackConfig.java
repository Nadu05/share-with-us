package com.sharewithus.gateway;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.common.UserSession;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides a local TokenRequester fallback when Member 2's TCP 5000 TOKEN_REQUEST (0x09)
 * implementation is not yet present in the Spring context.
 */
@Configuration
public class GatewayFallbackConfig {

    @Bean
    @ConditionalOnMissingBean(TokenRequester.class)
    public TokenRequester localTokenRequester(
            DownloadTokenService tokenService,
            SessionProvider sessionProvider) {
        return (fileId, roomHostIp) -> {
            String userId = sessionProvider.getCurrentUser()
                    .map(UserSession::userId)
                    .orElse("local");
            DownloadToken token = tokenService.createTokenForFileRecord(fileId, userId);
            return tokenService.buildDownloadUrl(token);
        };
    }
}
