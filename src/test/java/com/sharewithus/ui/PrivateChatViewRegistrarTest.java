package com.sharewithus.ui;

import com.sharewithus.auth.AuthService;
import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.config.AppProperties;
import com.sharewithus.control.Room;
import com.sharewithus.control.RoomMember;
import com.sharewithus.control.RoomService;
import com.sharewithus.config.PrivateChatConfig;
import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.PeerStatus;
import com.sharewithus.saved.SaveOutcome;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.PrivateChatService;
import com.sharewithus.transfer.PrivateMessageHistoryService;
import com.sharewithus.transfer.PeerEndpoint;
import com.sharewithus.transfer.PeerLookupGateway;
import javafx.scene.control.Label;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.ConnectException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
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
        private final Map<String, PeerStatus> statuses = new java.util.concurrent.ConcurrentHashMap<>();
        private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
        StubPresenceService(AppProperties props) { super(props); }
        void setStatus(com.sharewithus.discovery.model.PeerStatus s) {
            if (s == null) {
                statuses.clear();
            } else {
                statuses.put(s.userId(), s);
            }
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
            return java.util.Optional.ofNullable(statuses.get(userId));
        }
        @Override public java.util.List<PeerStatus> getOnlinePeers() {
            return statuses.values().stream().filter(PeerStatus::online).toList();
        }
    }

    private StubPresenceService presenceStub;
    private PrivateChatRecipientSelection recipientSelection;

    /** Minimal ShellHost capturing the registered view factory. */
    private static final class FakeShellHost implements ShellHost {
        final Map<ShellSection, Supplier<Parent>> views = new HashMap<>();

        @Override public void registerView(ShellSection section, Supplier<Parent> viewFactory) {
            views.put(section, viewFactory);
        }

        @Override public void navigateTo(ShellSection section) { }

        @Override public void setRightPanel(Node node) { }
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
        ctx.register(PrivateChatConfig.class,
                PrivateChatController.class,
                DirectChatsMemberSelectionController.class);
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
        ctx.getBeanFactory().registerSingleton(
                "discoveryService", new DiscoveryService(props, presenceStub));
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

    private Parent loadMainWindow(ShellViewRegistry shellViewRegistry) throws Exception {
        AuthService authService = mock(AuthService.class);
        when(authService.getCurrentUser()).thenReturn(Optional.empty());
        MainWindowController controller = new MainWindowController(
                authService,
                new AppProperties(),
                shellViewRegistry,
                mock(NetworkLifecycleManager.class),
                mock(SceneNavigator.class));
        AtomicReference<Parent> rootRef = new AtomicReference<>();
        onFxThread(() -> {
            try {
                javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                        getClass().getResource("/fxml/MainWindow.fxml"));
                loader.setControllerFactory(type -> controller);
                rootRef.set(loader.load());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            return null;
        });
        return rootRef.get();
    }

    private static Parent mountedSection(Parent mainWindow) {
        StackPane centerContentPane = (StackPane) mainWindow.lookup("#centerContentPane");
        return (Parent) centerContentPane.getChildren().get(0);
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

    private static void assertCanonicalDirectChatView(Parent root, String expectedRecipient) {
        assertThat(root.getStyleClass()).contains("private-chat-view");
        assertThat(root.getStylesheets())
                .anyMatch(stylesheet -> stylesheet.endsWith("/styles/private-chat.css"));
        assertThat(root.lookup("#peerNameLabel"))
                .isInstanceOf(Label.class);
        assertThat(((Label) root.lookup("#peerNameLabel")).getText()).isEqualTo(expectedRecipient);
        assertThat(root.lookup("#messageInput")).isNotNull();
        assertThat(root.lookup("#sendP2PButton")).isNotNull();
        assertThat(root.lookup("#attachFileButton")).isNotNull();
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
    @DisplayName("Direct Chats navbar opens the online member-selection screen")
    void directChatsNavbar_opensMemberSelectionScreen() throws Exception {
        ShellViewRegistry host = new ShellViewRegistry();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Parent mainWindow = loadMainWindow(host);
            host.setRightPanel(new VBox());
            Button directChatsNavButton = (Button) mainWindow.lookup("#directChatsNavButton");
            onFxThread(() -> {
                directChatsNavButton.fire();
                return null;
            });

            Parent root = mountedSection(mainWindow);
            assertThat(host.getActiveSection()).isEqualTo(ShellSection.DIRECT_CHATS);
            assertThat(host.getRightPanelNode()).isNull();
            assertThat(mainWindow.lookup("#rightPanelContainer").isVisible()).isFalse();
            String loadError = root.lookup(".text-muted") instanceof Label errorLabel
                    ? errorLabel.getText() : "no load error detail";
            assertThat(root.lookup("#directChatsSelectionRoot"))
                    .as("Direct Chats picker failed to load: %s", loadError)
                    .isNotNull();
            assertThat(root.lookup("#memberSearchField")).isNotNull();
            javafx.scene.control.ScrollPane membersScrollPane =
                    (javafx.scene.control.ScrollPane) root.lookup("#membersScrollPane");
            assertThat(membersScrollPane).isNotNull();
            assertThat(membersScrollPane.getContent())
                    .isInstanceOf(javafx.scene.layout.FlowPane.class);
            assertThat(membersScrollPane.isFitToWidth()).isTrue();
            assertThat(membersScrollPane.isFitToHeight()).isFalse();
            assertThat(root.lookup("#privateChatRoot")).isNull();
            assertThat(root.getStylesheets())
                    .anyMatch(stylesheet -> stylesheet.endsWith("/styles/direct-chats-selection.css"));
            assertThat(((Label) root.lookup("#emptyStateTitleLabel")).getText())
                    .isEqualTo("LAN discovery is not running");
            assertThat(((Label) root.lookup("#emptyStateSubtitleLabel")).getText())
                    .contains("UDP port bind error");
        }
    }

    @Test
    @DisplayName("online member search opens the canonical conversation and Back returns to selection")
    void memberSelection_searchOpenConversationAndBack() throws Exception {
        ShellViewRegistry host = new ShellViewRegistry();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            ctx.getBeanFactory().registerSingleton("shellHost", host);
            PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
            when(history.loadConversation("user-1", "peer-dave")).thenReturn(java.util.List.of());
            ctx.getBeanFactory().registerSingleton("privateMessageHistoryService", history);
            presenceStub.setStatus(new PeerStatus(
                    "peer-carol", "Carol", "192.168.1.20", 5000, 5001, 8080, true, 1L));
            presenceStub.setStatus(new PeerStatus(
                    "peer-dave", "Dave", "192.168.1.21", 5000, 5001, 8080, true, 1L));
            presenceStub.setStatus(new PeerStatus(
                    "peer-offline", "Offline User", "192.168.1.22", 5000, 5001, 8080, false, 1L));
            new PrivateChatViewRegistrar(host, ctx);
            Parent mainWindow = loadMainWindow(host);
            onFxThread(() -> {
                ((Button) mainWindow.lookup("#directChatsNavButton")).fire();
                return null;
            });

            Parent picker = mountedSection(mainWindow);
            String loadError = picker.lookup(".text-muted") instanceof Label errorLabel
                    ? errorLabel.getText() : "none";
            assertThat(picker.lookup("#directChatsSelectionRoot"))
                    .as("Expected Direct Chats picker; active section=%s, mounted view=%s, detail=%s",
                            host.getActiveSection(), picker.getClass().getName(), loadError)
                    .isNotNull();
            javafx.scene.control.ScrollPane membersScrollPane =
                    (javafx.scene.control.ScrollPane) picker.lookup("#membersScrollPane");
            javafx.scene.layout.FlowPane cards =
                    (javafx.scene.layout.FlowPane) membersScrollPane.getContent();
            assertThat(cards.getAlignment()).isEqualTo(javafx.geometry.Pos.TOP_LEFT);
            assertThat(cards.getHgap()).isEqualTo(24.0);
            assertThat(cards.getVgap()).isEqualTo(24.0);
            assertThat(cards.getChildren()).hasSize(2);
            // onlineCountLabel was removed from the picker UI; count display is optional.
            assertThat(picker.lookup("#onlineCountLabel")).isNull();

            presenceStub.setStatus(new PeerStatus(
                    "peer-dave", "Dave", "192.168.1.21", 5000, 5001, 8080, false, 2L));
            onFxThread(() -> null);
            assertThat(cards.getChildren()).hasSize(1);
            presenceStub.setStatus(new PeerStatus(
                    "peer-dave", "Dave", "192.168.1.21", 5000, 5001, 8080, true, 3L));
            onFxThread(() -> null);
            assertThat(cards.getChildren()).hasSize(2);

            javafx.scene.control.TextField search =
                    (javafx.scene.control.TextField) picker.lookup("#memberSearchField");
            onFxThread(() -> {
                search.setText("dav");
                return null;
            });
            assertThat(cards.getChildren()).hasSize(1);
            VBox daveEntry = (VBox) cards.getChildren().get(0);
            assertThat(daveEntry.getChildren().get(0)).isInstanceOf(StackPane.class);
            StackPane avatar = (StackPane) daveEntry.getChildren().get(0);
            assertThat(((javafx.scene.shape.Circle) avatar.getChildren().get(0)).getFill())
                    .isEqualTo(javafx.scene.paint.Color.web("#312E81"));
            javafx.scene.shape.SVGPath userIcon = (javafx.scene.shape.SVGPath) avatar.getChildren()
                    .stream()
                    .filter(javafx.scene.shape.SVGPath.class::isInstance)
                    .findFirst()
                    .orElseThrow();
            assertThat(userIcon.getFill())
                    .isEqualTo(javafx.scene.paint.Color.web("#C7D2FE"));
            assertThat(((Label) daveEntry.getChildren().get(1)).getText()).isEqualTo("Dave");
            Button directChatButton = (Button) daveEntry.getChildren().get(2);
            assertThat(directChatButton.getText()).isEqualTo("Start Chat");
            assertThat(directChatButton.getAccessibleText()).contains("Dave");
            assertThat(directChatButton.getStyleClass()).contains("direct-chat-action-button");
            onFxThread(() -> {
                directChatButton.fire();
                return null;
            });

            Parent conversation = mountedSection(mainWindow);
            assertCanonicalDirectChatView(conversation, "Dave");
            assertThat(conversation.lookup("#conversationPane").isVisible()).isTrue();
            assertThat(conversation.lookup("#peerEndpointLabel")).isNull();
            verify(history, timeout(2000)).loadConversation("user-1", "peer-dave");

            Button back = (Button) conversation.lookup("#backToMembersButton");
            assertThat(back.isVisible()).isTrue();
            onFxThread(() -> {
                back.fire();
                return null;
            });
            Parent returned = mountedSection(mainWindow);
            assertThat(returned.lookup("#directChatsSelectionRoot")).isNotNull();
            javafx.scene.control.ScrollPane returnedScroll =
                    (javafx.scene.control.ScrollPane) returned.lookup("#membersScrollPane");
            assertThat(((javafx.scene.layout.FlowPane) returnedScroll.getContent())
                    .getChildren()).hasSize(2);
        }
    }

    @Test
    @DisplayName("active chat security notice reflects TLS lifecycle without overstating verification")
    void securityNoticeTracksTlsLifecycle() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            javafx.scene.layout.HBox banner =
                    controllerField(controller, "secureConnectionBanner", javafx.scene.layout.HBox.class);
            Label title = controllerLabel(controller, "secureConnectionTitle");
            Label detail = controllerLabel(controller, "secureConnectionDetail");

            assertThat(banner.isVisible()).isFalse();
            onFxThread(() -> {
                controller.setTlsStatus("open");
                return null;
            });
            assertThat(banner.isVisible()).isTrue();
            assertThat(title.getText()).contains("verifying recipient");
            assertThat(detail.getText()).contains("Confirm the recipient certificate");
            assertThat(title.getText()).doesNotContain("Verified");

            onFxThread(() -> {
                controller.setTlsStatus("closed");
                return null;
            });
            assertThat(banner.isVisible()).isFalse();
            controller.dispose();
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
            javafx.scene.control.Label peerPresenceDot =
                    controllerLabel(controller, "peerPresenceDot");
            javafx.scene.control.Label peerName =
                    controllerLabel(controller, "peerNameLabel");
            javafx.scene.control.Label peerAvatar =
                    controllerLabel(controller, "peerAvatarLabel");
            javafx.scene.layout.HBox recipientHeader =
                    (javafx.scene.layout.HBox) rootRef.get().lookup(".private-chat-recipient");
            Label connectionStatusLabel = controllerLabel(controller, "connectionStatusLabel");
            Label securityBadgeLabel = controllerLabel(controller, "securityBadgeLabel");
            javafx.scene.layout.VBox recipientDetails =
                    (javafx.scene.layout.VBox) recipientHeader.getChildren().get(1);
            javafx.scene.layout.HBox recipientIdentity =
                    (javafx.scene.layout.HBox) recipientDetails.getChildren().get(0);
            assertThat(recipientHeader.getChildren().indexOf(peerAvatar))
                    .isLessThan(recipientHeader.getChildren().indexOf(recipientDetails));
            assertThat(recipientIdentity.getChildren().indexOf(peerPresenceDot))
                    .isLessThan(recipientIdentity.getChildren().indexOf(peerName));
            assertThat(recipientHeader.lookup("#connectionStatusLabel"))
                    .isSameAs(connectionStatusLabel);
            assertThat(recipientHeader.lookup("#presenceLabel")).isSameAs(presenceLabel);
            assertThat(recipientHeader.lookup("#securityBadgeLabel")).isSameAs(securityBadgeLabel);
            assertThat(rootRef.get().lookup("#peerPresenceStatusLabel")).isNull();
            assertThat(rootRef.get().lookup("#peerEndpointLabel")).isNull();
            assertThat(rootRef.get().lookup("#composerPresenceBadge")).isNull();
            java.util.concurrent.atomic.AtomicBoolean uiUpdatesOnFxThread =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            presenceLabel.textProperty().addListener((observable, oldText, newText) ->
                    uiUpdatesOnFxThread.compareAndSet(true, Platform.isFxApplicationThread()));

            // No recipient yet — honest placeholder.
            onFxThread(() -> { controller.setRecipient(null, null); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: none selected");
            assertThat(connectionStatusLabel.getText()).isEqualTo("Waiting for recipient");

            // Online peer: presence reflects discovery only.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> { controller.setRecipient("peer-1", "Alice"); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Online");
            assertThat(connectionStatusLabel.getText()).isEqualTo("Recipient selected");
            assertThat(controllerLabel(controller, "peerAvatarLabel").getText()).isEqualTo("A");
            assertThat(presenceStub.listenerCount()).isEqualTo(1);

            PrivateChatService service = mock(PrivateChatService.class);
            java.lang.reflect.Method installListener =
                    PrivateChatController.class.getDeclaredMethod(
                            "createViewObserver", PrivateChatService.class);
            installListener.setAccessible(true);
            onFxThread(() -> {
                installListener.invoke(controller, service);
                return null;
            });
            PrivateChatService.StatusListener installedListener = controllerField(
                    controller, "installedListener", PrivateChatService.StatusListener.class);
            javax.net.ssl.SSLSocket socket = mock(javax.net.ssl.SSLSocket.class);
            when(socket.getInetAddress()).thenReturn(
                    java.net.InetAddress.getByName("203.0.113.8"));
            when(socket.getPort()).thenReturn(5001);
            onFxThread(() -> {
                installedListener.onConnectionOpened(socket);
                return null;
            });
            onFxThread(() -> {
                installedListener.onPeerIdentityVerified(socket, "another-peer", "fingerprint");
                return null;
            });
            assertThat(controllerLabel(controller, "securityBadgeLabel").getText())
                    .contains("Verifying Peer");
            onFxThread(() -> {
                installedListener.onPeerIdentityVerified(socket, "peer-1", "fingerprint");
                return null;
            });
            assertThat(controllerLabel(controller, "securityBadgeLabel").getText())
                    .isEqualTo("TLS 1.3 Active • Certificate Verified");

            // Listener notifications arrive from the discovery thread and update controls on FX.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, false, 2L));
            onFxThread(() -> null);
            assertThat(presenceLabel.getText()).isEqualTo("Presence: offline");

            // An online flag cannot expose an invalid endpoint.
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "not-an-ip", 5000, 70000, 8080, true, 3L));
            onFxThread(() -> null);
            assertThat(presenceLabel.getText()).isEqualTo("Online");

            // No current presence data and changing recipients both clear prior state.
            presenceStub.setStatus(null);
            onFxThread(() -> null);
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unavailable");
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 4L));
            onFxThread(() -> null);
            onFxThread(() -> { controller.setRecipient("peer-2", "Bob"); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unavailable");
            Label securityBadge = controllerLabel(controller, "securityBadgeLabel");
            assertThat(securityBadge.getText()).isEqualTo("Identity Not Verified");
            assertThat(securityBadge.getStyleClass()).contains("private-chat-status-pending");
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
    @DisplayName("Send P2P requires a pinned identity; unverified online peers get Verify Peer")
    void sendRequiresPinnedPeerIdentity() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            PrivateChatService service = mock(PrivateChatService.class);
            when(service.isRunning()).thenReturn(true);
            when(service.hasPinnedPeerIdentity("peer-secure")).thenReturn(false);
            setControllerService(controller, service);
            presenceStub.setStatus(new PeerStatus(
                    "peer-secure", "Alice", "192.168.1.40", 5000, 5001, 8080, true, 1L));

            onFxThread(() -> {
                controller.setRecipient("peer-secure", "Alice");
                return null;
            });

            Button sendButton = controllerField(controller, "sendP2PButton", Button.class);
            Button verifyButton = controllerField(controller, "verifyPeerButton", Button.class);
            assertThat(sendButton.isVisible()).isFalse();
            assertThat(sendButton.isDisabled()).isTrue();
            assertThat(verifyButton.isVisible()).isTrue();
            assertThat(verifyButton.isDisabled()).isFalse();

            when(service.hasPinnedPeerIdentity("peer-secure")).thenReturn(true);
            onFxThread(() -> {
                controller.setRecipient("peer-secure", "Alice");
                return null;
            });

            assertThat(sendButton.isVisible()).isTrue();
            assertThat(sendButton.isDisabled()).isFalse();
            assertThat(verifyButton.isVisible()).isFalse();
            controller.dispose();
        }
    }

    @Test
    @DisplayName("pinned idle badge reflects per-message TLS; active socket is never mislabeled")
    void pinnedIdleStatus_perMessageTlsLifecycle() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            PrivateChatService service = mock(PrivateChatService.class);
            when(service.isRunning()).thenReturn(true);
            when(service.hasPinnedPeerIdentity("peer-1")).thenReturn(true);
            when(service.hasPinnedPeerIdentity("peer-2")).thenReturn(false);
            setControllerService(controller, service);

            java.lang.reflect.Method installListener =
                    PrivateChatController.class.getDeclaredMethod(
                            "createViewObserver", PrivateChatService.class);
            installListener.setAccessible(true);
            onFxThread(() -> {
                installListener.invoke(controller, service);
                return null;
            });
            PrivateChatService.StatusListener listener = controllerField(
                    controller, "installedListener", PrivateChatService.StatusListener.class);
            Label badge = controllerLabel(controller, "securityBadgeLabel");
            Label presenceLabel = controllerLabel(controller, "presenceLabel");

            presenceStub.setStatus(new PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            presenceStub.setStatus(new PeerStatus(
                    "peer-2", "Bob", "192.168.1.11", 5000, 5001, 8080, true, 2L));

            // Pinned recipient, no TLS socket: simple verified badge; presence
            // stays "Online" and identity is carried by the badge instead.
            onFxThread(() -> {
                controller.setRecipient("peer-1", "Alice");
                return null;
            });
            assertThat(badge.getText()).isEqualTo("Certificate Verified");
            assertThat(presenceLabel.getText()).isEqualTo("Online");

            // Active TLS transfer: badge shows TLS 1.3 Active and re-evaluating
            // the pinned badge must not clear tlsChannelOpen or downgrade it.
            javax.net.ssl.SSLSocket socket = mock(javax.net.ssl.SSLSocket.class);
            when(socket.getInetAddress()).thenReturn(java.net.InetAddress.getByName("192.168.1.11"));
            when(socket.getPort()).thenReturn(5001);
            onFxThread(() -> {
                listener.onConnectionOpened(socket);
                return null;
            });
            assertThat(controllerField(controller, "tlsChannelOpen", Boolean.class)).isTrue();
            assertThat(badge.getText()).isEqualTo("TLS 1.3 Active • Verifying Peer");

            java.lang.reflect.Method updateBadge =
                    PrivateChatController.class.getDeclaredMethod("updateIdentityBadgeForSelectedRecipient");
            updateBadge.setAccessible(true);
            onFxThread(() -> {
                updateBadge.invoke(controller);
                return null;
            });
            assertThat(controllerField(controller, "tlsChannelOpen", Boolean.class)).isTrue();
            assertThat(badge.getText()).isEqualTo("TLS 1.3 Active • Verifying Peer");

            onFxThread(() -> {
                listener.onPeerIdentityVerified(socket, "peer-1", "fingerprint");
                return null;
            });
            assertThat(badge.getText()).isEqualTo("TLS 1.3 Active • Certificate Verified");

            // Socket closes after the transfer: back to honest idle-pinned state.
            onFxThread(() -> {
                listener.onConnectionClosed(socket);
                return null;
            });
            assertThat(controllerField(controller, "tlsChannelOpen", Boolean.class)).isFalse();
            assertThat(badge.getText()).isEqualTo("Certificate Verified");

            // Unpinned recipient keeps the honest pending/unverified states.
            onFxThread(() -> {
                controller.setRecipient("peer-2", "Bob");
                return null;
            });
            assertThat(badge.getText()).isEqualTo("Identity Not Verified");
            assertThat(presenceLabel.getText()).isEqualTo("Online");

            // Switching back restores the pinned idle state.
            onFxThread(() -> {
                controller.setRecipient("peer-1", "Alice");
                return null;
            });
            assertThat(badge.getText()).isEqualTo("Certificate Verified");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("history reload renders persisted createdAt timestamps in local time")
    void historyReload_showsPersistedTimestamps() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            com.sharewithus.transfer.PrivateMessageHistoryRepository repo =
                    mock(com.sharewithus.transfer.PrivateMessageHistoryRepository.class);
            when(repo.save(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> inv.getArgument(0));
            PrivateMessageHistoryService realHistory =
                    new PrivateMessageHistoryService(repo);
            com.sharewithus.transfer.PrivateMessageHistory sent =
                    realHistory.recordPending("user-1", "peer-9", "old sent message");
            when(repo.findById(sent.getId()))
                    .thenReturn(java.util.Optional.of(sent));
            realHistory.markSent(sent.getId());
            com.sharewithus.transfer.PrivateMessageHistory received =
                    realHistory.recordReceived("peer-9", "user-1", "old received message");
            Instant sentAt = Instant.parse("2024-03-04T05:06:07Z");
            Instant receivedAt = Instant.parse("2024-03-04T06:07:08Z");
            setHistoryCreatedAt(sent, sentAt);
            setHistoryCreatedAt(received, receivedAt);

            PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
            when(history.loadConversation("user-1", "peer-9"))
                    .thenReturn(java.util.List.of(sent, received));
            ctx.getBeanFactory().registerSingleton("privateMessageHistoryService", history);

            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new PeerStatus(
                    "peer-9", "Carol", "192.168.1.20", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> {
                controller.setRecipient("peer-9", "Carol");
                return null;
            });

            javafx.scene.layout.VBox box = controllerField(
                    controller, "messagesContainer", javafx.scene.layout.VBox.class);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (box.getChildren().stream().filter(HBox.class::isInstance).count() < 2
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            java.util.List<javafx.scene.Node> rows = box.getChildren().stream()
                    .filter(HBox.class::isInstance).toList();
            assertThat(rows).hasSize(2);

            String expectedSent = sentAt.atZone(java.time.ZoneId.systemDefault())
                    .toLocalTime().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
            String expectedReceived = receivedAt.atZone(java.time.ZoneId.systemDefault())
                    .toLocalTime().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
            Label sentMeta = bubbleMetaLabel(rows.get(0));
            Label receivedMeta = bubbleMetaLabel(rows.get(1));
            assertThat(sentMeta.getText()).startsWith("You · ")
                    .contains(expectedSent).contains("Acknowledged")
                    .doesNotContain("certificate").doesNotContain("Certificate");
            assertThat(receivedMeta.getText()).startsWith("Peer · ")
                    .contains(expectedReceived).contains("Received")
                    .doesNotContain("certificate").doesNotContain("Certificate");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("sent message shows sender and timestamp immediately and keeps them after ACK")
    void sentMessage_showsTimestampImmediatelyAndAfterAck() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            PrivateChatService service = mock(PrivateChatService.class);
            when(service.isRunning()).thenReturn(true);
            when(service.hasPinnedPeerIdentity("peer-1")).thenReturn(true);
            when(service.sendPrivateText(
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.eq("peer-1"),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any()))
                    .thenReturn(CompletableFuture.completedFuture(
                            new PrivateChatService.TransferResult(
                                    com.sharewithus.transfer.PrivateFrame.AckStatus.SUCCESS,
                                    2, "ok")));
            setControllerService(controller, service);

            com.sharewithus.transfer.PrivateMessageHistoryRepository repo =
                    mock(com.sharewithus.transfer.PrivateMessageHistoryRepository.class);
            when(repo.save(org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(inv -> inv.getArgument(0));
            PrivateMessageHistoryService realHistory = new PrivateMessageHistoryService(repo);
            com.sharewithus.transfer.PrivateMessageHistory pending =
                    realHistory.recordPending("user-1", "peer-1", "hello");
            PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
            when(history.recordPending("user-1", "peer-1", "hello")).thenReturn(pending);
            ctx.getBeanFactory().registerSingleton("privateMessageHistoryService", history);

            presenceStub.setStatus(new PeerStatus(
                    "peer-1", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> {
                controller.setRecipient("peer-1", "Alice");
                return null;
            });
            javafx.scene.control.TextArea input = controllerField(
                    controller, "messageInput", javafx.scene.control.TextArea.class);
            onFxThread(() -> {
                input.setText("hello");
                java.lang.reflect.Method send =
                        PrivateChatController.class.getDeclaredMethod("handleSend");
                send.setAccessible(true);
                send.invoke(controller);
                return null;
            });

            javafx.scene.layout.VBox box = controllerField(
                    controller, "messagesContainer", javafx.scene.layout.VBox.class);
            java.util.List<javafx.scene.Node> rows = box.getChildren().stream()
                    .filter(HBox.class::isInstance).toList();
            assertThat(rows).hasSize(1);
            Label meta = bubbleMetaLabel(rows.get(0));
            // Timestamp is present immediately — sender, local time, pending status.
            assertThat(meta.getText()).matches("You · \\d{2}:\\d{2} · .+");

            // After the ACK completes the status updates but sender+time remain.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!meta.getText().contains("Acknowledged")
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(meta.getText()).contains("Acknowledged")
                    .matches("You · \\d{2}:\\d{2} · .+");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("every new message or file card scrolls the feed to the latest")
    void messageScroll_alwaysReturnsToBottom() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            AtomicReference<PrivateChatController> ctrlRef = new AtomicReference<>();
            AtomicReference<Parent> rootRef = new AtomicReference<>();
            onFxThread(() -> {
                try {
                    javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                            getClass().getResource("/fxml/PrivateChatView.fxml"));
                    loader.setControllerFactory(ctx::getBean);
                    rootRef.set(loader.load());
                    ctrlRef.set((PrivateChatController) loader.getController());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return null;
            });
            PrivateChatController controller = ctrlRef.get();
            javafx.scene.control.ScrollPane scroll = findScrollPane(rootRef.get());
            java.lang.reflect.Method addBubble =
                    PrivateChatController.class.getDeclaredMethod(
                            "addMessageBubble", String.class, boolean.class, String.class);
            addBubble.setAccessible(true);
            java.io.File tempFile = java.io.File.createTempFile("chat-scroll", ".txt");
            tempFile.deleteOnExit();
            java.lang.reflect.Method addFileCard =
                    PrivateChatController.class.getDeclaredMethod(
                            "addReceivedFileCard", PrivateChatService.ReceivedFileSummary.class);
            addFileCard.setAccessible(true);

            // Scrolled up reading history: incoming message still returns to bottom.
            onFxThread(() -> {
                scroll.setVvalue(0.4);
                try {
                    addBubble.invoke(controller, "incoming while reading", false, "Received");
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw new IllegalStateException(e.getCause());
                }
                return null;
            });
            assertThat(awaitVValue(scroll, 1.0)).isTrue();

            // Scrolled up again: a sent message also returns to bottom.
            onFxThread(() -> {
                scroll.setVvalue(0.3);
                try {
                    addBubble.invoke(controller, "just sent", true, "Acknowledged");
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw new IllegalStateException(e.getCause());
                }
                return null;
            });
            assertThat(awaitVValue(scroll, 1.0)).isTrue();

            // File cards scroll to bottom as well.
            onFxThread(() -> {
                scroll.setVvalue(0.2);
                try {
                    addFileCard.invoke(controller, new PrivateChatService.ReceivedFileSummary(
                            tempFile.toPath(), tempFile.getName(), "ab".repeat(32), "tx-1"));
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw new IllegalStateException(e.getCause());
                }
                return null;
            });
            assertThat(awaitVValue(scroll, 1.0)).isTrue();
            controller.dispose();
        }
    }

    private static boolean awaitVValue(javafx.scene.control.ScrollPane scroll, double expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (scroll.getVvalue() == expected) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static void setHistoryCreatedAt(
            com.sharewithus.transfer.PrivateMessageHistory record, Instant createdAt)
            throws Exception {
        java.lang.reflect.Field field =
                com.sharewithus.transfer.PrivateMessageHistory.class.getDeclaredField("createdAt");
        field.setAccessible(true);
        field.set(record, createdAt);
    }

    private static Label bubbleMetaLabel(javafx.scene.Node rowNode) {
        javafx.scene.layout.HBox row = (javafx.scene.layout.HBox) rowNode;
        javafx.scene.layout.VBox bubbleBox = (javafx.scene.layout.VBox) row.getChildren().get(0);
        return (Label) bubbleBox.getChildren().get(1);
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
                    .getDeclaredMethod("createViewObserver", PrivateChatService.class);
            install.setAccessible(true);
            install.invoke(controller, service);

            PrivateChatService.StatusListener installedListener = controllerField(
                    controller, "installedListener", PrivateChatService.StatusListener.class);
            javax.net.ssl.SSLSocket verifiedSocket = mock(javax.net.ssl.SSLSocket.class);
            onFxThread(() -> {
                controller.setRecipient("peer-1", "Alice");
                installedListener.onPeerIdentityVerified(
                        verifiedSocket, "peer-1", "fingerprint");
                return null;
            });
            CountDownLatch statusUpdated = awaitLabelText(
                    controllerLabel(controller, "connectionStatusLabel"), "saved to the Saved Area");

            Thread worker = new Thread(() -> installedListener
                    .onPrivateFileReceived(verifiedSocket, new PrivateChatService.ReceivedFileSummary(
                            publishedPath, "received-private.txt", sha256, transferId)));
            worker.start();
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);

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
            VBox messages = controllerField(controller, "messagesContainer", VBox.class);
            VBox fileCard = (VBox) messages.lookup(".private-chat-file-message");
            assertThat(fileCard).isNotNull();
            HBox fileHeading = (HBox) fileCard.getChildren().get(0);
            assertThat(((Label) fileHeading.getChildren().get(2)).getText()).isEqualTo("● SHA-256 OK");
            assertThat(((Label) fileCard.getChildren().get(2)).getText())
                    .isEqualTo("Transfer complete · File integrity verified");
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
            onFxThread(() -> {
                controller.setRecipient("recipient-42", "Alice",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });

            invokeConnect(controller);

            assertThat(lookupCalled.await(5, TimeUnit.SECONDS)).isTrue();
            CountDownLatch endpointStatus = awaitLabelText(
                    controllerLabel(controller, "connectionStatusLabel"), "sends perform a fresh lookup");
            assertThat(endpointStatus.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);

            assertThat(requestedUserId.get()).isEqualTo("recipient-42");
            assertThat(lookupRanOnFxThread).isFalse();
            assertThat(controllerLabel(controller, "connectionStatusLabel").getText())
                    .contains("10.20.30.40:5001");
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
    @DisplayName("room lookup uses its endpoint even when presence is offline")
    void peerLookup_usesGatewayEndpointWithoutPresenceOverride() throws Exception {
        PeerLookupGateway gateway = userId ->
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.10", 5001));
        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-target", "Alice", "192.168.1.10", 5000, 5001, 8080, false, 1L));
            onFxThread(() -> {
                controller.setRecipient("peer-target", "Alice",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated = awaitLabelText(statusLabel, "Endpoint resolved via room lookup");

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(statusLabel.getText()).contains("192.168.1.10:5001");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("room lookup endpoint is not replaced by a different presence endpoint")
    void peerLookup_presenceDoesNotReplaceGatewayEndpoint() throws Exception {
        PeerLookupGateway gateway = userId ->
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.9", 5001));
        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-target", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> {
                controller.setRecipient("peer-target", "Alice",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated =
                    awaitLabelText(statusLabel, "Endpoint resolved via room lookup");

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(statusLabel.getText()).contains("192.168.1.9:5001");
            controller.dispose();
        }
    }

    @Test
    @DisplayName("room lookup works without current presence data")
    void peerLookup_doesNotRequireCurrentPresenceForResolution() throws Exception {
        PeerLookupGateway gateway = userId ->
                CompletableFuture.completedFuture(new PeerEndpoint("192.168.1.10", 5001));
        try (AnnotationConfigApplicationContext ctx = minimalContext(gateway)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            onFxThread(() -> {
                controller.setRecipient("peer-target", "Alice",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated =
                    awaitLabelText(statusLabel, "Endpoint resolved via room lookup");

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(statusLabel.getText()).contains("192.168.1.10:5001");
            controller.dispose();
        }
    }

    private void assertLookupFailure(CompletableFuture<PeerEndpoint> result, String expectedStatus)
            throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext(userId -> result)) {
            PrivateChatController controller = loadPrivateChatController(ctx);
            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-target", "Alice", "192.168.1.10", 5000, 5001, 8080, true, 1L));
            onFxThread(() -> {
                controller.setRecipient("peer-target", "Alice",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });
            Label statusLabel = controllerLabel(controller, "connectionStatusLabel");
            CountDownLatch statusUpdated = awaitLabelText(statusLabel, expectedStatus);

            invokeConnect(controller);

            assertThat(statusUpdated.await(5, TimeUnit.SECONDS)).isTrue();
            onFxThread(() -> null);
            assertThat(statusLabel.getText()).contains(expectedStatus);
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
            onFxThread(() -> {
                controller.setRecipient("peer-old", "Old peer",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });
            invokeConnect(controller);
            assertThat(lookupCalled.await(5, TimeUnit.SECONDS)).isTrue();

            presenceStub.setStatus(new com.sharewithus.discovery.model.PeerStatus(
                    "peer-new", "New peer", "192.168.1.22", 5000, 5001, 8080, true, 2L));
            onFxThread(() -> {
                controller.setRecipient("peer-new", "New peer",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM);
                return null;
            });
            pendingLookup.complete(new PeerEndpoint("10.20.30.40", 5001));
            onFxThread(() -> null);

            assertThat(controllerLabel(controller, "connectionStatusLabel").getText())
                    .doesNotContain("10.20.30.40:5001");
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

            onFxThread(() -> { controller.setRecipient("peer-1", "Alice"); return null; });
            onFxThread(() -> { controller.refreshPresenceForTest(); return null; });
            assertThat(presenceLabel.getText()).isEqualTo("Presence: unavailable");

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
                assertThat(liveBadge.getText()).isEqualTo("Identity Not Verified");

                // TLS open -> badge reflects channel only.
                onFxThread(() -> { c.setTlsStatus("open"); return null; });
                assertThat(liveBadge.getText()).isEqualTo("TLS 1.3 Active • Verifying Peer");

                // Transfer/status text must NOT alter the badge.
                onFxThread(() -> {
                    c.setConnectionStatusPublic("Transfer ACK received: OK");
                    c.setConnectionStatusPublic("Incoming transfer: type=FILE");
                    c.setConnectionStatusPublic("Transfer finished — 100 bytes");
                    c.setConnectionStatusPublic("Protocol error");
                    return null;
                });
                assertThat(liveBadge.getText()).isEqualTo("TLS 1.3 Active • Verifying Peer");

                // Ambiguous "not open" must not produce an open badge.
                onFxThread(() -> { c.setTlsStatus("closed"); return null; });
                assertThat(liveBadge.getText()).isEqualTo("Identity Not Verified");
                onFxThread(() -> { c.setTlsStatus("not open"); return null; });
                assertThat(liveBadge.getText()).isEqualTo("Identity Not Verified");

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
                assertThat(liveBadge.getText()).isEqualTo("TLS 1.3 Active • Verifying Peer");

                // No channel open, attempt fails: badge honestly drops.
                onFxThread(() -> {
                    c.tlsChannelOpen = false;
                    c.setTlsStatus("open");
                    c.onConnectAttemptFailed();
                    return null;
                });
                assertThat(liveBadge.getText()).isEqualTo("Identity Not Verified");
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
                .isEqualTo(new PrivateChatRecipientSelection.Selection(
                        "peer-9", "Carol",
                        com.sharewithus.transfer.PrivateChatInitiationContext.ROOM_PRIVATE_DM));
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

    @Test
    @DisplayName("Room member DM loads the canonical Direct Chats view and removes the room sidebar")
    void roomMemberDmLoadsCanonicalDirectChatView() throws Exception {
        ShellViewRegistry host = new ShellViewRegistry();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Parent mainWindow = loadMainWindow(host);
            PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
            when(history.loadConversation("user-1", "peer-9")).thenReturn(java.util.List.of());
            ctx.getBeanFactory().registerSingleton("privateMessageHistoryService", history);
            JoinRequestsController membersController = new JoinRequestsController(
                    mock(RoomService.class), null, null, recipientSelection, host);
            Room room = new Room(
                    "room-1", "Test Room", "ABC123", "host-id", "Host",
                    "127.0.0.1", 5000, 20, Instant.now());
            RoomMember recipient = new RoomMember(
                    "member-1", "room-1", "peer-9", "Carol",
                    "127.0.0.1", 5001, Instant.now());
            host.setRightPanel(new VBox());
            java.lang.reflect.Method buildMemberRow = JoinRequestsController.class.getDeclaredMethod(
                    "buildMemberRow", Room.class, RoomMember.class, String.class, boolean.class);
            buildMemberRow.setAccessible(true);

            VBox row = onFxThread(() -> (VBox) buildMemberRow.invoke(
                    membersController, room, recipient, "local-user", false));
            Button privateDmButton = (Button) ((HBox) row.getChildren().get(1)).getChildren().get(0);
            onFxThread(() -> {
                privateDmButton.fire();
                return null;
            });

            assertThat(host.getActiveSection()).isEqualTo(ShellSection.DIRECT_CHATS);
            Parent root = mountedSection(mainWindow);
            assertThat(host.getRightPanelNode()).isNull();
            assertThat(mainWindow.lookup("#rightPanelContainer").isVisible()).isFalse();
            assertCanonicalDirectChatView(root, "Carol");
            verify(history, timeout(2000)).loadConversation("user-1", "peer-9");
            Button backToRoom = (Button) root.lookup("#backToMembersButton");
            assertThat(backToRoom.isVisible()).isTrue();
            onFxThread(() -> {
                backToRoom.fire();
                return null;
            });
            assertThat(host.getActiveSection()).isEqualTo(ShellSection.ACTIVE_ROOMS);

            when(history.loadConversation("user-1", "peer-10")).thenReturn(java.util.List.of());
            recipientSelection.set("peer-10", "Dave");
            onFxThread(() -> {
                host.navigateTo(ShellSection.DIRECT_CHATS);
                return null;
            });
            Parent switchedRoot = mountedSection(mainWindow);
            assertThat(switchedRoot).isNotSameAs(root);
            assertCanonicalDirectChatView(switchedRoot, "Dave");
            verify(history, timeout(2000)).loadConversation("user-1", "peer-10");
        }
    }

    @Test
    @DisplayName("Discovery DM loads the canonical Direct Chats view with the selected recipient")
    @SuppressWarnings("unchecked")
    void discoveryDmLoadsCanonicalDirectChatView() throws Exception {
        ShellViewRegistry host = new ShellViewRegistry();
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            new PrivateChatViewRegistrar(host, ctx);
            Parent mainWindow = loadMainWindow(host);
            PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
            when(history.loadConversation("user-1", "peer-9")).thenReturn(java.util.List.of());
            ctx.getBeanFactory().registerSingleton("privateMessageHistoryService", history);
            ObjectProvider<PrivateChatRecipientSelection> selectionProvider =
                    (ObjectProvider<PrivateChatRecipientSelection>) mock(ObjectProvider.class);
            ObjectProvider<ShellHost> shellHostProvider =
                    (ObjectProvider<ShellHost>) mock(ObjectProvider.class);
            when(selectionProvider.getIfAvailable()).thenReturn(recipientSelection);
            when(shellHostProvider.getIfAvailable()).thenReturn(host);
            host.setRightPanel(new VBox());

            DiscoveryController discoveryController =
                    new DiscoveryController(
                            mock(PresenceService.class),
                            mock(DiscoveryService.class),
                            new AppProperties(),
                            null,
                            selectionProvider,
                            shellHostProvider);
            java.lang.reflect.Method buildPeerRow =
                    DiscoveryController.class.getDeclaredMethod("buildPeerRow", PeerStatus.class);
            buildPeerRow.setAccessible(true);
            HBox peerRow = onFxThread(() -> (HBox) buildPeerRow.invoke(
                    discoveryController,
                    new PeerStatus("peer-9", "Carol", "192.168.1.20", 5000, 5001, 8080, true, 1L)));
            Button dmButton = (Button) peerRow.getChildren().get(3);
            onFxThread(() -> {
                dmButton.fire();
                return null;
            });

            assertThat(host.getActiveSection()).isEqualTo(ShellSection.DIRECT_CHATS);
            Parent root = mountedSection(mainWindow);
            assertThat(host.getRightPanelNode()).isNull();
            assertThat(mainWindow.lookup("#rightPanelContainer").isVisible()).isFalse();
            assertCanonicalDirectChatView(root, "Carol");
            verify(history, timeout(2000)).loadConversation("user-1", "peer-9");
            Button backToDiscovery = (Button) root.lookup("#backToMembersButton");
            assertThat(backToDiscovery.isVisible()).isTrue();
            onFxThread(() -> {
                backToDiscovery.fire();
                return null;
            });
            assertThat(host.getActiveSection()).isEqualTo(ShellSection.DISCOVERY);
        }
    }

    @Test
    @DisplayName("approving Peer B's certificate opens Peer B's chat, not the open Peer A chat")
    void approvedPeerTrust_navigatesToApprovedPeer() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            PrivateChatRecipientSelection selection =
                    ctx.getBean(PrivateChatRecipientSelection.class);
            ShellViewRegistry shell = new ShellViewRegistry();
            @SuppressWarnings("unchecked")
            ObjectProvider<ShellHost> shellHostProvider =
                    (ObjectProvider<ShellHost>) mock(ObjectProvider.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<PrivateChatRecipientSelection> selectionProvider =
                    (ObjectProvider<PrivateChatRecipientSelection>) mock(ObjectProvider.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<PresenceService> presenceLookup =
                    (ObjectProvider<PresenceService>) mock(ObjectProvider.class);
            when(shellHostProvider.getIfAvailable()).thenReturn(shell);
            when(selectionProvider.getIfAvailable()).thenReturn(selection);
            when(presenceLookup.getIfAvailable()).thenReturn(presenceStub);
            FxPeerTrustApprovalHandler handler = new FxPeerTrustApprovalHandler(
                    selectionProvider, shellHostProvider, presenceLookup);

            presenceStub.setStatus(new PeerStatus(
                    "peer-b", "Bob", "192.168.1.11", 5000, 5001, 8080, true, 1L));
            // Peer A is the currently selected chat recipient.
            selection.set("peer-a", "Alice");
            shell.navigateTo(ShellSection.DIRECT_CHATS);

            onFxThread(() -> {
                handler.openApprovedPeerChat("peer-b");
                return null;
            });

            PrivateChatRecipientSelection.PendingNavigation nav =
                    selection.consumeNavigation();
            assertThat(nav).isNotNull();
            assertThat(nav.selection().userId()).isEqualTo("peer-b");
            assertThat(nav.selection().displayName()).isEqualTo("Bob");
            assertThat(nav.returnSection()).isEqualTo(ShellSection.DIRECT_CHATS);
            assertThat(shell.getActiveSection()).isEqualTo(ShellSection.DIRECT_CHATS);
            // Peer A's pending selection was replaced, not duplicated.
            assertThat(selection.consumeNavigation()).isNull();
        }
    }

    @Test
    @DisplayName("trust approval future navigates only on explicit accept, never on reject")
    void trustApproval_futureCompletionDrivesNavigation() throws Exception {
        try (AnnotationConfigApplicationContext ctx = minimalContext()) {
            PrivateChatRecipientSelection selection =
                    ctx.getBean(PrivateChatRecipientSelection.class);
            ShellViewRegistry shell = new ShellViewRegistry();
            @SuppressWarnings("unchecked")
            ObjectProvider<ShellHost> shellHostProvider =
                    (ObjectProvider<ShellHost>) mock(ObjectProvider.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<PrivateChatRecipientSelection> selectionProvider =
                    (ObjectProvider<PrivateChatRecipientSelection>) mock(ObjectProvider.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<PresenceService> presenceLookup =
                    (ObjectProvider<PresenceService>) mock(ObjectProvider.class);
            when(shellHostProvider.getIfAvailable()).thenReturn(shell);
            when(selectionProvider.getIfAvailable()).thenReturn(selection);
            when(presenceLookup.getIfAvailable()).thenReturn(null);
            FxPeerTrustApprovalHandler handler = new FxPeerTrustApprovalHandler(
                    selectionProvider, shellHostProvider, presenceLookup);

            CompletableFuture<Boolean> rejected = handler.requestPeerTrust(
                    "peer-x", "fingerprint", null);
            rejected.complete(false);
            onFxThread(() -> null);
            assertThat(selection.consumeNavigation()).isNull();

            CompletableFuture<Boolean> accepted = handler.requestPeerTrust(
                    "peer-y", "fingerprint", null);
            accepted.complete(true);
            onFxThread(() -> null);
            PrivateChatRecipientSelection.PendingNavigation nav =
                    selection.consumeNavigation();
            assertThat(nav).isNotNull();
            assertThat(nav.selection().userId()).isEqualTo("peer-y");
            // No presence entry: falls back to the claimed user ID as the name.
            assertThat(nav.selection().displayName()).isEqualTo("peer-y");
            assertThat(shell.getActiveSection()).isEqualTo(ShellSection.DIRECT_CHATS);
        }
    }
}
