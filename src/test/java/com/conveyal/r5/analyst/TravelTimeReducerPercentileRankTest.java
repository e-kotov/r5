package com.conveyal.r5.analyst;

import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.decay.StepDecayFunction;
import com.conveyal.r5.profile.FastRaptorWorker;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exact nearest-rank percentile indexing tests for both the sorting reducer and the count-based step reducer.
public class TravelTimeReducerPercentileRankTest {

    private static TravelTimeReducer reducer (int nIterations, int percentile) throws Exception {
        String csv = "lat,lon,id,count\n58.3,26.7,0,1\n58.31,26.71,1,0\n";
        PointSet points = FreeFormPointSet.fromCsv(
                () -> new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)), "lat", "lon", "id", "count");
        RegionalTask task = new RegionalTask();
        task.recordAccessibility = true;
        task.recordTimes = false;
        task.fromTime = 0;
        task.toTime = 60 * nIterations;
        task.percentiles = new int[] {percentile};
        task.cutoffsMinutes = new int[] {30};
        task.decayFunction = new StepDecayFunction();
        task.decayFunction.prepare();
        task.destinationPointSets = new PointSet[] {points};
        task.destinationPointSetKeys = new String[] {"opportunities"};
        TransportNetwork network = new TransportNetwork();
        network.transitLayer = new TransitLayer();
        network.transitLayer.hasFrequencies = false;
        return new TravelTimeReducer(task, network);
    }

    /// Accessibility at one percentile and a 30 minute cutoff when `below` of `n` iterations take 29 minutes and the
    /// rest are unreachable, through the sorting reducer and through the count-based step reducer.
    private static int[] accessibility (int n, int percentile, int below) throws Exception {
        int[] times = new int[n];
        Arrays.fill(times, FastRaptorWorker.UNREACHED);
        Arrays.fill(times, 0, below, 29 * 60);
        TravelTimeReducer sorted = reducer(n, percentile);
        sorted.extractTravelTimePercentilesAndRecord(0, times);
        TravelTimeReducer counted = reducer(n, percentile);
        counted.recordStepAccessibilityCounts(0, new int[] {below});
        return new int[] {sorted.finish().accessibility.getIntValues()[0][0][0],
                counted.finish().accessibility.getIntValues()[0][0][0]};
    }

    @Test
    public void exactIntegerCeilingRankParityInBothReducers () throws Exception {
        // At N=100, exact nearest rank for p in {7, 14, 28, 55, 56} is index p - 1 (requiring p iterations below cutoff).
        for (int p : new int[] {7, 14, 28, 55, 56}) {
            assertEquals(p - 1, TravelTimeReducer.findPercentileIndex(100, p));
            assertEquals(0, accessibility(100, p, p - 1)[0]);
            assertEquals(0, accessibility(100, p, p - 1)[1]);
            assertEquals(1, accessibility(100, p, p)[0]);
            assertEquals(1, accessibility(100, p, p)[1]);
        }
        // Percentile 8 at 100 iterations: 8 of 100 counts, 7 does not.
        assertEquals(0, accessibility(100, 8, 7)[0]);
        assertEquals(0, accessibility(100, 8, 7)[1]);
        assertEquals(1, accessibility(100, 8, 8)[0]);
        assertEquals(1, accessibility(100, 8, 8)[1]);
        // Percentile 7 at 120 iterations: ceil(8.4) = 9 -> index 8 (9 below counts, 8 does not).
        assertEquals(0, accessibility(120, 7, 8)[0]);
        assertEquals(0, accessibility(120, 7, 8)[1]);
        assertEquals(1, accessibility(120, 7, 9)[0]);
        assertEquals(1, accessibility(120, 7, 9)[1]);
    }

    @Test
    public void findPercentileIndexMatchesExactNearestRankSweep () {
        for (int n = 1; n <= 10_000; n++) {
            for (int p = 1; p <= 100; p++) {
                int idx = TravelTimeReducer.findPercentileIndex(n, p);
                long expected = ((long) p * n + 99L) / 100L - 1L;
                assertEquals(expected, idx, "Mismatch at N=" + n + ", p=" + p);
                long pn = (long) p * n;
                assertTrue(100L * idx < pn && pn <= 100L * (idx + 1),
                        "Nearest-rank inequality failed at N=" + n + ", p=" + p + ", idx=" + idx);
            }
        }
        assertEquals(Integer.MAX_VALUE - 1, TravelTimeReducer.findPercentileIndex(Integer.MAX_VALUE, 100));
        assertThrows(IllegalArgumentException.class, () -> TravelTimeReducer.findPercentileIndex(0, 50));
        assertThrows(IllegalArgumentException.class, () -> TravelTimeReducer.findPercentileIndex(100, 0));
        assertThrows(IllegalArgumentException.class, () -> TravelTimeReducer.findPercentileIndex(100, 101));
    }
}
