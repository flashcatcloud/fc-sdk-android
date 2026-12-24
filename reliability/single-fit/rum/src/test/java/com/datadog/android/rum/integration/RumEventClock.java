/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.integration;

import com.datadog.android.rum.internal.domain.Time;

import org.mockito.MockedConstruction;
import org.mockito.Mockito;

import java.util.concurrent.TimeUnit;

/**
 * StubSDKCore runs events synchronously. Intercept only the test thread's RUM timestamps,
 * including error completions which create their own Time instead of reading attributes.
 */
final class RumEventClock implements AutoCloseable {
    private final long startMillis = System.currentTimeMillis();
    private final long startNanos = System.nanoTime();
    private long elapsedMillis;
    private final MockedConstruction<Time> scope;

    RumEventClock() {
        scope = Mockito.mockConstruction(Time.class, (time, context) -> {
            // Freeze each event at creation, even when the view reads it after the clock advances.
            Mockito.when(time.getTimestamp()).thenReturn(startMillis + elapsedMillis);
            Mockito.when(time.getNanoTime()).thenReturn(startNanos + TimeUnit.MILLISECONDS.toNanos(elapsedMillis));
        });
    }

    void advanceBy(long millis) {
        elapsedMillis += millis;
    }

    @Override
    public void close() {
        scope.close();
    }
}
