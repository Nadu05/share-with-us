package com.sharewithus.ui;

import com.sharewithus.ShareWithUsApplication;
import com.sharewithus.auth.AuthService;
import com.sharewithus.common.UserSession;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.stage.Stage;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Optional;

/**
 * Primary JavaFX Application Shell (owned by Member 5).
 */
public class MainApp extends Application {

    private static final double MIN_WIDTH = 1024;
    private static final double MIN_HEIGHT = 680;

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
    public void start(Stage primaryStage) {
        primaryStage.setMinWidth(MIN_WIDTH);
        primaryStage.setMinHeight(MIN_HEIGHT);

        SceneNavigator navigator = springContext.getBean(SceneNavigator.class);
        navigator.bindStage(primaryStage);

        AuthService authService = springContext.getBean(AuthService.class);
        NetworkLifecycleManager lifecycleManager = springContext.getBean(NetworkLifecycleManager.class);

        Optional<UserSession> remembered = authService.tryRestoreRememberedSession();
        if (remembered.isPresent()) {
            lifecycleManager.notifyAuthenticated(remembered.get());
            navigator.showMainWindow();
        } else {
            navigator.showAuthView();
        }
    }

    @Override
    public void stop() {
        if (springContext != null) {
            try {
                NetworkLifecycleManager lifecycleManager = springContext.getBean(NetworkLifecycleManager.class);
                lifecycleManager.notifySignOut();
            } catch (Exception ignored) {
                // Context may already be shutting down
            }
            springContext.close();
        }
        Platform.exit();
    }
}
