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
 * Registers Member 1's LAN Discovery view (Screen 02) into the MainWindow shell via {@link ShellHost}.
 */
@Component
public class DiscoveryViewRegistrar {

    private static final String DISCOVERY_FXML = "/fxml/DiscoveryView.fxml";

    public DiscoveryViewRegistrar(ShellHost shellHost, ApplicationContext applicationContext) {
        shellHost.registerView(ShellSection.DISCOVERY, () -> loadDiscoveryView(applicationContext));
    }

    private static Parent loadDiscoveryView(ApplicationContext applicationContext) {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    DiscoveryViewRegistrar.class.getResource(DISCOVERY_FXML),
                    "Missing FXML resource: " + DISCOVERY_FXML));
            loader.setControllerFactory(applicationContext::getBean);
            return loader.load();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load Discovery view: " + DISCOVERY_FXML, ex);
        }
    }
}
