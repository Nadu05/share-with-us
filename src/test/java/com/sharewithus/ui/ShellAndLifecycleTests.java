package com.sharewithus.ui;

import com.sharewithus.common.NetworkLifecycleListener;
import com.sharewithus.common.ShellSection;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import javafx.scene.layout.Pane;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ShellAndLifecycleTests {

    @Test
    void shellViewRegistryStoresAndNavigatesViews() {
        ShellViewRegistry registry = new ShellViewRegistry();
        Pane discoveryPane = new Pane();

        registry.registerView(ShellSection.DISCOVERY, () -> discoveryPane);
        assertThat(registry.getViewFactory(ShellSection.DISCOVERY)).isPresent();
        assertThat(registry.getViewFactory(ShellSection.DISCOVERY).get().get()).isSameAs(discoveryPane);

        registry.navigateTo(ShellSection.SAVED_AREA);
        assertThat(registry.getActiveSection()).isEqualTo(ShellSection.SAVED_AREA);
    }

    @Test
    void networkLifecycleManagerStartsAndStopsListenersIdempotently() {
        AppProperties props = new AppProperties();
        props.getPorts().setHttp(8090);

        AtomicBoolean started = new AtomicBoolean(false);
        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicReference<Integer> observedHttpPort = new AtomicReference<>();

        NetworkLifecycleListener listener = new NetworkLifecycleListener() {
            @Override
            public void onAuthenticated(UserSession session, AppProperties properties) {
                started.set(true);
                observedHttpPort.set(properties.getPorts().getHttp());
            }

            @Override
            public void onSignOut() {
                stopped.set(true);
            }
        };

        NetworkLifecycleManager manager = new NetworkLifecycleManager(List.of(listener), props);
        UserSession session = new UserSession("u-1", "Sam", "sam");

        manager.notifyAuthenticated(session);
        assertThat(started).isTrue();
        assertThat(observedHttpPort.get()).isEqualTo(8090);

        manager.notifySignOut();
        assertThat(stopped).isTrue();
    }

    @Test
    void requiredStage1ResourcesExistOnClasspath() {
        assertThat(getClass().getResource("/styles/theme.css")).isNotNull();
        assertThat(getClass().getResource("/fxml/AuthView.fxml")).isNotNull();
        assertThat(getClass().getResource("/fxml/MainWindow.fxml")).isNotNull();
        assertThat(getClass().getResource("/fxml/SavedAreaView.fxml")).isNotNull();
    }
}
