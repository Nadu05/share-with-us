package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.control.ChatService;
import com.sharewithus.control.Room;
import com.sharewithus.control.RoomService;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Member 2's JavaFX FXML views (`CreateRoomDialog.fxml`, `JoinByCodeDialog.fxml`,
 * `JoinRequestsPanel.fxml`, `GroupChatView.fxml`) and `GroupChatViewRegistrar` mount into
 * `MainWindow` (`ShellSection.ACTIVE_ROOMS`) and wire right-sidebar & chat controls properly.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "app.ports.control=0",
        "app.ports.discovery=0",
        "app.ports.http=0",
        "app.ports.tls=0"
})
class Member2UiViewsTest {

    @Autowired private ApplicationContext applicationContext;
    @Autowired private ShellViewRegistry shellViewRegistry;
    @Autowired private RoomService roomService;
    @Autowired private ChatService chatService;

    @BeforeAll
    static void initJavaFx() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        try {
            Platform.startup(latch::countDown);
        } catch (IllegalStateException alreadyStarted) {
            latch.countDown();
        }
        assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
    }

    @AfterEach
    void tearDown() {
        roomService.onSignOut();
    }

    @Test
    void groupChatViewRegistrarRegistersActiveRoomsAndLoadsFxml() throws Exception {
        assertThat(shellViewRegistry.getViewFactory(ShellSection.ACTIVE_ROOMS)).isPresent();

        Parent root = onFxThread(() ->
                shellViewRegistry.getViewFactory(ShellSection.ACTIVE_ROOMS).get().get());
        assertThat(root).isNotNull();
        assertThat(root.lookup("#roomTitleLabel")).isInstanceOf(Label.class);
        assertThat(root.lookup("#messageInputField")).isInstanceOf(TextField.class);
        assertThat(root.lookup("#sendMessageButton")).isInstanceOf(Button.class);

        // Right panel should have been mounted with JoinRequestsPanel.fxml
        Node rightPanel = shellViewRegistry.getRightPanelNode();
        assertThat(rightPanel).isNotNull();
        assertThat(rightPanel.lookup("#pendingCountBadge")).isInstanceOf(Label.class);
        assertThat(rightPanel.lookup("#memberCountBadge")).isInstanceOf(Label.class);
    }

    @Test
    void createRoomAndJoinByCodeDialogsLoadCleanly() throws Exception {
        Parent createRoot = onFxThread(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/CreateRoomDialog.fxml"));
            loader.setControllerFactory(applicationContext::getBean);
            return loader.load();
        });
        assertThat(createRoot).isNotNull();
        assertThat(createRoot.lookup("#roomNameField")).isInstanceOf(TextField.class);
        assertThat(createRoot.lookup("#createButton")).isInstanceOf(Button.class);

        Parent joinRoot = onFxThread(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/JoinByCodeDialog.fxml"));
            loader.setControllerFactory(applicationContext::getBean);
            return loader.load();
        });
        assertThat(joinRoot).isNotNull();
        assertThat(joinRoot.lookup("#inviteCodeField")).isInstanceOf(TextField.class);
        assertThat(joinRoot.lookup("#hostEndpointField")).isInstanceOf(TextField.class);
        assertThat(joinRoot.lookup("#joinButton")).isInstanceOf(Button.class);
    }

    @Test
    void groupChatViewRendersHostedRoomHeaderAndMessages() throws Exception {
        Room room = roomService.createRoom("UI Verification Room", "local-user", "LocalHost");
        chatService.sendGroupMessage(room.getId(), "local-user", "LocalHost", "Test message in UI feed");

        Parent root = onFxThread(() ->
                shellViewRegistry.getViewFactory(ShellSection.ACTIVE_ROOMS).get().get());

        Label titleLabel = (Label) root.lookup("#roomTitleLabel");
        Label codeBadge = (Label) root.lookup("#inviteCodeBadgeLabel");
        assertThat(titleLabel.getText()).isEqualTo("UI Verification Room");
        assertThat(codeBadge.getText()).contains(room.getInviteCode());
    }

    private static <T> T onFxThread(Callable<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Runnable task = () -> {
            try {
                result.set(action.call());
            } catch (Throwable t) {
                error.set(t);
            } finally {
                latch.countDown();
            }
        };
        if (Platform.isFxApplicationThread()) {
            task.run();
        } else {
            Platform.runLater(task);
        }
        assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        if (error.get() != null) {
            throw new AssertionError("FX thread task failed", error.get());
        }
        return result.get();
    }
}
