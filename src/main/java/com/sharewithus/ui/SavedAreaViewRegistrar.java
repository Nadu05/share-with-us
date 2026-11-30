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
 * Registers Member 5's Saved Area view (Screen 05) into the MainWindow shell via {@link ShellHost}.
 * Each navigation creates a fresh prototype controller so the list always reflects live data.
 */
@Component
public class SavedAreaViewRegistrar {

    private static final String SAVED_AREA_FXML = "/fxml/SavedAreaView.fxml";

    public SavedAreaViewRegistrar(ShellHost shellHost, ApplicationContext applicationContext) {
        shellHost.registerView(ShellSection.SAVED_AREA, () -> loadSavedAreaView(applicationContext));
    }

    private static Parent loadSavedAreaView(ApplicationContext applicationContext) {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    SavedAreaViewRegistrar.class.getResource(SAVED_AREA_FXML),
                    "Missing FXML resource: " + SAVED_AREA_FXML));
            loader.setControllerFactory(applicationContext::getBean);
            return loader.load();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load Saved Area view: " + SAVED_AREA_FXML, ex);
        }
    }
}
