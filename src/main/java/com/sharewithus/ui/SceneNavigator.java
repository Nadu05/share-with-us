package com.sharewithus.ui;

import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Objects;

/**
 * Manages top-level Stage scene transitions between AuthView and MainWindow.
 */
@Component
public class SceneNavigator {

    private static final double DEFAULT_WIDTH = 1120;
    private static final double DEFAULT_HEIGHT = 720;

    private final ApplicationContext applicationContext;
    private Stage primaryStage;

    public SceneNavigator(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    public void bindStage(Stage stage) {
        this.primaryStage = stage;
    }

    public void showAuthView() {
        loadScene("/fxml/AuthView.fxml", "Share With Us – Sign In");
    }

    public void showMainWindow() {
        loadScene("/fxml/MainWindow.fxml", "Share With Us – LAN P2P Chat & File Sharing");
    }

    private void loadScene(String fxmlPath, String title) {
        if (primaryStage == null) {
            throw new IllegalStateException("Primary stage is not bound to SceneNavigator.");
        }
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    getClass().getResource(fxmlPath), "Missing FXML resource: " + fxmlPath));
            loader.setControllerFactory(applicationContext::getBean);
            Parent root = loader.load();

            Scene scene = primaryStage.getScene();
            String stylesheet = Objects.requireNonNull(
                    getClass().getResource("/styles/theme.css"), "Missing stylesheet: /styles/theme.css")
                    .toExternalForm();

            if (scene == null) {
                scene = new Scene(root, DEFAULT_WIDTH, DEFAULT_HEIGHT);
                scene.getStylesheets().add(stylesheet);
                primaryStage.setScene(scene);
            } else {
                scene.setRoot(root);
                if (!scene.getStylesheets().contains(stylesheet)) {
                    scene.getStylesheets().add(stylesheet);
                }
            }
            primaryStage.setTitle(title);
            if (!primaryStage.isShowing()) {
                primaryStage.show();
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load FXML scene: " + fxmlPath, ex);
        }
    }
}
