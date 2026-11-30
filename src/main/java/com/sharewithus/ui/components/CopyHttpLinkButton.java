package com.sharewithus.ui.components;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.common.UserSession;
import com.sharewithus.gateway.DownloadToken;
import com.sharewithus.gateway.DownloadTokenService;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.util.Duration;

/**
 * Reusable "copy HTTP 8080 download link" button for Saved Area rows and Member 3 file cards.
 *
 * <p>Targets either a local Saved Area snapshot ({@link #setSavedItemTarget(String)}) or a
 * Member 3/4 file record ({@link #setFileRecordTarget(String, String)}). File-record targets
 * delegate to {@link TokenRequester} (Member 2's TCP 0x09 path) and fall back to a locally
 * issued token when this device is the host.</p>
 */
public class CopyHttpLinkButton extends Button {

    private final DownloadTokenService downloadTokenService;
    private final TokenRequester tokenRequester;
    private final SessionProvider sessionProvider;

    private String savedItemId;
    private String fileId;
    private String roomHostIp;

    private String idleText = "Copy link";

    public CopyHttpLinkButton(
            DownloadTokenService downloadTokenService,
            TokenRequester tokenRequester,
            SessionProvider sessionProvider) {
        this.downloadTokenService = downloadTokenService;
        this.tokenRequester = tokenRequester;
        this.sessionProvider = sessionProvider;

        getStyleClass().add("btn-secondary");
        setText(idleText);
        setTooltip(new Tooltip("Copy HTTP download link to clipboard"));
        setOnAction(event -> resolveAndCopy());
    }

    /** Target a Saved Area snapshot (always resolved via the local DownloadTokenService). */
    public void setSavedItemTarget(String savedItemId) {
        this.savedItemId = savedItemId;
        this.fileId = null;
        this.roomHostIp = null;
    }

    /**
     * Target a room file record. When {@code roomHostIp} is blank or matches this device,
     * a local token is issued; otherwise the request is delegated to {@link TokenRequester}.
     */
    public void setFileRecordTarget(String fileId, String roomHostIp) {
        this.fileId = fileId;
        this.roomHostIp = roomHostIp;
        this.savedItemId = null;
    }

    public void setIdleText(String text) {
        this.idleText = text == null || text.isBlank() ? "Copy link" : text;
        if (!"Copied!".equals(getText())) {
            setText(idleText);
        }
    }

    private void resolveAndCopy() {
        if (savedItemId == null && fileId == null) {
            return;
        }
        setDisable(true);
        Thread worker = new Thread(this::resolveUrlOnBackground, "copy-http-link-worker");
        worker.setDaemon(true);
        worker.start();
    }

    private void resolveUrlOnBackground() {
        String url;
        try {
            url = buildUrl();
        } catch (Exception ex) {
            Platform.runLater(() -> {
                setDisable(false);
                setTooltip(new Tooltip("Failed to create download link"));
            });
            return;
        }
        Platform.runLater(() -> copyToClipboard(url));
    }

    private String buildUrl() {
        String userId = sessionProvider != null
                ? sessionProvider.getCurrentUser().map(UserSession::userId).orElse("local")
                : "local";

        if (savedItemId != null) {
            DownloadToken token = downloadTokenService.createTokenForSavedItem(savedItemId, userId);
            return downloadTokenService.buildDownloadUrl(token);
        }

        boolean localHost = roomHostIp == null || roomHostIp.isBlank()
                || roomHostIp.trim().equals(downloadTokenService.resolveAdvertisedHost());
        if (localHost || tokenRequester == null) {
            DownloadToken token = downloadTokenService.createTokenForFileRecord(fileId, userId);
            return downloadTokenService.buildDownloadUrl(token);
        }
        return tokenRequester.requestDownloadUrl(fileId, roomHostIp);
    }

    private void copyToClipboard(String url) {
        ClipboardContent content = new ClipboardContent();
        content.putString(url);
        Clipboard.getSystemClipboard().setContent(content);

        setText("Copied!");
        setDisable(false);
        setTooltip(new Tooltip(url));

        PauseTransition reset = new PauseTransition(Duration.seconds(1.5));
        reset.setOnFinished(event -> setText(idleText));
        reset.play();
    }
}
