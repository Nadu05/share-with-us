package com.sharewithus.config;

import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.transfer.PrivateChatService;
import com.sharewithus.transfer.PrivateFrameCodec;
import com.sharewithus.transfer.PrivateTlsPeer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.io.IOException;
import java.security.GeneralSecurityException;

/**
 * Member 4 Spring wiring for the direct P2P private transfer stack.
 *
 * All beans are {@link Lazy}: nothing in this configuration is instantiated —
 * and therefore no PKCS12 keystore is generated/loaded and no TCP 5001 socket
 * is bound — merely because the application context starts. The chain
 * {@code PrivateChatService -> PrivateTlsPeer -> SSLContext -> keystore} is
 * only built when {@link PrivateChatService} is first requested (e.g. when the
 * user starts the private listener from the UI).
 *
 * {@code PrivateChatService.stop()} is registered as the bean destroy method so
 * application shutdown closes the TLS listener, active sockets, and reader
 * threads.
 *
 * Member 2 supplies {@code PeerLookupGateway} through its scanned
 * {@code @Service @Primary RoomService}; this configuration intentionally does
 * not declare a duplicate or fallback lookup implementation.
 */
@Configuration
public class PrivateChatConfig {

    @Bean
    @Lazy
    public PrivateFrameCodec privateFrameCodec(AppProperties appProperties) {
        return new PrivateFrameCodec(appProperties);
    }

    @Bean
    @Lazy
    public PrivateTlsPeer privateTlsPeer(AppProperties appProperties,
                                         PrivateFrameCodec privateFrameCodec,
                                         TlsKeyStoreManager keyStoreManager)
            throws GeneralSecurityException, IOException {
        return new PrivateTlsPeer(appProperties, privateFrameCodec, keyStoreManager);
    }

    @Bean(destroyMethod = "stop")
    @Lazy
    public PrivateChatService privateChatService(PrivateTlsPeer privateTlsPeer,
                                                 AppProperties appProperties) {
        return new PrivateChatService(privateTlsPeer, appProperties);
    }
}
