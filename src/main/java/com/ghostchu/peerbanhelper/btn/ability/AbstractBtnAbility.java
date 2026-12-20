package com.ghostchu.peerbanhelper.btn.ability;

import com.ghostchu.peerbanhelper.text.TranslationComponent;
import lombok.Getter;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

public abstract class AbstractBtnAbility implements BtnAbility {
    private boolean lastStatus;
    private long lastStatusAt;
    private TranslationComponent lastMessage;
    @Getter
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().name("BtnAbility-"+getClass().getName()+"-Scheduler-%d").factory());

    public void setLastStatus(boolean success, TranslationComponent lastMessage) {
        this.lastStatus = success;
        this.lastMessage = lastMessage;
        this.lastStatusAt = System.currentTimeMillis();
    }

    @Override
    public boolean lastStatus() {
        return lastStatus;
    }

    @Override
    public TranslationComponent lastMessage() {
        return lastMessage;
    }

    @Override
    public long lastStatusAt() {
        return lastStatusAt;
    }

    @Override
    public void unload() {
        scheduler.shutdown();
    }
}
