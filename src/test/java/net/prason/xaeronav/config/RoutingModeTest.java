package net.prason.xaeronav.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

class RoutingModeTest {

    @Test
    void autoPicksByThreadCount() {
        assertEquals(RoutingMode.LIGHT, RoutingMode.forThreads(1));
        assertEquals(RoutingMode.LIGHT, RoutingMode.forThreads(2));
        assertEquals(RoutingMode.BALANCED, RoutingMode.forThreads(3));
        assertEquals(RoutingMode.BALANCED, RoutingMode.forThreads(4));
        assertEquals(RoutingMode.QUALITY, RoutingMode.forThreads(5));
        assertEquals(RoutingMode.QUALITY, RoutingMode.forThreads(16));
    }

    @Test
    void explicitModesResolveToThemselves() {
        for (RoutingMode mode : RoutingMode.values()) {
            if (mode != RoutingMode.AUTO) {
                assertEquals(mode, mode.resolved());
            }
        }
        assertNotEquals(RoutingMode.AUTO, RoutingMode.AUTO.resolved());
    }
}
