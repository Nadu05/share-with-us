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
 * Registers Member 4's Direct P2P Private Chat view (Screen: Direct Chats)
 * into the MainWindow shell via {@link ShellHost}.
 *
 * The view is loaded lazily through the registered supplier — constructing
 * this registrar does not instantiate {@code PrivateChatService}, generate
 * the PKCS12 keystore, or bind TCP 5001. Those only occur if the user later
 * presses Start Listener or Connect inside the view.
 */
@Component
public class PrivateChatViewRegistrar {

    private static final String PRIVATE_CHAT_FXML = "/fxml/PrivateChatView.fxml";

    public PrivateChatViewRegistrar(ShellHost shellHost, ApplicationContext applicationContext) {
        shellHost.registerView(ShellSection.DIRECT_CHATS, () -> loadPrivateChatView(applicationContext));
    }

    private static Parent loadPrivateChatView(ApplicationContext applicationContext) {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    PrivateChatViewRegistrar.class.getResource(PRIVATE_CHAT_FXML),
                    "Missing FXML resource: " + PRIVATE_CHAT_FXML));
            loader.setControllerFactory(applicationContext::getBean);
            return loader.load();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load Private Chat view: " + PRIVATE_CHAT_FXML, ex);
        }
    }
}
