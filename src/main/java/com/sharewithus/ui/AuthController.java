package com.sharewithus.ui;

import com.sharewithus.auth.AuthException;
import com.sharewithus.auth.AuthService;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Control;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * Controller for Screen 01 – Local Authentication & Pre-Launch Port Configuration.
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class AuthController {

    private static final int MIN_PORT = 1024;
    private static final int MAX_PORT = 65535;

    private final AuthService authService;
    private final AppProperties appProperties;
    private final NetworkLifecycleManager networkLifecycleManager;
    private final SceneNavigator sceneNavigator;

    @FXML private Label headerTitleLabel;
    @FXML private Label headerSubtitleLabel;
    @FXML private Button loginTabButton;
    @FXML private Button registerTabButton;
    @FXML private TextField usernameField;
    @FXML private Label usernameErrorLabel;
    @FXML private PasswordField passwordField;
    @FXML private Label passwordErrorLabel;
    @FXML private CheckBox rememberCheckBox;
    @FXML private Label generalErrorLabel;
    @FXML private Button submitButton;

    @FXML private Button advancedToggleButton;
    @FXML private Label controlPortPill;
    @FXML private Label tlsPortPill;
    @FXML private Label discoveryPortPill;
    @FXML private Label httpPortPill;
    @FXML private VBox advancedPortsBox;
    @FXML private TextField controlPortField;
    @FXML private TextField tlsPortField;
    @FXML private TextField discoveryPortField;
    @FXML private TextField httpPortField;
    @FXML private Label portsErrorLabel;

    private boolean registerMode = false;
    private boolean advancedOpen = false;

    public AuthController(
            AuthService authService,
            AppProperties appProperties,
            NetworkLifecycleManager networkLifecycleManager,
            SceneNavigator sceneNavigator) {
        this.authService = authService;
        this.appProperties = appProperties;
        this.networkLifecycleManager = networkLifecycleManager;
        this.sceneNavigator = sceneNavigator;
    }

    @FXML
    public void initialize() {
        authService.getRememberedDisplayUsername().ifPresent(usernameField::setText);
        rememberCheckBox.setSelected(authService.isRememberMeEnabled());

        populatePortFieldsFromProperties();
        refreshPortPills();

        usernameField.textProperty().addListener((obs, oldV, newV) -> clearFieldError(usernameField, usernameErrorLabel));
        passwordField.textProperty().addListener((obs, oldV, newV) -> clearFieldError(passwordField, passwordErrorLabel));
        updateModeUi();
    }

    @FXML
    private void onSelectLoginTab() {
        registerMode = false;
        clearAllErrors();
        updateModeUi();
    }

    @FXML
    private void onSelectRegisterTab() {
        registerMode = true;
        clearAllErrors();
        updateModeUi();
    }

    @FXML
    private void onToggleAdvancedPorts() {
        advancedOpen = !advancedOpen;
        advancedPortsBox.setVisible(advancedOpen);
        advancedPortsBox.setManaged(advancedOpen);
        advancedToggleButton.setText(advancedOpen ? "Advanced settings ▴" : "Advanced settings ▾");
    }

    @FXML
    private void onResetDefaultPorts() {
        controlPortField.setText("5000");
        tlsPortField.setText("5001");
        discoveryPortField.setText("5002");
        httpPortField.setText("8080");
        applyPortFieldsToProperties();
    }

    @FXML
    private void onApplyPorts() {
        applyPortFieldsToProperties();
    }

    @FXML
    private void onSubmitAuth() {
        clearAllErrors();

        if (!applyPortFieldsToProperties()) {
            if (!advancedOpen) {
                onToggleAdvancedPorts();
            }
            return;
        }

        String username = usernameField.getText();
        String password = passwordField.getText();
        boolean remember = rememberCheckBox.isSelected();

        if (!validateInputsClientSide(username, password)) {
            return;
        }

        submitButton.setDisable(true);
        submitButton.setText(registerMode ? "Creating account..." : "Signing in...");

        Task<UserSession> authTask = new Task<>() {
            @Override
            protected UserSession call() {
                UserSession session = registerMode
                        ? authService.register(username, password, remember)
                        : authService.login(username, password, remember);
                networkLifecycleManager.notifyAuthenticated(session);
                return session;
            }
        };

        authTask.setOnSucceeded(event -> Platform.runLater(sceneNavigator::showMainWindow));
        authTask.setOnFailed(event -> Platform.runLater(() -> {
            submitButton.setDisable(false);
            updateModeUi();
            Throwable cause = authTask.getException();
            if (cause instanceof AuthException authEx) {
                showAuthException(authEx);
            } else {
                showErrorBanner(generalErrorLabel,
                        cause != null && cause.getMessage() != null
                                ? cause.getMessage()
                                : "Authentication failed. Please try again.");
            }
        }));

        Thread worker = new Thread(authTask, "auth-submit-worker");
        worker.setDaemon(true);
        worker.start();
    }

    private boolean validateInputsClientSide(String rawUsername, String rawPassword) {
        boolean valid = true;
        String trimmed = rawUsername == null ? "" : rawUsername.trim();
        if (trimmed.length() < AuthService.MIN_USERNAME_LENGTH) {
            showFieldError(usernameField, usernameErrorLabel,
                    "Username must be at least " + AuthService.MIN_USERNAME_LENGTH + " characters.");
            valid = false;
        }
        if (rawPassword == null || rawPassword.isBlank() || rawPassword.length() < AuthService.MIN_PASSWORD_LENGTH) {
            showFieldError(passwordField, passwordErrorLabel,
                    "Password must be at least " + AuthService.MIN_PASSWORD_LENGTH + " characters.");
            valid = false;
        }
        return valid;
    }

    private boolean applyPortFieldsToProperties() {
        hideError(portsErrorLabel);
        try {
            int control = parsePort(controlPortField.getText(), "Control (TCP)");
            int tls = parsePort(tlsPortField.getText(), "Private P2P (TLS)");
            int discovery = parsePort(discoveryPortField.getText(), "Discovery (UDP)");
            int http = parsePort(httpPortField.getText(), "Gateway (HTTP)");

            Set<Integer> distinct = new HashSet<>();
            distinct.add(control);
            distinct.add(tls);
            distinct.add(discovery);
            distinct.add(http);
            if (distinct.size() < 4) {
                showErrorBanner(portsErrorLabel, "All four network ports must be distinct.");
                return false;
            }

            AppProperties.Ports ports = appProperties.getPorts();
            ports.setControl(control);
            ports.setTls(tls);
            ports.setDiscovery(discovery);
            ports.setHttp(http);
            refreshPortPills();
            return true;
        } catch (IllegalArgumentException ex) {
            showErrorBanner(portsErrorLabel, ex.getMessage());
            return false;
        }
    }

    private static int parsePort(String raw, String label) {
        String trimmed = raw == null ? "" : raw.trim();
        int port;
        try {
            port = Integer.parseInt(trimmed);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a valid port number.");
        }
        if (port < MIN_PORT || port > MAX_PORT) {
            throw new IllegalArgumentException(
                    label + " must be between " + MIN_PORT + " and " + MAX_PORT + ".");
        }
        return port;
    }

    private void populatePortFieldsFromProperties() {
        AppProperties.Ports ports = appProperties.getPorts();
        controlPortField.setText(String.valueOf(ports.getControl()));
        tlsPortField.setText(String.valueOf(ports.getTls()));
        discoveryPortField.setText(String.valueOf(ports.getDiscovery()));
        httpPortField.setText(String.valueOf(ports.getHttp()));
    }

    private void refreshPortPills() {
        AppProperties.Ports ports = appProperties.getPorts();
        controlPortPill.setText("TCP " + ports.getControl());
        tlsPortPill.setText("TLS " + ports.getTls());
        discoveryPortPill.setText("UDP " + ports.getDiscovery());
        httpPortPill.setText("HTTP " + ports.getHttp());
    }

    private void updateModeUi() {
        if (registerMode) {
            headerTitleLabel.setText("Create your account");
            headerSubtitleLabel.setText("Choose a local username and password for this device.");
            submitButton.setText("Create account");
            setTabActive(registerTabButton, true);
            setTabActive(loginTabButton, false);
        } else {
            headerTitleLabel.setText("Welcome back");
            headerSubtitleLabel.setText("Sign in to your local account to join or host rooms on this LAN.");
            submitButton.setText("Sign in");
            setTabActive(loginTabButton, true);
            setTabActive(registerTabButton, false);
        }
    }

    private static void setTabActive(Button tab, boolean active) {
        tab.getStyleClass().remove("segmented-tab-active");
        if (active) {
            tab.getStyleClass().add("segmented-tab-active");
        }
    }

    private void showAuthException(AuthException ex) {
        switch (ex.getField()) {
            case USERNAME -> showFieldError(usernameField, usernameErrorLabel, ex.getMessage());
            case PASSWORD -> showFieldError(passwordField, passwordErrorLabel, ex.getMessage());
            case GENERAL -> showErrorBanner(generalErrorLabel, ex.getMessage());
        }
    }

    private void clearAllErrors() {
        clearFieldError(usernameField, usernameErrorLabel);
        clearFieldError(passwordField, passwordErrorLabel);
        hideError(generalErrorLabel);
        hideError(portsErrorLabel);
    }

    private static void showFieldError(Control input, Label errorLabel, String message) {
        if (!input.getStyleClass().contains("input-field-error")) {
            input.getStyleClass().add("input-field-error");
        }
        showErrorBanner(errorLabel, message);
    }

    private static void clearFieldError(Control input, Label errorLabel) {
        input.getStyleClass().remove("input-field-error");
        hideError(errorLabel);
    }

    private static void showErrorBanner(Label label, String message) {
        label.setText(message);
        label.setVisible(true);
        label.setManaged(true);
    }

    private static void hideError(Label label) {
        label.setText("");
        label.setVisible(false);
        label.setManaged(false);
    }
}
