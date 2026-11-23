package com.stockvision.storage;

import java.util.function.Supplier;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public final class LifecycleTestSupport {
    private LifecycleTestSupport() { }

    public static MarketHistoryLifecycle activeLifecycle() {
        var state = mock(MarketHistoryLifecycle.class);
        when(state.phase(anyString())).thenReturn(MarketHistoryLifecycle.Phase.ACTIVE);
        when(state.withLock(anyString(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(state.withLocks(anyList(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(state.whenActive(anyString(), any())).thenAnswer(call -> {
            if (state.phase(call.getArgument(0)) != MarketHistoryLifecycle.Phase.ACTIVE) return false;
            call.<Runnable>getArgument(1).run();
            return true;
        });
        return state;
    }
}
