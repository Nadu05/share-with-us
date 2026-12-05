package com.sharewithus.config;

import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.crypto.ProvisionalSelfSignedTrustManager;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.transfer.PrivateChatService;
import com.sharewithus.transfer.PrivateFrameCodec;
import com.sharewithus.transfer.PrivateTlsPeer;
import com.sharewithus.transfer.PeerTrustStore;
import com.sharewithus.transfer.PeerLookupGateway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.io.IOException;
import java.security.GeneralSecurityException;
import javax.net.ssl.TrustManager;

/**
 * Member 4 Spring wiring for the direct P2P private transfer stack.
 *
 * All beans are {@link Lazy}: nothing in this configuration is instantiated —
 * and therefore no PKCS12 keystore is generated/loaded and no TCP 5001 socket
 * is bound — merely because the application context starts. The chain
 * {@code PrivateChatService -> PrivateTlsPeer -> SSLContext -> keystore} is
 * only built when the authenticated {@code NetworkLifecycleListener} requests
 * {@link PrivateChatService}; the TLS listener is not bound before login.
 *
 * {@code PrivateChatService.stop()} is registered as the bean destroy method so
 * application shutdown closes the TLS listener, active sockets, and reader
 * threads.
 *
 * The room-member entry point uses Member 2's {@code PeerLookupGateway};
 * room-less Direct Chats use LAN {@link PresenceService} when available.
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
        TrustManager[] trustManagers = {new ProvisionalSelfSignedTrustManager()};
        return new PrivateTlsPeer(appProperties, privateFrameCodec,
                keyStoreManager.createSslContext(trustManagers));
    }

    @Bean
    @Lazy
    public PeerTrustStore peerTrustStore(AppProperties appProperties) throws IOException {
        return new PeerTrustStore(java.nio.file.Path.of(
                appProperties.getSecurity().getPeerTrustPath()));
    }

    @Bean(destroyMethod = "stop")
    @Lazy
    public PrivateChatService privateChatService(PrivateTlsPeer privateTlsPeer,
                                                 AppProperties appProperties,
                                                 PeerTrustStore peerTrustStore,
                                                 PeerLookupGateway peerLookupGateway,
                                                 ObjectProvider<PresenceService> presenceService) {
        return new PrivateChatService(
                privateTlsPeer, appProperties, peerTrustStore, peerLookupGateway,
                presenceService.getIfAvailable());
    }
}
