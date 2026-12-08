package com.ghostchu.peerbanhelper.configuration.pf4j.fixture;

import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import jakarta.annotation.PostConstruct;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/** Packaged into a test plugin JAR so its constructor runs under the real PF4J class loader. */
public class TimerModule extends AbstractFeatureModule {
    private final BiConsumer<String, ScheduledFuture<?>> observer;

    public TimerModule(BiConsumer<String, ScheduledFuture<?>> observer) {
        this.observer = observer;
        schedule("constructor");
    }

    @PostConstruct
    void initialize() {
        schedule("postConstruct");
    }

    @Override
    public void onEnable() {
        schedule("enable");
    }

    private void schedule(String stage) {
        var future = registerScheduledTask(() -> observer.accept(stage, null), 0, 1, TimeUnit.DAYS);
        observer.accept(stage, future);
    }

    @Override
    public String getName() {
        return "timer";
    }

    @Override
    public String getConfigName() {
        return "timer";
    }
}
