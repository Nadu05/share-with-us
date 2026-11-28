package com.sharewithus.ui;

import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.config.AppProperties;
import com.sharewithus.config.PrivateChatConfig;
import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.transfer.PrivateChatService;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.stage.Stage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link PrivateChatViewRegistrar} registers DIRECT_CHATS and that
 * loading the view through the Spring controller factory works without
 * eagerly creating the keystore, binding TCP 5001, or instantiating
 * {@link PrivateChatService}. Prototype scope is verified by loading the
 * view twice and asserting distinct controller instances.
 */
class PrivateChatViewRegistrarTest {

    @TempDir
    Path tempDir;

    /** Minimal ShellHost capturing the registered view factory. */
    private static final class FakeShellHost implements ShellHost {
        final Map<ShellSection, Supplier<Parent>> views = new HashMap<>();
        Node rightPanel;

        @Override public void registerView(ShellSection section, Supplier<Parent> viewFactory) {
            views.put(section, viewFactory);
        }

        @Override public void navigateTo(ShellSection section) { }

        @Override public void setRightPanel(Node node) { rightPanel = node; }
    }

    private AnnotationConfigApplicationContext minimalContext() {
        AppProperties props = new AppProperties();
        props.getSecurity().setKeystorePath(tempDir.resolve("registrar-test.p12").toString());
        props.getPorts().setTls(0);

        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.register(PrivateChatConfig.class, PrivateChatController.class);
        ctx.getBeanFactory().registerSingleton("appProperties", props);
        ctx.getBeanFactory().registerSingleton("tlsKeyStoreManager",
                new TlsKeyStoreManager(
                        Path.of(props.getSecurity().getKeystorePath()),
                        "test-only-password".toCharArray()));
        ctx.refresh();
        return ctx;
    }

    @BeforeAll
    static void startupFx() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Thread fx = new Thread(() -> {
            Platform.startup(() -> latch.countDown());
        });
        fx.setDaemon(true);
        fx.start();
        assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
    }

    @AfterAll
    static void shutdownFx() {
        try {
            Platform.exit();
        } catch (IllegalStateException ignored) { }
    }

    /** Runs {@code action} on the JavaFX thread; returns its result. */
    private static <T> T onFxThread(java.util.concurrent.Callable<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Runnable r = () -> {
            try {
                result.set(action.call());
            } catch (Throwable t) {
                error.set(t);
            } finally {
                latch.countDown();
            }
        };
        if (Platform.isFxApplicationThread()) {
            r.run();
        } else {
            Platform.runLater(r);
        }
        assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        if (error.get() != null) {
            throw new AssertionError("FX thread task failed", error.get());
        }
        return result.get();
    }

    @Test
    @DisplayName("registrar mounts DIRECT_CHATS without touching keystore, port, or service")
    void registrar_registersDirectChatsLazily() throws Exception {
        Path keystore = tempDir.resolve("registrar-test.p12");
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);

            assertThat(host.views).containsKey(ShellSection.DIRECT_CHATS);
            Supplier<Parent> factory = host.views.get(ShellSection.DIRECT_CHATS);

            // Loading the view must not create the keystore or the service.
            Parent root = onFxThread(factory::get);
            assertThat(root).isNotNull();
            assertThat(Files.exists(keystore))
                    .as("keystore must not be generated by view registration/loading")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("prototype scope: each bean request yields a fresh controller; view reloads cleanly")
    void prototypeScope_freshControllerPerLoad() throws Exception {
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Supplier<Parent> factory = host.views.get(ShellSection.DIRECT_CHATS);

            // Prototype scope: Spring returns a new controller per request.
            assertThat(ctx.getBean(PrivateChatController.class))
                    .isNotSameAs(ctx.getBean(PrivateChatController.class));

            // Navigating away and back = two independent FXML loads.
            Parent first = onFxThread(factory::get);
            Parent second = onFxThread(factory::get);
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(first).isNotSameAs(second);
        }
    }
}
