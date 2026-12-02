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

/// DOCUMENTATION OF UPSTREAM R5 BEHAVIOUR, NOT A SPECIFICATION. The percentile index formula in TravelTimeReducer is
/// unchanged from upstream R5 and is evaluated in floating point. With 100 iterations, percentile 7 maps to index 7
/// (the eighth smallest time) where the exact nearest rank is index 6. A destination reached below the cutoff on
/// exactly 7 of 100 iterations therefore does not count at the 7th percentile. These tests record that current
/// behaviour, in both the sorting reducer and the count-based step reducer, so that a deliberate change to the
/// formula is visible. If the formula is changed on purpose, change these expectations with it.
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
    public void upstreamFloatingPointRankAtSevenOfOneHundred () throws Exception {
        // Exact nearest rank would count this destination; upstream R5's index does not.
        assertEquals(0, accessibility(100, 7, 7)[0]);
        assertEquals(0, accessibility(100, 7, 7)[1]);
        assertEquals(1, accessibility(100, 7, 8)[0]);
        assertEquals(1, accessibility(100, 7, 8)[1]);
        // Percentile 8 at 100 iterations has no rounding excess: 8 of 100 is enough.
        assertEquals(1, accessibility(100, 8, 8)[0]);
        assertEquals(1, accessibility(100, 8, 8)[1]);
        // Percentile 7 at 120 iterations: 8.4 rounds up to rank 9 exactly as nearest rank does.
        assertEquals(0, accessibility(120, 7, 8)[0]);
        assertEquals(1, accessibility(120, 7, 9)[0]);
        assertEquals(1, accessibility(120, 7, 9)[1]);
    }
}
