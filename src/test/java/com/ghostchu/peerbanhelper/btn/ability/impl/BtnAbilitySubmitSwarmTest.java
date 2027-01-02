package com.ghostchu.peerbanhelper.btn.ability.impl;

import com.ghostchu.peerbanhelper.databasent.service.MetadataService;
import com.ghostchu.peerbanhelper.module.impl.monitor.SwarmTrackingModule.TrackingStateChanged;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BtnAbilitySubmitSwarmTest {
    @Test
    void restartSchedulesOneTaskAndRejectsLateCursorWrites() {
        var config = new JsonObject();
        config.addProperty("interval", 1000);
        config.addProperty("random_initial_delay", 1);
        config.addProperty("endpoint", "/swarm");
        var metadata = mock(MetadataService.class);
        var ability = spy(new BtnAbilitySubmitSwarm(null, config, metadata, null));
        var scheduler = mock(ScheduledExecutorService.class);
        var future = mock(ScheduledFuture.class);
        var restarted = mock(ScheduledFuture.class);
        doReturn(scheduler).when(ability).getScheduler();
        doReturn(future, restarted).when(scheduler).scheduleWithFixedDelay(any(), eq(0L), eq(1000L), eq(TimeUnit.MILLISECONDS));
        ability.setTracking(false);
        verifyNoInteractions(scheduler);
        ability.onTrackingChanged(new TrackingStateChanged(true));
        ability.onTrackingChanged(new TrackingStateChanged(true));
        ability.onTrackingChanged(new TrackingStateChanged(false));
        verify(future).cancel(false);
        ability.onTrackingChanged(new TrackingStateChanged(true));
        verify(scheduler, times(2)).scheduleWithFixedDelay(any(), eq(0L), eq(1000L), eq(TimeUnit.MILLISECONDS));

        String key = "BtnAbilitySubmitSwarm.cursor";
        when(metadata.set(key, "200,2")).thenReturn(true);
        assertTrue(ability.setMemCursor(restarted, 200L, 2L));
        assertFalse(ability.setMemCursor(future, 100L, 1L));
        verify(metadata, only()).set(key, "200,2");
    }
}
