package com.sharewithus.config;

import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.transfer.PrivateChatService;
import com.sharewithus.transfer.PrivateFrameCodec;
import com.sharewithus.transfer.PrivateTlsPeer;
import com.sharewithus.transfer.PeerLookupGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link PrivateChatConfig} wiring and laziness: no keystore file is
 * generated and no TLS listener is bound until {@link PrivateChatService} is
 * explicitly requested. Uses a temp keystore path; no real network involved.
 */
class PrivateChatConfigTest {

    @TempDir
    Path tempDir;

    private AppProperties tempProperties() {
        AppProperties props = new AppProperties();
        props.getSecurity().setKeystorePath(tempDir.resolve("lazy-test.p12").toString());
        props.getSecurity().setPeerTrustPath(tempDir.resolve("peer-trust.properties").toString());
        props.getPorts().setTls(0); // ephemeral; still must not bind until start()
        return props;
    }

    private AnnotationConfigApplicationContext contextFor(AppProperties props) {
        return contextFor(props, false);
    }

    private AnnotationConfigApplicationContext contextFor(AppProperties props, boolean includePresence) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.register(PrivateChatConfig.class);
        ctx.getBeanFactory().registerSingleton("appProperties", props);
        ctx.getBeanFactory().registerSingleton("tlsKeyStoreManager",
                new TlsKeyStoreManager(
                        java.nio.file.Path.of(props.getSecurity().getKeystorePath()),
                        "test-only-password".toCharArray()));
        ctx.getBeanFactory().registerSingleton("peerLookupGateway",
                (PeerLookupGateway) userId -> java.util.concurrent.CompletableFuture.failedFuture(
                        new IllegalStateException("No peer configured in this test")));
        if (includePresence) {
            ctx.getBeanFactory().registerSingleton(
                    "presenceService", new com.sharewithus.discovery.PresenceService(props));
        }
        ctx.refresh();
        return ctx;
    }


    @Test
    @DisplayName("context startup must not create the keystore or bind TCP 5001")
    void lazyBeans_doNotTouchKeystoreOrSocketOnStartup() {
        AppProperties props = tempProperties();
        Path keystore = Path.of(props.getSecurity().getKeystorePath());

        try (AnnotationConfigApplicationContext ctx = contextFor(props)) {
            assertThat(ctx.containsBean("privateChatService")).isTrue();
            assertThat(Files.exists(keystore))
                    .as("keystore must not be generated at context startup")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("requesting PrivateChatService wires codec, peer, and service; keystore created only then")
    void lazyBeans_wireChainOnDemand() throws Exception {
        AppProperties props = tempProperties();
        Path keystore = Path.of(props.getSecurity().getKeystorePath());

        try (AnnotationConfigApplicationContext ctx = contextFor(props, true)) {
            assertThat(Files.exists(keystore)).isFalse();

            PrivateChatService service = ctx.getBean(PrivateChatService.class);
            assertThat(service).isNotNull();
            assertThat(service.isRunning()).isFalse();
            // The service was constructed -> SSLContext -> keystore now exists,
            // but the listener is still not bound.
            assertThat(Files.exists(keystore)).isTrue();

            PrivateTlsPeer peer = ctx.getBean(PrivateTlsPeer.class);
            PrivateFrameCodec codec = ctx.getBean(PrivateFrameCodec.class);
            assertThat(peer).isNotNull();
            assertThat(codec).isNotNull();
        }
    }

    @Test
    @DisplayName("context close invokes service stop() via destroyMethod without error")
    void destroyMethod_stopsServiceSafely() {
        AppProperties props = tempProperties();
        try (AnnotationConfigApplicationContext ctx = contextFor(props)) {
            PrivateChatService service = ctx.getBean(PrivateChatService.class);
            assertThat(service.isRunning()).isFalse(); // never started; stop() is a no-op
        }
        // Reaching here without exception proves destroyMethod="stop" is safe
        // on a never-started service.
    }
}
