package com.sharewithus.ui;

import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.config.AppProperties;
import com.sharewithus.control.Room;
import com.sharewithus.control.RoomMember;
import com.sharewithus.control.RoomService;
import com.sharewithus.config.PrivateChatConfig;
import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.saved.SaveOutcome;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.PrivateChatService;
import com.sharewithus.transfer.PeerEndpoint;
import com.sharewithus.transfer.PeerLookupGateway;
import javafx.scene.control.Label;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.ConnectException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
        private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
        StubPresenceService(AppProperties props) { super(props); }
        void setStatus(com.sharewithus.discovery.model.PeerStatus s) {
            status = s;
            listeners.forEach(Runnable::run);
        }
        int listenerCount() { return listeners.size(); }
        @Override public void addPresenceListener(Runnable listener) {
            super.addPresenceListener(listener);
            if (listener != null) {
                listeners.addIfAbsent(listener);
            }
        }
        @Override public void removePresenceListener(Runnable listener) {
            super.removePresenceListener(listener);
            listeners.remove(listener);
        }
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
        return minimalContext(null);
    }

    private AnnotationConfigApplicationContext minimalContext(PeerLookupGateway lookupGateway) {
        return minimalContext(lookupGateway, null);
    }

    private AnnotationConfigApplicationContext minimalContext(
            PeerLookupGateway lookupGateway,
            SavedItemService savedItemService) {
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
        if (lookupGateway != null) {
            ctx.getBeanFactory().registerSingleton("peerLookupGateway", lookupGateway);
        }
        if (savedItemService != null) {
            ctx.getBeanFactory().registerSingleton("savedItemService", savedItemService);
        }
        ctx.refresh();
        return ctx;
    }

    private PrivateChatController loadPrivateChatController(AnnotationConfigApplicationContext ctx)
            throws Exception {
        AtomicReference<Object> controllerRef = new AtomicReference<>();
        onFxThread(() -> {
            try {
                javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                        getClass().getResource("/fxml/PrivateChatView.fxml"));
                loader.setControllerFactory(ctx::getBean);
                loader.load();
                controllerRef.set(loader.getController());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            return null;
        });
        return (PrivateChatController) controllerRef.get();
    }

    private static void invokeConnect(PrivateChatController controller) throws Exception {
        onFxThread(() -> {
            java.lang.reflect.Method method = PrivateChatController.class.getDeclaredMethod("handleConnect");
            method.setAccessible(true);
            method.invoke(controller);
            return null;
        });
    }

    private static Label controllerLabel(PrivateChatController controller, String fieldName) throws Exception {
        return controllerField(controller, fieldName, Label.class);
    }

    private static <T> T controllerField(PrivateChatController controller, String fieldName, Class<T> type)
            throws Exception {
        java.lang.reflect.Field field = PrivateChatController.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return type.cast(field.get(controller));
    }

    private static void setControllerService(PrivateChatController controller, PrivateChatService service)
            throws Exception {
        java.lang.reflect.Field field = PrivateChatController.class.getDeclaredField("service");
        field.setAccessible(true);
        field.set(controller, service);
    }

    private static CountDownLatch awaitLabelText(Label label, String expectedText) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        onFxThread(() -> {
            label.textProperty().addListener((observable, oldText, newText) -> {
                if (newText != null && newText.contains(expectedText)) {
                    latch.countDown();
                }
            });
            if (label.getText() != null && label.getText().contains(expectedText)) {
                latch.countDown();
            }
            return null;
        });
        return latch;
    }

        @BeforeAll
    static void startupFx() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Thread fx = new Thread(() -> {
            try {
                Platform.startup(() -> latch.countDown());
            } catch (IllegalStateException alreadyInitialized) {
                // Another test class (e.g. Member3UiComponentsTest) already
                // started the toolkit in this fork — that is a success state.
                latch.countDown();
            }
        });
        fx.setDaemon(true);
        fx.start();
        assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
    }

    // No Platform.exit(): the JavaFX toolkit is JVM-global and may be shared
    // with other test classes (e.g. Member3UiComponentsTest). Exiting it here
    // would break them if this class runs first. The Surefire fork terminates
    // the JVM after tests complete.gin/dev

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
    @DisplayName("Direct Chats final UI omits development controls and hidden file placeholder")
    void directChats_refinedLayoutHasNoDevelopmentControls() throws Exception {
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Supplier<Parent> factory = host.views.get(ShellSection.DIRECT_CHATS);

            Parent root = onFxThread(factory::get);
            assertThat(root.lookup("#startListenerButton")).isNull();
            assertThat(root.lookup("#stopListenerButton")).isNull();
            assertThat(root.lookup("#hostField")).isNull();
            assertThat(root.lookup("#portField")).isNull();
            assertThat(root.lookup("#connectButton")).isNull();
            assertThat(root.getStylesheets())
                    .anyMatch(stylesheet -> stylesheet.endsWith("/styles/private-chat.css"));
            assertThat(root.lookup(".private-chat-feed")).isNotNull();
            assertThat(root.lookup(".private-chat-input")).isNotNull();

            Node fileCard = root.lookup("#selectedFileCard");
            assertThat(fileCard).isNotNull();
            assertThat(fileCard.isManaged()).isFalse();
            assertThat(fileCard.isVisible()).isFalse();

            Node badge = root.lookup("#securityBadgeLabel");
            assertThat(badge).isInstanceOf(javafx.scene.control.Label.class);
            assertThat(((javafx.scene.control.Label) badge).getText())
                    .isEqualTo("Security Pending • Identity Unverified");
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
            AtomicReference<Parent> rootRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    rootRef.set(loader.load());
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
            java.lang.reflect.Field endpointField =
                    PrivateChatController.class.getDeclaredField("peerEndpointLabel");
            endpointField.setAccessible(true);
            javafx.scene.control.Label endpointLabel =
                    (javafx.scene.control.Label) endpointField.get(controller);
            java.util.concurrent.atomic.AtomicBoolean uiUpdatesOnFxThread =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            presenceLabel.textProperty().addListener((observable, oldText, newText) ->
                    uiUpdatesOnFxThread.compareAndSet(true, Platform.isFxApplicationThread()));

            // No recipient yet — honest placeholder, never a fabricated endpoint.
            onFxThread(() -> { controller.setRecipient(null, null); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: none selected");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: unavailable")
                    .doesNotContain("IP:5001");

            // Online peer: presence reflects discovery only.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> { controller.setRecipient("peer-1", "Alice"); return null; });
            assertThat(presenceLabel.getText()).contains("online");
            assertThat(presenceLabel.getText()).contains("not a verified connection");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: 192.168.1.10:5001");
            assertThat(presenceStub.listenerCount()).isEqualTo(1);

            PrivateChatService service = mock(PrivateChatService.class);
            java.lang.reflect.Method installListener =
                    PrivateChatController.class.getDeclaredMethod(
                            "installServiceListener", PrivateChatService.class);
            installListener.setAccessible(true);
            onFxThread(() -> {
                installListener.invoke(controller, service);
                return null;
            });
            ArgumentCaptor<PrivateChatService.StatusListener> listenerCaptor =
                    ArgumentCaptor.forClass(PrivateChatService.StatusListener.class);
            verify(service).setStatusListener(listenerCaptor.capture());
            javax.net.ssl.SSLSocket socket = mock(javax.net.ssl.SSLSocket.class);
            when(socket.getInetAddress()).thenReturn(
                    java.net.InetAddress.getByName("203.0.113.8"));
            when(socket.getPort()).thenReturn(5001);
            onFxThread(() -> {
                listenerCaptor.getValue().onConnectionOpened(socket);
                return null;
            });
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: 192.168.1.10:5001");

            // Listener notifications arrive from the discovery thread and update controls on FX.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, false, 2L));
            onFxThread(() -> null);
            assertThat(presenceLabel.getText()).isEqualTo("Presence: offline");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: unavailable");

            // An online flag cannot expose an invalid endpoint.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "not-an-ip", 5000, 70000, 8080, true, 3L));
            onFxThread(() -> null);
            assertThat(presenceLabel.getText()).contains("online");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: unavailable");

            // No current presence data and changing recipients both clear prior endpoint data.
            presenceStub.setStatus(null);
            onFxThread(() -> null);
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unavailable");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: unavailable");
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 4L));
            onFxThread(() -> null);
            onFxThread(() -> { controller.setRecipient("peer-2", "Bob"); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unavailable");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: unavailable");
            assertThat(uiUpdatesOnFxThread).isTrue();

            // Detaching the view removes its listener without stopping the shared service.
            onFxThread(() -> {
                javafx.scene.Scene scene = new javafx.scene.Scene(rootRef.get());
                scene.setRoot(new javafx.scene.Group());
                return null;
            });
            assertThat(presenceStub.listenerCount()).isZero();
        }
    }

    @Test
    @DisplayName("verified private-file callback saves a user-scoped SavedItem off the FX thread")
    void receivedPrivateFile_savesToSavedArea() throws Exception {
        AtomicReference<String> savedUserId = new AtomicReference<>();
        AtomicReference<String> sourceItemId = new AtomicReference<>();
        AtomicReference<Path> sourcePath = new AtomicReference<>();
        AtomicReference<String> originalName = new AtomicReference<>();
        AtomicReference<String> savedHash = new AtomicReference<>();
        AtomicReference<String> sourceContext = new AtomicReference<>();
        AtomicReference<String> senderName = new AtomicReference<>();
        AtomicReference<Instant> originalTimestamp = new AtomicReference<>();
        SavedItemService savedItemService = new SavedItemService(null, null) {
            @Override
            public SaveOutcome saveFile(String userId, String sourceId, Path filePath,
                                        String fileName, String contentType, String sha256Hash,
                                        String context, String sender, Instant timestamp) {
                savedUserId.set(userId);
                sourceItemId.set(sourceId);
                sourcePath.set(filePath);
                originalName.set(fileName);
                savedHash.set(sha256Hash);
                sourceContext.set(context);
                senderName.set(sender);
                originalTimestamp.set(timestamp);
                return new SaveOutcome(null, false);
            }
        };
        Path publishedPath = tempDir.resolve("received-private.txt");
        Files.writeString(publishedPath, "verified payload");
        String transferId = "local-transfer-id";
        String sha256 = "a".repeat(64);
        try (AnnotationConfigApplicationContext ctx = minimalContext(null, savedItemService)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            PrivateChatService service = mock(PrivateChatService.class);
            setControllerService(controller, service);
            java.lang.reflect.Method install = PrivateChatController.class
                    .getDeclaredMethod("installServiceListener", PrivateChatService.class);
            install.setAccessible(true);
            install.invoke(controller, service);

            ArgumentCaptor<PrivateChatService.StatusListener> listenerCaptor =
                    ArgumentCaptor.forClass(PrivateChatService.StatusListener.class);
            verify(service).setStatusListener(listenerCaptor.capture());
            CountDownLatch statusUpdated = awaitLabelText(
                    controllerLabel(controller, "connectionStatusLabel"), "saved to the Saved Area");

            Thread worker = new Thread(() -> listenerCaptor.getValue()
                    .onPrivateFileReceived(null, new PrivateChatService.ReceivedFileSummary(
                            publishedPath, "received-private.txt", sha256, transferId)));
            worker.start();
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(savedUserId.get()).isEqualTo("user-1");
            assertThat(sourceItemId.get()).isEqualTo(transferId);
            assertThat(sourcePath.get()).isEqualTo(publishedPath);
            assertThat(originalName.get()).isEqualTo("received-private.txt");
            assertThat(savedHash.get()).isEqualTo(sha256);
            assertThat(sourceContext.get()).isEqualTo("Private Chat");
            assertThat(senderName.get()).isEqualTo("Unverified peer");
            assertThat(originalTimestamp.get()).isNotNull();
            assertThat(controllerLabel(controller, "connectionStatusLabel").getText())
                    .contains("Private file saved to the Saved Area");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("peer lookup uses the selected user ID off FX and only displays a current endpoint")
    void peerLookup_successUsesGatewayOffFxThread() throws Exception {
        AtomicReference<String> requestedUserId = new AtomicReference<>();
        AtomicBoolean lookupRanOnFxThread = new AtomicBoolean(true);
        CountDownLatch lookupCalled = new CountDownLatch(1);
        PeerLookupGateway gateway = userId -> {
            requestedUserId.set(userId);
            lookupRanOnFxThread.set(Platform.isFxApplicationThread());
            lookupCalled.countDown();
            return CompletableFuture.completedFuture(new PeerEndpoint("10.20.30.40", 5001));
        };

        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "recipient-42", "Alice", "10.20.30.40", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> { controller.setRecipient("recipient-42", "Alice"); return null; });

            invokeConnect(controller);

            assertThat(lookupCalled.await(5, TimeUnit.SECONDS)).isTrue();
            CountDownLatch endpointStatus = awaitLabelText(
                    controllerLabel(controller, "connectionStatusLabel"), "sends perform a fresh lookup");
            assertThat(endpointStatus.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);

            assertThat(requestedUserId.get()).isEqualTo("recipient-42");
            assertThat(lookupRanOnFxThread).isFalse();
            assertThat(controllerLabel(controller, "peerEndpointLabel").getText())
                    .isEqualTo("Endpoint: 10.20.30.40:5001");
            javafx.scene.control.Button sendButton =
                    (javafx.scene.control.Button) controllerField(
                            controller, "privateChatRoot", Parent.class).lookup("#sendP2PButton");
            assertThat(sendButton.isDisabled()).isTrue();
            controller.dispose();
        }
    }

    @Test
    @DisplayName("peer lookup errors and malformed endpoints clear stale endpoint display")
    void peerLookup_failuresClearEndpointAndReportState() throws Exception {
        assertLookupFailure(
                CompletableFuture.failedFuture(new IllegalStateException("Target peer not found in room")),
                "Target peer not found in room");
        assertLookupFailure(
                CompletableFuture.failedFuture(new TimeoutException("lookup timed out")),
                "timed out");
        assertLookupFailure(
                CompletableFuture.failedFuture(new ConnectException("Connection refused")),
                "control server unavailable");
        assertLookupFailure(
                CompletableFuture.completedFuture(new PeerEndpoint("not-an-ip", 5001)),
                "invalid endpoint");
        assertLookupFailure(
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.10", 0)),
                "invalid endpoint");
    }

    @Test
    @DisplayName("a successful lookup is rejected when current presence says the recipient is offline")
    void peerLookup_offlinePresencePreventsUsingStaleEndpoint() throws Exception {
        PeerLookupGateway gateway = userId ->
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.10", 5001));
        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-target", "Alice", "192.168.1.10", 5000, 5001, 8080, false, 1L));
            onFxThread(() -> { controller.setRecipient("peer-target", "Alice"); return null; });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated = awaitLabelText(statusLabel, "Recipient is offline");

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(controllerLabel(controller, "peerEndpointLabel").getText())
                    .isEqualTo("Endpoint: unavailable");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("a cached lookup endpoint is rejected when it does not match live presence")
    void peerLookup_cachedEndpointCannotProveCurrentAvailability() throws Exception {
        PeerLookupGateway gateway = userId ->
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.9", 5001));
        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-target", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> { controller.setRecipient("peer-target", "Alice"); return null; });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated =
                    awaitLabelText(statusLabel, "does not match current peer presence");

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(controllerLabel(controller, "peerEndpointLabel").getText())
                    .isEqualTo("Endpoint: unavailable");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("a lookup result without current presence is not used to connect")
    void peerLookup_requiresCurrentPresenceForAvailability() throws Exception {
        PeerLookupGateway gateway = userId ->
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.10", 5001));
        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            onFxThread(() -> { controller.setRecipient("peer-target", "Alice"); return null; });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated =
                    awaitLabelText(statusLabel, "Current peer presence unavailable");

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(controllerLabel(controller, "peerEndpointLabel").getText())
                    .isEqualTo("Endpoint: unavailable");
            controller.dispose();
        }
    }

    private void assertLookupFailure(CompletableFuture<PeerEndpoint> result, String expectedStatus)
            throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext(userId -> result)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-target", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> { controller.setRecipient("peer-target", "Alice"); return null; });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated = awaitLabelText(statusLabel, expectedStatus);

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(statusLabel.getText()).contains(expectedStatus);
            assertThat(controllerLabel(controller, "peerEndpointLabel").getText())
                    .isEqualTo("Endpoint: unavailable");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("a delayed lookup cannot overwrite a newly selected recipient")
    void peerLookup_staleResponseIsDiscardedAfterRecipientChange() throws Exception {
        CompletableFuture<PeerEndpoint> pendingLookup = new CompletableFuture<>();
        CountDownLatch lookupCalled = new CountDownLatch(1);
        PeerLookupGateway gateway = userId -> {
            lookupCalled.countDown();
            return pendingLookup;
        };

        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            onFxThread(() -> { controller.setRecipient("peer-old", "Old peer"); return null; });
            invokeConnect(controller);
            assertThat(lookupCalled.await(5, TimeUnit.SECONDS)).isTrue();

            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-new", "New peer", "192.168.1.22", 5000, 5001, 8080, true, 2L));
            onFxThread(() -> { controller.setRecipient("peer-new", "New peer"); return null; });
            pendingLookup.complete(new PeerEndpoint("10.20.30.40", 5001));
            onFxThread(() -> null);

            assertThat(controllerLabel(controller, "peerEndpointLabel").getText())
                    .isEqualTo("Endpoint: 192.168.1.22:5001");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("unavailable PresenceService shows honest unavailable state and clears endpoint")
    void setRecipient_presenceServiceUnavailable() throws Exception {
        FakeShellHost host = new FakeShellHost();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            // Remove the presence bean so ObjectProvider yields nothing.
            ((org.springframework.beans.factory.support.DefaultListableBeanFactory)
                    ctx.getBeanFactory()).destroySingleton("presenceService");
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
            java.lang.reflect.Field endpointField =
                    PrivateChatController.class.getDeclaredField("peerEndpointLabel");
            endpointField.setAccessible(true);
            javafx.scene.control.Label endpointLabel =
                    (javafx.scene.control.Label) endpointField.get(controller);

            onFxThread(() -> { controller.setRecipient("peer-1", "Alice"); return null; });
            onFxThread(() -> { controller.refreshPresenceForTest(); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unavailable");
            assertThat(endpointLabel.getText()).isEqualTo("Endpoint: unavailable");

            controller.dispose();
        }
    }

    @Test
    @DisplayName("TLS badge tracks only genuine TLS lifecycle, never transfer/status text")
    void tlsBadge_stateDecoupledFromStatusText() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            // Load the FXML exactly once; take root, controller, badge and
            // send button all from that same instance.
            AtomicReference<javafx.scene.Parent> rootRef = new AtomicReference<>();
            AtomicReference<Object> ctrlRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    rootRef.set(loader.load());
                    ctrlRef.set(loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });
            Parent root = rootRef.get();
            PrivateChatController c = (PrivateChatController) ctrlRef.get();
            Node badge = root.lookup("#securityBadgeLabel");
            assertThat(badge).isInstanceOf(javafx.scene.control.Label.class);
            javafx.scene.control.Label liveBadge = (javafx.scene.control.Label) badge;
            Node sendBtn = root.lookup("#sendP2PButton");
            assertThat(sendBtn).isInstanceOf(javafx.scene.control.Button.class);
            javafx.scene.control.Button sendButton = (javafx.scene.control.Button) sendBtn;

            try {
                // Initial state.
                assertThat(liveBadge.getText()).isEqualTo("Security Pending • Identity Unverified");

                // TLS open -> badge reflects channel only.
                onFxThread(() -> { c.setTlsStatus("open"); return null; });
                assertThat(liveBadge.getText()).isEqualTo("TLS Channel Open • Verifying Peer");

                // Transfer/status text must NOT alter the badge.
                onFxThread(() -> {
                    c.setConnectionStatusPublic("Transfer ACK received: OK");
                    c.setConnectionStatusPublic("Incoming transfer: type=FILE");
                    c.setConnectionStatusPublic("Transfer finished — 100 bytes");
                    c.setConnectionStatusPublic("Protocol error");
                    return null;
                });
                assertThat(liveBadge.getText()).isEqualTo("TLS Channel Open • Verifying Peer");

                // Ambiguous "not open" must not produce an open badge.
                onFxThread(() -> { c.setTlsStatus("closed"); return null; });
                assertThat(liveBadge.getText()).isEqualTo("Direct P2P • Disconnected");
                onFxThread(() -> { c.setTlsStatus("not open"); return null; });
                assertThat(liveBadge.getText()).isEqualTo("Security Pending • Identity Unverified");

                // Send stays disabled throughout.
                assertThat(sendButton.isDisabled()).isTrue();
            } finally {
                c.dispose();
            }
        }
    }

    @Test
    @DisplayName("failed connection attempt does not downgrade an open TLS badge")
    void connectAttemptFailed_preservesOpenBadge() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            AtomicReference<javafx.scene.Parent> rootRef = new AtomicReference<>();
            AtomicReference<Object> ctrlRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    rootRef.set(loader.load());
                    ctrlRef.set(loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });
            PrivateChatController c = (PrivateChatController) ctrlRef.get();
            javafx.scene.control.Label liveBadge = (javafx.scene.control.Label)
                    rootRef.get().lookup("#securityBadgeLabel");

            try {
                // Channel genuinely open, then a NEW attempt fails: badge stays open.
                onFxThread(() -> {
                    c.tlsChannelOpen = true;
                    c.setTlsStatus("open");
                    c.onConnectAttemptFailed();
                    return null;
                });
                assertThat(liveBadge.getText()).isEqualTo("TLS Channel Open • Verifying Peer");

                // No channel open, attempt fails: badge honestly drops.
                onFxThread(() -> {
                    c.tlsChannelOpen = false;
                    c.setTlsStatus("open");
                    c.onConnectAttemptFailed();
                    return null;
                });
                assertThat(liveBadge.getText()).isEqualTo("Direct P2P • Disconnected");
            } finally {
                c.dispose();
            }
        }
    }

    @Test
    @DisplayName("file selection replaces, validates, and clears the displayed item")
    void selectedFile_displayAndValidation() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            AtomicReference<javafx.scene.Parent> rootRef = new AtomicReference<>();
            AtomicReference<Object> ctrlRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    rootRef.set(loader.load());
                    ctrlRef.set(loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });
            PrivateChatController c = (PrivateChatController) ctrlRef.get();
            Node card = rootRef.get().lookup("#selectedFileCard");
            Node removeBtn = rootRef.get().lookup("#removeSelectedFileButton");
            Label fileName = (Label) rootRef.get().lookup("#selectedFileLabel");
            Label fileStatus = (Label) rootRef.get().lookup("#selectedFileStatusLabel");
            assertThat(card).isNotNull();
            assertThat(removeBtn).isInstanceOf(javafx.scene.control.Button.class);
            assertThat(card.isVisible()).isFalse();

            Path emptyFile = Files.createFile(tempDir.resolve("empty.txt"));
            Path replacementFile = tempDir.resolve("replacement.txt");
            Files.writeString(replacementFile, "demo");
            Path tooLargeFile = tempDir.resolve("too-large.bin");
            try (java.io.RandomAccessFile largeFile =
                         new java.io.RandomAccessFile(tooLargeFile.toFile(), "rw")) {
                largeFile.setLength(25L * 1024 * 1024 + 1);
            }
            Path directory = Files.createDirectory(tempDir.resolve("not-a-file"));

            onFxThread(() -> {
                assertThat(c.selectFileForDisplay(emptyFile.toFile())).isNull();
                assertThat(fileName.getText()).isEqualTo("empty.txt");
                assertThat(fileStatus.getText()).contains("0 B", "Selected only");
                assertThat(card.isVisible()).isTrue();

                assertThat(c.selectFileForDisplay(replacementFile.toFile())).isNull();
                assertThat(fileName.getText()).isEqualTo("replacement.txt");
                assertThat(fileStatus.getText()).contains("4 B");

                c.setRecipient("peer-2", "Bob");
                assertThat(card.isVisible()).isFalse();
                c.setRecipient("peer-1", "Alice");

                assertThat(c.selectFileForDisplay(directory.toFile()))
                        .contains("not a readable file");
                assertThat(fileName.getText()).isEmpty();
                assertThat(fileStatus.getText()).contains("not a readable file");
                assertThat(card.isVisible()).isTrue();

                assertThat(c.selectFileForDisplay(tooLargeFile.toFile()))
                        .contains("exceeds the 25 MiB");
                assertThat(fileName.getText()).isEmpty();
                assertThat(fileStatus.getText()).contains("25 MiB");

                ((javafx.scene.control.Button) removeBtn).fire();
                assertThat(fileStatus.getText()).isEmpty();
                return null;
            });
            assertThat(card.isVisible()).isFalse();
            c.dispose();
        }
    }

    @Test
    @DisplayName("Member List Private DM button stages recipient and opens Direct Chats")
    void memberListPrivateDmButton_stagesRecipientAndNavigatesToDirectChats() throws Exception {
        ShellHost shellHost = mock(ShellHost.class);
        PrivateChatRecipientSelection selection = new PrivateChatRecipientSelection();
        JoinRequestsController controller = new JoinRequestsController(
                mock(RoomService.class), null, null, selection, shellHost);
        Room room = new Room(
                "room-1", "Test Room", "ABC123", "host-id", "Host",
                "127.0.0.1", 5000, 20, Instant.now());
        RoomMember recipient = new RoomMember(
                "member-1", "room-1", "peer-9", "Carol",
                "127.0.0.1", 5001, Instant.now());

        java.lang.reflect.Method buildMemberRow = JoinRequestsController.class.getDeclaredMethod(
                "buildMemberRow", Room.class, RoomMember.class, String.class, boolean.class);
        buildMemberRow.setAccessible(true);
        VBox row = onFxThread(() -> (VBox) buildMemberRow.invoke(
                controller, room, recipient, "local-user", false));
        Button privateDmButton = (Button) ((HBox) row.getChildren().get(1)).getChildren().get(0);

        onFxThread(() -> {
            privateDmButton.fire();
            return null;
        });

        assertThat(selection.consume())
                .isEqualTo(new PrivateChatRecipientSelection.Selection("peer-9", "Carol"));
        verify(shellHost).navigateTo(ShellSection.DIRECT_CHATS);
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
