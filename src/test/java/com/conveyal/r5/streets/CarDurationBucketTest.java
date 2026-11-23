package com.conveyal.r5.streets;

import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.api.util.LegMode;
import com.conveyal.r5.profile.StreetMode;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class CarDurationBucketTest extends TurnTest {

    private int edge (int from, int to, int lengthMm, int outAngleBrads) {
        EdgeStore.Edge edge = streetLayer.edgeStore.addStreetPair(from, to, lengthMm, 1);
        edge.setFlag(EdgeStore.EdgeFlag.ALLOWS_CAR);
        edge.setSpeedKph(36);
        int index = edge.getEdgeIndex();
        streetLayer.edgeStore.inAngles.set(index / 2, (byte) 0);
        streetLayer.edgeStore.outAngles.set(index / 2, (byte) outAngleBrads);
        return index;
    }

    private StreetRouter router (int origin, int cutoff) {
        RegionalTask request = new RegionalTask();
        request.recordTimes = true;
        request.directModes = EnumSet.of(LegMode.CAR);
        request.accessModes = EnumSet.of(LegMode.CAR);
        StreetRouter router = new StreetRouter(streetLayer);
        router.profileRequest = request;
        router.streetMode = StreetMode.CAR;
        router.timeLimitSeconds = cutoff;
        router.setOrigin(origin);
        return router;
    }

    @Test
    void tiedParentsWithDifferentTurnCostsReplayTheHeap () {
        streetLayer = new StreetLayer();
        int origin = streetLayer.vertexStore.addVertex(47, 7);
        int junction = streetLayer.vertexStore.addVertex(47.001, 7);
        int deadEnd = streetLayer.vertexStore.addVertex(47.002, 7);
        int onward = streetLayer.vertexStore.addVertex(47.003, 7);
        int forbidden = streetLayer.vertexStore.addVertex(47.004, 7);
        edge(origin, deadEnd, 10000, 0);
        edge(origin, junction, 10000, 0);
        edge(origin, junction, 10000, 64);
        int shared = edge(junction, onward, 10000, 0);
        int prohibited = edge(onward, forbidden, 10000, 0);
        restrictTurn(false, shared, prohibited);
        streetLayer.buildEdgeLists();

        // The three equal heap keys are removed in first, last, middle order on Java 21. The FIFO buckets
        // process the cheap turn first, which would change the retained restricted state without a replay.
        StreetRouter heap = router(origin, 60);
        heap.route(false);
        assertEquals(32, heap.getStateAtEdge(shared).durationSeconds);
        assertNull(heap.getStateAtEdge(prohibited));

        StreetRouter bucket = router(origin, 60);
        assertNotNull(bucket.initialDurationBuckets());
        bucket.route(true);
        assertEquals(heap.getStateAtEdge(shared).durationSeconds, bucket.getStateAtEdge(shared).durationSeconds);
        assertNull(bucket.getStateAtEdge(prohibited));

        // The expensive arrival is exactly at the strict cutoff, so the cheap arrival wins in both queues.
        StreetRouter capped = router(origin, 32);
        capped.route(true);
        assertEquals(2, capped.getStateAtEdge(shared).durationSeconds);
    }

    @Test
    void zeroLengthAndCutoffKeepTheExistingStreetSemantics () {
        streetLayer = new StreetLayer();
        int origin = streetLayer.vertexStore.addVertex(47, 7);
        int middle = streetLayer.vertexStore.addVertex(47.001, 7);
        int last = streetLayer.vertexStore.addVertex(47.002, 7);
        int beyond = streetLayer.vertexStore.addVertex(47.003, 7);
        int zero = edge(origin, middle, 0, 0);
        int exact = edge(middle, last, 10000, 0);
        int large = edge(middle, beyond, 100000, 0);
        streetLayer.buildEdgeLists();

        StreetRouter router = router(origin, 2);
        assertNotNull(router.initialDurationBuckets());
        router.route(true);
        assertEquals(1, router.getStateAtEdge(zero).durationSeconds);
        assertNull(router.getStateAtEdge(exact));
        assertNull(router.getStateAtEdge(large));

        StreetRouter heapOnly = router(origin, 10801);
        assertNull(heapOnly.initialDurationBuckets());
        heapOnly.route(true);
        assertEquals(2, heapOnly.getStateAtEdge(exact).durationSeconds);
        assertEquals(11, heapOnly.getStateAtEdge(large).durationSeconds);
    }

    @Test
    void routingCopyKeepsItsInheritedHeapComparator () {
        streetLayer = new StreetLayer();
        int origin = streetLayer.vertexStore.addVertex(47, 7);
        int junction = streetLayer.vertexStore.addVertex(47.001, 7);
        int onward = streetLayer.vertexStore.addVertex(47.002, 7);
        int forbidden = streetLayer.vertexStore.addVertex(47.003, 7);
        int shortSlow = edge(origin, junction, 10000, 0);
        streetLayer.edgeStore.getCursor(shortSlow).setSpeedKph(3.6);
        edge(origin, junction, 20000, 0);
        int shared = edge(junction, onward, 10000, 0);
        restrictTurn(false, shared, edge(onward, forbidden, 10000, 0));
        streetLayer.buildEdgeLists();

        StreetRouter original = router(origin, 60);
        original.quantityToMinimize = StreetRouter.State.RoutingVariable.DISTANCE_MILLIMETERS;
        StreetRouter copy = original.shallowCopyForRouting();
        copy.quantityToMinimize = StreetRouter.State.RoutingVariable.DURATION_SECONDS;
        copy.setOrigin(origin);
        assertNull(copy.initialDurationBuckets());
        copy.route(true);
        assertEquals(11, copy.getStateAtEdge(shared).durationSeconds);
    }

    @Test
    void overflowingCostReplaysTheHeapBeforeApplyingTheCutoff () {
        streetLayer = new StreetLayer();
        int origin = streetLayer.vertexStore.addVertex(47, 7);
        int middle = streetLayer.vertexStore.addVertex(47.001, 7);
        int last = streetLayer.vertexStore.addVertex(47.002, 7);
        edge(origin, middle, 20000, 0);
        int zeroSpeed = edge(middle, last, 10000, 0);
        streetLayer.edgeStore.getCursor(zeroSpeed).setSpeedKph(0);
        streetLayer.buildEdgeLists();

        StreetRouter heap = router(origin, 60);
        heap.route(false);
        // A positive length divided by zero speed saturates at Integer.MAX_VALUE before addition.
        assertEquals(Integer.MIN_VALUE + 1, heap.getStateAtEdge(zeroSpeed).durationSeconds);
        StreetRouter bucket = router(origin, 60);
        assertNotNull(bucket.initialDurationBuckets());
        bucket.route(true);
        assertEquals(heap.getStateAtEdge(zeroSpeed).durationSeconds, bucket.getStateAtEdge(zeroSpeed).durationSeconds);
    }
}
