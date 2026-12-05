package com.conveyal.r5.profile;

import org.junit.jupiter.api.Test;

import static com.conveyal.r5.profile.FastRaptorWorker.UNREACHED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RaptorStateTest {
    @Test
    void sparseStatePreservesRoundTiesAndExpiresBothKindsOfLabels() {
        var access = new RaptorState(130, 600, true);
        var firstRide = new RaptorState(130, 600, true);
        var secondRide = new RaptorState(130, 600, true);
        access.departureTime = firstRide.departureTime = secondRide.departureTime = 600;
        firstRide.previous = access;
        secondRide.previous = firstRide;

        assertTrue(access.setTimeAtStop(5, 610, -1, -1, -1, true));
        assertTrue(firstRide.setTimeAtStop(80, 1140, 7, 5, 615, false));
        assertTrue(firstRide.setTimeAtStop(129, 1140, 8, 5, 615, false));
        assertTrue(firstRide.setTimeAtStop(129, 1080, -1, 80, -1, true));
        assertTrue(secondRide.setTimeAtStop(80, 1140, -1, 100, -1, true));

        secondRide.minMergePrevious();
        assertEquals(-1, secondRide.transferStop[80]);
        assertEquals(7, secondRide.previousPatterns[80]);
        assertEquals(1080, secondRide.bestTimes[129]);
        assertEquals(1140, secondRide.bestNonTransferTimes[129]);

        secondRide.setDepartureTime(540);
        assertEquals(UNREACHED, secondRide.bestTimes[80]);
        assertEquals(UNREACHED, secondRide.bestNonTransferTimes[80]);
        assertEquals(-1, secondRide.previousPatterns[80]);
        assertEquals(1080, secondRide.bestTimes[129]);
        assertEquals(UNREACHED, secondRide.bestNonTransferTimes[129]);
        assertEquals(80, secondRide.transferStop[129]);

        var copied = secondRide.copy();
        copied.setDepartureTime(480);
        assertEquals(UNREACHED, copied.bestTimes[129]);
        assertEquals(-1, copied.transferStop[129]);
        assertEquals(1080, secondRide.bestTimes[129]);
    }
}
