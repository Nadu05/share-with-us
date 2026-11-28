package com.sharewithus.ui;

import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.VBox;
import org.springframework.stereotype.Component;

import java.net.URL;
import java.util.ResourceBundle;

/**
 * Controller for the Member 4 private chat view ({@code PrivateChatView.fxml}).
 *
 * UI skeleton only: the Send and Attach File actions are placeholders pending
 * the Member 4 backend ({@code PrivateTlsPeer} / {@code PrivateChatService}).
 * No networking, TLS, encryption, or file transfer is performed here.
 */
@Component
public class PrivateChatController implements Initializable {

    @FXML
    private Label peerNameLabel;

    @FXML
    private Label connectionStatusLabel;

    @FXML
    private Label tlsStatusLabel;

    @FXML
    private Label sha256StatusLabel;

    @FXML
    private VBox messagesContainer;

    @FXML
    private TextArea messageInput;

    @FXML
    private Button sendButton;

    @FXML
    private Button attachFileButton;

    @Override
    public void initialize(URL location, ResourceBundle resources) {
        // Skeleton defaults; live status will be driven by the private transfer backend.
    }

    @FXML
    private void handleSend() {
        // Placeholder: private message sending is not yet wired to the backend.
    }

    @FXML
    private void handleAttachFile() {
        // Placeholder: private file attach is not yet wired to the backend.
    }
}
