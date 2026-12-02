package com.conveyal.r5.profile;

import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.analyst.Grid;
import com.conveyal.r5.analyst.PointSet;
import com.conveyal.r5.analyst.TravelTimeReducer;
import com.conveyal.r5.analyst.WebMercatorExtents;
import com.conveyal.r5.analyst.WebMercatorGridPointSet;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.decay.StepDecayFunction;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TransportNetwork;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.HexFormat;

/// Run in a separate JVM by StepCutoffMaskHeapTest, so that the maximum heap can be chosen. Propagates one origin with
/// step-decay accessibility to a WIDTH x HEIGHT grid of targets over N iterations and six cutoffs through
/// PerTargetPropagater.propagate(), then prints the path counters and a hash of the accessibility values.
/// There are no egress modes, so only the non-transit times reach the targets. Uses only API that predates the
/// memory admission of the mask path. Usage: WIDTH HEIGHT N [LEAVE_UNUSED_MIB]. With LEAVE_UNUSED_MIB, after the inputs
/// are built, 16 KiB arrays standing for the other data a worker's heap holds are kept live until only that much of
/// the maximum heap is left unused; BALLAST_OK is printed once they are in place.
public class StepCutoffMaskHeapProbe {

    public static void main (String[] args) throws Exception {
        int width = Integer.parseInt(args[0]), height = Integer.parseInt(args[1]), n = Integer.parseInt(args[2]);
        int nTargets = width * height;
        WebMercatorExtents extents = new WebMercatorExtents(0, 0, width, height, WebMercatorExtents.DEFAULT_ZOOM);
        Grid opportunities = new Grid(extents);
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) opportunities.grid[x][y] = (x * 31 + y * 17) % 7;
        }
        RegionalTask task = new RegionalTask();
        task.recordAccessibility = true;
        task.recordTimes = false;
        task.fromTime = 0;
        task.toTime = 60 * n;
        task.maxTripDurationMinutes = 120;
        task.percentiles = new int[] {10, 25, 50, 75, 90};
        task.cutoffsMinutes = new int[] {15, 30, 45, 60, 90, 120};
        task.decayFunction = new StepDecayFunction();
        task.decayFunction.prepare();
        task.destinationPointSets = new PointSet[] {opportunities};
        task.destinationPointSetKeys = new String[] {"opportunities"};
        TransportNetwork network = new TransportNetwork();
        network.transitLayer = new TransitLayer();
        network.transitLayer.hasFrequencies = false;

        int nStops = 3;
        int[][] timesToStopsForIteration = new int[n][nStops];
        for (int[] row : timesToStopsForIteration) java.util.Arrays.fill(row, FastRaptorWorker.UNREACHED);
        int[] nonTransit = new int[nTargets];
        for (int t = 0; t < nTargets; t++) {
            nonTransit[t] = t % 5 == 0 ? FastRaptorWorker.UNREACHED : (int) ((t * 7919L) % 8000);
        }
        PerTargetPropagater propagater = new PerTargetPropagater(new WebMercatorGridPointSet(extents), null,
                EnumSet.noneOf(StreetMode.class), task, timesToStopsForIteration, nonTransit);
        propagater.travelTimeReducer = new TravelTimeReducer(task, network);
        byte[][] ballast = new byte[0][];
        int leaveUnusedMib = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        if (leaveUnusedMib > 0) {
            Runtime runtime = Runtime.getRuntime();
            System.gc();
            long fill = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()) - leaveUnusedMib * 1048576L;
            ballast = new byte[(int) Math.max(0, fill / (16 * 1024))][];
            for (int i = 0; i < ballast.length; i++) ballast[i] = new byte[16 * 1024];
            System.out.println("BALLAST_OK arrays=" + ballast.length + " unused="
                    + (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())));
        }
        OneOriginResult result = propagater.propagate();

        var field = result.accessibility.getClass().getDeclaredField("cumulativeOpportunities");
        field.setAccessible(true);
        double[][][] values = (double[][][]) field.get(result.accessibility);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        double total = 0;
        for (double[][] d : values) for (double[] p : d) for (double v : p) {
            digest.update(ByteBuffer.allocate(8).putLong(Double.doubleToRawLongBits(v)).array());
            total += v;
        }
        System.out.println("ACCESSIBILITY sha256=" + HexFormat.of().formatHex(digest.digest()) + " total=" + total);
        System.out.println("COUNTERS " + PerTargetPropagater.stepCutoffMaskCounters());
        System.out.println("MAX_HEAP " + Runtime.getRuntime().maxMemory() + " BALLAST_ARRAYS " + ballast.length);
    }
}
