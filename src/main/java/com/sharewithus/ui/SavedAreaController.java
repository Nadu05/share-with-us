package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.common.UserSession;
import com.sharewithus.gateway.DownloadTokenService;
import com.sharewithus.saved.SavedItem;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.saved.SavedMetrics;
import com.sharewithus.ui.components.CopyHttpLinkButton;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.CustomMenuItem;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Controller for Screen 05 – Saved Area (permanent local snapshots + HTTP 8080 links).
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class SavedAreaController {

    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final SavedItemService savedItemService;
    private final DownloadTokenService downloadTokenService;
    private final TokenRequester tokenRequester;
    private final SessionProvider sessionProvider;

    @FXML private Button exportButton;
    @FXML private Label savedMessagesCountLabel;
    @FXML private Label savedFilesCountLabel;
    @FXML private Label savedStorageLabel;
    @FXML private TextField searchField;
    @FXML private ToggleButton allFilterButton;
    @FXML private ToggleButton messagesFilterButton;
    @FXML private ToggleButton filesFilterButton;
    @FXML private ListView<SavedItem> itemsListView;

    private final Set<String> selectedItemIds = new LinkedHashSet<>();

    public SavedAreaController(
            SavedItemService savedItemService,
            DownloadTokenService downloadTokenService,
            TokenRequester tokenRequester,
            SessionProvider sessionProvider) {
        this.savedItemService = savedItemService;
        this.downloadTokenService = downloadTokenService;
        this.tokenRequester = tokenRequester;
        this.sessionProvider = sessionProvider;
    }

    @FXML
    public void initialize() {
        ToggleGroup filterGroup = new ToggleGroup();
        allFilterButton.setToggleGroup(filterGroup);
        messagesFilterButton.setToggleGroup(filterGroup);
        filesFilterButton.setToggleGroup(filterGroup);
        allFilterButton.setSelected(true);

        filterGroup.selectedToggleProperty().addListener((obs, oldV, newV) -> {
            setTabActive(allFilterButton, newV == allFilterButton);
            setTabActive(messagesFilterButton, newV == messagesFilterButton);
            setTabActive(filesFilterButton, newV == filesFilterButton);
            refreshItems();
        });

        exportButton.setDisable(true);
        itemsListView.setCellFactory(list -> new SavedItemCell());
        Label emptyPlaceholder = new Label("No saved items yet.\nSaved messages and files will appear here.");
        emptyPlaceholder.setStyle("-fx-text-fill: #FFFFFF; -fx-font-size: 13px;");
        itemsListView.setPlaceholder(emptyPlaceholder);

        searchField.textProperty().addListener((obs, oldV, newV) -> refreshItems());
        refreshItems();
    }

    @FXML
    private void onExportSelection() {
        List<String> ids = new ArrayList<>(selectedItemIds);
        if (ids.isEmpty()) {
            return;
        }
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Choose export folder");
        Path initial = Path.of(System.getProperty("user.home"), "Desktop");
        if (Files.isDirectory(initial)) {
            chooser.setInitialDirectory(initial.toFile());
        }
        var chosen = chooser.showDialog(exportButton.getScene().getWindow());
        if (chosen == null) {
            return;
        }
        Path targetDir = chosen.toPath();
        String userId = currentUserId();

        Task<Integer> task = new Task<>() {
            @Override
            protected Integer call() throws IOException {
                return savedItemService.exportSelection(userId, ids, targetDir);
            }
        };
        task.setOnSucceeded(event -> showInfoAlert(
                "Export complete",
                "Exported " + task.getValue() + " item(s) to:\n" + targetDir));
        task.setOnFailed(event -> showErrorAlert("Export failed", errorMessage(task.getException())));
        runBackground(task);
    }

    private void refreshItems() {
        String userId = currentUserId();
        SavedItem.SavedItemType filter = currentFilter();
        String query = searchField.getText();

        Task<SavedAreaSnapshot> task = new Task<>() {
            @Override
            protected SavedAreaSnapshot call() {
                List<SavedItem> items = savedItemService.listForUser(userId, filter, query);
                SavedMetrics metrics = savedItemService.getMetrics(userId);
                return new SavedAreaSnapshot(items, metrics);
            }
        };
        task.setOnSucceeded(event -> {
            SavedAreaSnapshot snapshot = task.getValue();
            itemsListView.setItems(javafx.collections.FXCollections.observableArrayList(snapshot.items()));
            savedMessagesCountLabel.setText(String.valueOf(snapshot.metrics().messageCount()));
            savedFilesCountLabel.setText(String.valueOf(snapshot.metrics().fileCount()));
            savedStorageLabel.setText(formatBytes(snapshot.metrics().totalStorageBytes()));
        });
        task.setOnFailed(event -> showErrorAlert("Could not load Saved Area", errorMessage(task.getException())));
        runBackground(task);
    }

    private SavedItem.SavedItemType currentFilter() {
        ToggleButton selected = (ToggleButton) allFilterButton.getToggleGroup().getSelectedToggle();
        if (selected == messagesFilterButton) {
            return SavedItem.SavedItemType.MESSAGE;
        }
        if (selected == filesFilterButton) {
            return SavedItem.SavedItemType.FILE;
        }
        return null;
    }

    private void toggleSelection(String itemId, boolean selected) {
        if (selected) {
            selectedItemIds.add(itemId);
        } else {
            selectedItemIds.remove(itemId);
        }
        exportButton.setDisable(selectedItemIds.isEmpty());
    }

    private void removeItem(SavedItem item) {
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("Remove saved item");
        confirm.setHeaderText("Remove \"" + item.getTitle() + "\"?");
        confirm.setContentText("This permanently deletes the local snapshot.");
        Optional<ButtonType> result = confirm.showAndWait();
        if (result.isEmpty() || result.get() != ButtonType.OK) {
            return;
        }
        String userId = currentUserId();
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() {
                savedItemService.removeItem(userId, item.getId());
                return null;
            }
        };
        task.setOnSucceeded(event -> {
            selectedItemIds.remove(item.getId());
            exportButton.setDisable(selectedItemIds.isEmpty());
            refreshItems();
        });
        task.setOnFailed(event -> showErrorAlert("Remove failed", errorMessage(task.getException())));
        runBackground(task);
    }

    private void openItem(SavedItem item) {
        if (item.getType() == SavedItem.SavedItemType.MESSAGE) {
            showMessagePreview(item);
            return;
        }
        Path filePath = item.getSnapshotFilePath() != null ? Path.of(item.getSnapshotFilePath()) : null;
        if (filePath == null || !Files.isRegularFile(filePath)) {
            showErrorAlert("Open failed", "The saved file snapshot is missing on disk.");
            return;
        }
        if (!Desktop.isDesktopSupported()) {
            showErrorAlert("Open failed", "Opening files is not supported on this platform.");
            return;
        }
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() throws IOException {
                Desktop.getDesktop().open(filePath.toFile());
                return null;
            }
        };
        task.setOnFailed(event -> showErrorAlert("Open failed", errorMessage(task.getException())));
        runBackground(task);
    }

    private void copyMessageText(SavedItem item) {
        String content = item.getSnapshotContent() != null ? item.getSnapshotContent() : item.getTitle();
        ClipboardContent clipboard = new ClipboardContent();
        clipboard.putString(content);
        Clipboard.getSystemClipboard().setContent(clipboard);
    }

    private void saveFileAs(SavedItem item) {
        if (item.getSnapshotFilePath() == null || !Files.isRegularFile(Path.of(item.getSnapshotFilePath()))) {
            showErrorAlert("Save As failed", "The saved file snapshot is missing on disk.");
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Save snapshot as");
        String name = item.getOriginalName() != null ? item.getOriginalName() : item.getTitle();
        chooser.setInitialFileName(name);
        var chosen = chooser.showSaveDialog(itemsListView.getScene().getWindow());
        if (chosen == null) {
            return;
        }
        Path source = Path.of(item.getSnapshotFilePath());
        Path target = chosen.toPath();
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() throws IOException {
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                return null;
            }
        };
        task.setOnFailed(event -> showErrorAlert("Save As failed", errorMessage(task.getException())));
        runBackground(task);
    }

    private void showMessagePreview(SavedItem item) {
        Dialog<Void> dialog = new Dialog<>();
        dialog.setTitle("Saved message");
        dialog.setHeaderText(item.getTitle());

        TextArea content = new TextArea(item.getSnapshotContent() != null ? item.getSnapshotContent() : "");
        content.setEditable(false);
        content.setWrapText(true);
        content.setPrefRowCount(14);
        content.setPrefColumnCount(48);
        content.getStyleClass().add("input-field");

        VBox meta = new VBox(2);
        meta.getChildren().add(new Label("From: " + item.getSenderName() + "  •  " + item.getSourceContext()));
        meta.getChildren().add(new Label("Saved: " + TIMESTAMP_FORMAT.format(item.getSavedAt())));
        meta.getChildren().forEach(l -> l.getStyleClass().add("text-muted"));

        VBox body = new VBox(10, meta, content);
        body.setPadding(new Insets(14));
        dialog.getDialogPane().setContent(body);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.showAndWait();
    }

    private CopyHttpLinkButton newCopyLinkButton(SavedItem item) {
        CopyHttpLinkButton button = new CopyHttpLinkButton(
                downloadTokenService, tokenRequester, sessionProvider);
        button.setSavedItemTarget(item.getId());
        button.setIdleText("Copy HTTP link");
        return button;
    }

    private static void setTabActive(ToggleButton tab, boolean active) {
        tab.getStyleClass().remove("segmented-tab-active");
        if (active) {
            tab.getStyleClass().add("segmented-tab-active");
        }
    }

    private String currentUserId() {
        return sessionProvider.getCurrentUser()
                .map(UserSession::userId)
                .orElse("local");
    }

    private static void runBackground(Task<?> task) {
        Thread worker = new Thread(task, "saved-area-worker");
        worker.setDaemon(true);
        worker.start();
    }

    private static String errorMessage(Throwable ex) {
        Throwable cause = ex != null && ex.getCause() != null ? ex.getCause() : ex;
        return cause != null && cause.getMessage() != null
                ? cause.getMessage()
                : "Unexpected error.";
    }

    private static void showErrorAlert(String title, String message) {
        Platform.runLater(() -> {
            Alert alert = new Alert(Alert.AlertType.ERROR);
            alert.setTitle(title);
            alert.setHeaderText(null);
            alert.setContentText(message);
            alert.showAndWait();
        });
    }

    private static void showInfoAlert(String title, String message) {
        Platform.runLater(() -> {
            Alert alert = new Alert(Alert.AlertType.INFORMATION);
            alert.setTitle(title);
            alert.setHeaderText(null);
            alert.setContentText(message);
            alert.showAndWait();
        });
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        do {
            value /= 1024;
            unit++;
        } while (value >= 1024 && unit < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
    }

    private record SavedAreaSnapshot(List<SavedItem> items, SavedMetrics metrics) {
    }

    /** Custom list cell rendering one SavedItem row (checkbox, badge, meta, actions). */
    private class SavedItemCell extends ListCell<SavedItem> {

        private final CheckBox selectionBox = new CheckBox();
        private final Label typeBadge = new Label();
        private final Label titleLabel = new Label();
        private final Label metaLabel = new Label();
        private final Label sizeLabel = new Label();
        private final Button openButton = new Button("Open");
        private final MenuButton actionsButton = new MenuButton("⋯");
        private final HBox graphic;

        SavedItemCell() {
            selectionBox.getStyleClass().add("check-box");
            typeBadge.setMinWidth(Region.USE_PREF_SIZE);
            titleLabel.setStyle("-fx-font-weight: bold; -fx-text-fill: #FFFFFF;");
            titleLabel.setMaxWidth(Double.MAX_VALUE);
            VBox textCol = new VBox(2, titleLabel, metaLabel);
            HBox.setHgrow(textCol, Priority.ALWAYS);

            actionsButton.getStyleClass().add("btn-secondary");
            actionsButton.setStyle("-fx-text-fill: #FFFFFF;");
            openButton.getStyleClass().add("btn-secondary");

            graphic = new HBox(10, selectionBox, typeBadge, textCol, sizeLabel, openButton, actionsButton);
            graphic.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            graphic.getStyleClass().add("saved-item-row");
            graphic.setPadding(new Insets(8, 12, 8, 12));
            setGraphic(graphic);

            selectionBox.selectedProperty().addListener((obs, oldV, newV) -> {
                SavedItem item = getItem();
                if (item != null) {
                    toggleSelection(item.getId(), newV);
                }
            });
            openButton.setOnAction(event -> {
                SavedItem item = getItem();
                if (item != null) {
                    openItem(item);
                }
            });
        }

        @Override
        protected void updateItem(SavedItem item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                return;
            }
            setGraphic(graphic);
            selectionBox.setSelected(selectedItemIds.contains(item.getId()));
            selectionBox.setDisable(false);

            boolean isMessage = item.getType() == SavedItem.SavedItemType.MESSAGE;
            typeBadge.setText(isMessage ? "MSG" : fileExtensionBadge(item));
            typeBadge.getStyleClass().setAll(isMessage ? "type-badge-msg" : "type-badge-file");

            titleLabel.setText(item.getTitle());
            metaLabel.setText(item.getSourceContext()
                    + " • " + item.getSenderName()
                    + " • " + TIMESTAMP_FORMAT.format(item.getOriginalTimestamp()));
            metaLabel.getStyleClass().setAll("text-meta");
            sizeLabel.setText(isMessage ? "Text" : formatBytes(item.getSizeBytes()));
            sizeLabel.getStyleClass().setAll("text-meta");

            rebuildActionsMenu(item, isMessage);
        }

        private void rebuildActionsMenu(SavedItem item, boolean isMessage) {
            actionsButton.getItems().clear();

            if (!isMessage) {
                CustomMenuItem copyLinkItem = new CustomMenuItem(newCopyLinkButton(item));
                copyLinkItem.setHideOnClick(false);
                actionsButton.getItems().add(copyLinkItem);

                MenuItem saveAs = new MenuItem("Save As...");
                saveAs.setOnAction(event -> saveFileAs(item));
                actionsButton.getItems().add(saveAs);
            } else {
                MenuItem copyText = new MenuItem("Copy Text");
                copyText.setOnAction(event -> copyMessageText(item));
                actionsButton.getItems().add(copyText);
            }

            actionsButton.getItems().add(new javafx.scene.control.SeparatorMenuItem());
            MenuItem remove = new MenuItem("Remove");
            remove.getStyleClass().add("menu-danger");
            remove.setOnAction(event -> removeItem(item));
            actionsButton.getItems().add(remove);
        }

        private static String fileExtensionBadge(SavedItem item) {
            String name = item.getOriginalName() != null ? item.getOriginalName() : item.getTitle();
            int dot = name == null ? -1 : name.lastIndexOf('.');
            if (dot > 0 && dot < name.length() - 1 && name.length() - dot <= 6) {
                return name.substring(dot + 1).toUpperCase(Locale.ROOT);
            }
            return "FILE";
        }
    }
}
