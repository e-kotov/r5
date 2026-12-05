package com.conveyal.r5.profile;

import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.PointSet;
import com.conveyal.r5.analyst.TravelTimeReducer;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.streets.EgressCostTable;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.EnumSet;

import static com.conveyal.r5.profile.FastRaptorWorker.UNREACHED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class PerTargetPropagaterTest {

    @Test
    void laterStopCanImproveOnlyTheSlowerIteration () {
        GridLayout grid = new GridLayout(new Coordinate(136.5, -25.5), 3);
        grid.addHorizontalRoute(1, 15);
        TransportNetwork network = grid.generateNetwork();
        FreeFormPointSet target = new FreeFormPointSet(grid.getIntersectionLatLon(0, 1));

        RegionalTask task = new RegionalTask();
        task.fromTime = 7 * 3600;
        task.toTime = task.fromTime + 120;
        task.maxTripDurationMinutes = 15;
        task.walkSpeed = 1;
        task.percentiles = new int[] {50, 95};
        task.recordTimes = true;
        task.destinationPointSets = new PointSet[] {target};

        EgressCostTable egress = network.linkageCache.getLinkage(target, network.streetLayer, StreetMode.WALK)
                .getEgressCostTable();
        // Supply two known egress legs in millimeters, independent of street-linking geometry.
        int stopCount = network.transitLayer.getStopCount();
        List<int[]> egressByStop = new ArrayList<>(Collections.nCopies(stopCount, null));
        egressByStop.set(0, new int[] {0, 10_000});
        egressByStop.set(1, new int[] {0, 30_000});
        egress.stopToPointLinkageCostTables = egressByStop;

        int[][] stopTimes = new int[2][stopCount];
        for (int[] iteration : stopTimes) {
            Arrays.fill(iteration, UNREACHED);
        }
        // The first stop gets iteration 0 to the target in one minute. Only the next stop can
        // improve iteration 1, from the ten-minute direct trip to five minutes.
        stopTimes[0][0] = 50;
        stopTimes[1][1] = 270;
        PerTargetPropagater propagater = new PerTargetPropagater(target, network.streetLayer,
                EnumSet.of(StreetMode.WALK), task, stopTimes, new int[] {600});
        propagater.travelTimeReducer = new TravelTimeReducer(task, network);

        assertArrayEquals(new int[] {1, 5}, propagater.propagate().travelTimes.getTarget(0));
    }
}
