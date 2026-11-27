package com.sharewithus.ui;

import com.sharewithus.ShareWithUsApplication;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Objects;

/**
 * Primary JavaFX Application Shell (owned by Member 5).
 */
public class MainApp extends Application {

    private static String[] launchArgs = new String[0];
    private ConfigurableApplicationContext springContext;

    public static void setLaunchArgs(String[] args) {
        launchArgs = args != null ? args : new String[0];
    }

    @Override
    public void init() {
        springContext = new SpringApplicationBuilder(ShareWithUsApplication.class)
                .headless(false)
                .run(launchArgs);
    }

    @Override
    public void start(Stage primaryStage) throws Exception {
        FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                getClass().getResource("/fxml/MainWindow.fxml")));
        loader.setControllerFactory(springContext::getBean);
        Parent root = loader.load();

        primaryStage.setTitle("Share With Us – LAN P2P Chat & File Sharing");
        primaryStage.setScene(new Scene(root, 1024, 680));
        primaryStage.show();
    }

    @Override
    public void stop() {
        if (springContext != null) {
            springContext.close();
        }
        Platform.exit();
    }
}
