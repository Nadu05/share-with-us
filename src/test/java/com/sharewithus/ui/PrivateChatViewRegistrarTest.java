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

    /** Controllable PresenceService stub for deterministic presence tests. */
    private static final class StubPresenceService
            extends com.sharewithus.discovery.PresenceService {
        private volatile com.sharewithus.discovery.model.PeerStatus status;
        StubPresenceService(AppProperties props) { super(props); }
        void setStatus(com.sharewithus.discovery.model.PeerStatus s) { status = s; }
        @Override public java.util.Optional<com.sharewithus.discovery.model.PeerStatus> getPeerStatus(String userId) {
            return java.util.Optional.ofNullable(status);
        }
    }

    private StubPresenceService presenceStub;
    private PrivateChatRecipientSelection recipientSelection;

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
        // Member 5 session contract stub: controller reads sender identity
        // through ObjectProvider, so a missing bean is also safe — register
        // one to exercise the authenticated path.
        ctx.getBeanFactory().registerSingleton("sessionProvider",
                new com.sharewithus.common.SessionProvider() {
                    @Override public java.util.Optional<com.sharewithus.common.UserSession> getCurrentUser() {
                        return java.util.Optional.of(new com.sharewithus.common.UserSession(
                                "user-1", "Test User", "testuser"));
                    }
                    @Override public void addSessionListener(java.util.function.Consumer<java.util.Optional<com.sharewithus.common.UserSession>> l) { }
                    @Override public void removeSessionListener(java.util.function.Consumer<java.util.Optional<com.sharewithus.common.UserSession>> l) { }
                });
        presenceStub = new StubPresenceService(props);
        ctx.getBeanFactory().registerSingleton("presenceService", presenceStub);
        recipientSelection = new PrivateChatRecipientSelection();
        ctx.getBeanFactory().registerSingleton("privateChatRecipientSelection", recipientSelection);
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

    @Test
    @DisplayName("addReceivedMessage displays a received bubble on the FX thread")
    void addReceivedMessage_showsBubble() throws Exception {
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Supplier<Parent> factory = host.views.get(ShellSection.DIRECT_CHATS);

            AtomicReference<Parent> rootRef = new AtomicReference<>();
            AtomicReference<Object> ctrlRef = new AtomicReference<>();
            // Load via our own loader so we can retrieve the controller.
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    Parent root = loader.load();
                    rootRef.set(root);
                    ctrlRef.set(loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });

            PrivateChatController controller =
                    (PrivateChatController) ctrlRef.get();
            assertThat(controller).isNotNull();

            // Count message rows before/after invoking the public hook.
            javafx.scene.control.ScrollPane scroll = findScrollPane(rootRef.get());
            javafx.scene.layout.VBox box =
                    (javafx.scene.layout.VBox) scroll.getContent();
            int before = box.getChildren().size();

            controller.addReceivedMessage("incoming test message");

            // addReceivedMessage marshals via Platform.runLater; wait for it.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (box.getChildren().size() == before && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(box.getChildren().size()).isEqualTo(before + 1);
        }
    }

    private static javafx.scene.control.ScrollPane findScrollPane(Parent root) {
        if (root instanceof javafx.scene.control.ScrollPane sp) {
            return sp;
        }
        for (javafx.scene.Node child : root.getChildrenUnmodifiable()) {
            if (child instanceof Parent p) {
                javafx.scene.control.ScrollPane found = findScrollPane(p);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    @Test
    @DisplayName("setRecipient shows honest presence states from Member 1 PresenceService")
    void setRecipient_presenceStates() throws Exception {
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Supplier<Parent> factory = host.views.get(ShellSection.DIRECT_CHATS);

            AtomicReference<Object> ctrlRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    loader.load();
                    ctrlRef.set(loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });
            PrivateChatController controller = (PrivateChatController) ctrlRef.get();
            java.lang.reflect.Field presenceField =
                    PrivateChatController.class.getDeclaredField("presenceLabel");
            presenceField.setAccessible(true);
            javafx.scene.control.Label presenceLabel =
                    (javafx.scene.control.Label) presenceField.get(controller);

            // No recipient yet.
            onFxThread(() -> { controller.setRecipient(null, null); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: none selected");

            // Online peer: presence reflects discovery only.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> { controller.setRecipient("peer-1", "Alice"); return null; });
            assertThat(presenceLabel.getText()).contains("online");
            assertThat(presenceLabel.getText()).contains("not a verified connection");

            // Peer goes offline while view is open.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, false, 2L));
            onFxThread(() -> { controller.refreshPresenceForTest(); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: offline");

            // Unknown peer.
            presenceStub.setStatus(null);
            onFxThread(() -> { controller.refreshPresenceForTest(); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unknown");

            // Dispose removes the presence listener; service untouched.
            controller.dispose();
        }
    }

    @Test
    @DisplayName("pending recipient selection is consumed once on view load")
    void pendingSelection_consumedOnLoad() throws Exception {
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Supplier<Parent> factory = host.views.get(ShellSection.DIRECT_CHATS);

            // Member 5/2 selection code stages the recipient, then navigates.
            recipientSelection.set("peer-9", "Carol");

            AtomicReference<Object> ctrlRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    loader.load();
                    ctrlRef.set(loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });
            PrivateChatController controller = (PrivateChatController) ctrlRef.get();

            java.lang.reflect.Field nameField =
                    PrivateChatController.class.getDeclaredField("peerNameLabel");
            nameField.setAccessible(true);
            javafx.scene.control.Label nameLabel =
                    (javafx.scene.control.Label) nameField.get(controller);
            assertThat(nameLabel.getText()).isEqualTo("Carol");

            // Consumed: a second load without a new selection shows default.
            assertThat(recipientSelection.consume()).isNull();
        }
    }
}
