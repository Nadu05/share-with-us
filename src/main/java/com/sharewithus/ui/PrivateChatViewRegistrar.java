package com.sharewithus.ui;

import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Objects;

/**
 * Registers the Direct Chats member picker and the single canonical private
 * conversation view into the MainWindow shell via {@link ShellHost}.
 *
 * The views are loaded lazily through the registered supplier — constructing
 * this registrar does not instantiate {@code PrivateChatService}, generate
 * the PKCS12 keystore, or bind TCP 5001. The authenticated network lifecycle
 * owns startup of the private transfer service.
 */
@Component
public class PrivateChatViewRegistrar {

    private static final String PRIVATE_CHAT_FXML = "/fxml/PrivateChatView.fxml";
    private static final String MEMBER_SELECTION_FXML =
            "/fxml/DirectChatsMemberSelectionView.fxml";

    public PrivateChatViewRegistrar(ShellHost shellHost, ApplicationContext applicationContext) {
        shellHost.registerView(ShellSection.DIRECT_CHATS, () -> {
            shellHost.clearRightPanel();
            PrivateChatRecipientSelection selection =
                    applicationContext.getBeanProvider(PrivateChatRecipientSelection.class).getIfAvailable();
            PrivateChatRecipientSelection.PendingNavigation pending =
                    selection == null ? null : selection.consumeNavigation();
            if (pending == null || pending.selection() == null
                    || pending.selection().userId() == null
                    || pending.selection().userId().isBlank()) {
                return loadView(applicationContext, MEMBER_SELECTION_FXML);
            }

            FXMLLoader loader = createLoader(applicationContext, PRIVATE_CHAT_FXML);
            try {
                Parent conversation = loader.load();
                PrivateChatController controller = loader.getController();
                controller.setBackAction(() -> shellHost.navigateTo(pending.returnSection()));
                controller.setRecipient(
                        pending.selection().userId(),
                        pending.selection().displayName(),
                        pending.selection().context());
                return conversation;
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to load Private Chat view: "
                        + PRIVATE_CHAT_FXML, ex);
            }
        });
    }

    private static Parent loadView(ApplicationContext applicationContext, String resource) {
        try {
            return createLoader(applicationContext, resource).load();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load Direct Chats view: " + resource, ex);
        }
    }

    private static FXMLLoader createLoader(ApplicationContext applicationContext, String resource) {
        FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                PrivateChatViewRegistrar.class.getResource(resource),
                "Missing FXML resource: " + resource));
        loader.setControllerFactory(applicationContext::getBean);
        return loader;
    }
}
