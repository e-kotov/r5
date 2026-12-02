package com.conveyal.r5.profile;

import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.Grid;
import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.WebMercatorExtents;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.analyst.network.GridOpportunities;
import com.conveyal.r5.transit.TransportNetwork;
import gnu.trove.map.TIntIntMap;
import gnu.trove.map.hash.TIntIntHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.conveyal.r5.analyst.WebMercatorExtents.DEFAULT_ZOOM;
import static com.conveyal.r5.analyst.network.SimpsonDesertTests.SIMPSON_DESERT_CORNER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Memory admission of the step-cutoff mask path: the budget is shared by all worker threads and includes the
/// stop-major tables, and a denied propagation gives the same accessibility through the per-iteration path.
public class StepCutoffMaskAdmissionTest {

    private static final int[] CUTOFFS = {900, 1800, 2700, 3600, 5400, 7200};

    @AfterEach
    void resetBudget () {
        StepCutoffMaskPropagation.retainedBudgetOverrideBytes = -1;
    }

    private static long counter (String name) {
        Matcher m = Pattern.compile("\\b" + name + "=(\\d+)").matcher(StepCutoffMaskPropagation.counters());
        assertTrue(m.find(), name);
        return Long.parseLong(m.group(1));
    }

    /// Bytes of the buffers a thread allocates for this many iterations, targets and cutoffs.
    private static long threadBytes (int n, int nTargets, int nCutoffs) {
        long words = (n + 63) / 64;
        return 8L * nTargets * nCutoffs * words + 12L * n + 8L * (n + 1) * words + 4L * nCutoffs;
    }

    /// Run on a new thread, so its buffers start empty, and wait for it.
    private static <T> T onNewThread (Supplier<T> task) throws InterruptedException {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                result.set(task.get());
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.start();
        thread.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        return result.get();
    }

    /// Four workers ask for buffers at the same time while the budget holds only two of them. Each keeps its buffers
    /// until all have asked, as worker threads do. Exactly two are admitted and two are recorded as denied.
    @Test
    public void workersShareOneBudget () throws Exception {
        final int n = 120, nTargets = 80_000, workers = 4;
        final long perThread = threadBytes(n, nTargets, CUTOFFS.length);
        final CountDownLatch asked = new CountDownLatch(workers), release = new CountDownLatch(1);
        final List<Boolean> admitted = new ArrayList<>();
        final List<Thread> threads = new ArrayList<>();
        long deniedBefore = counter("memoryDenied");
        // Buffers of threads that have ended are counted until collected; collect them now so the baseline holds.
        System.gc();
        StepCutoffMaskPropagation.retainedBudgetOverrideBytes =
                StepCutoffMaskPropagation.retainedBytes() + 2 * perThread + perThread / 2;
        for (int w = 0; w < workers; w++) {
            Thread thread = new Thread(() -> {
                var admission = StepCutoffMaskPropagation.admit(n, nTargets, CUTOFFS, 7200, 10, new Object[0], List.of());
                synchronized (admitted) {
                    admitted.add(admission != null);
                }
                asked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            threads.add(thread);
            thread.start();
        }
        asked.await();
        long nAdmitted = admitted.stream().filter(a -> a).count();
        release.countDown();
        for (Thread thread : threads) thread.join();
        assertEquals(2, nAdmitted, "admitted " + admitted);
        assertEquals(2, counter("memoryDenied") - deniedBefore);
    }

    /// A stop-major table that is not cached is counted before it is built. The same thread is later admitted with
    /// the cached table and its existing buffers even with a zero budget, since nothing new is allocated.
    @Test
    public void stopMajorTableIsCountedBeforeBuilding () throws Exception {
        final int n = 64, nTargets = 5000, nStops = 400;
        final Object key = new Object();
        final TIntIntMap[] costs = new TIntIntMap[nTargets];
        long links = 0;
        for (int t = 0; t < nTargets; t++) {
            costs[t] = new TIntIntHashMap();
            for (int k = 0; k < 6; k++) costs[t].put((t * 7 + k * 13) % nStops, 60 + k * 30);
            links += costs[t].size();
        }
        final List<IntFunction<TIntIntMap>> costList = List.of(t -> costs[t]);
        final long tableBytes = 4L * (nStops + 1) + 8L * links;
        final long scratch = threadBytes(n, nTargets, CUTOFFS.length);
        long builds = counter("stopMajorBuilds");
        System.gc();
        onNewThread(() -> {
            long retained = StepCutoffMaskPropagation.retainedBytes();
            StepCutoffMaskPropagation.retainedBudgetOverrideBytes = retained + scratch + tableBytes - 1;
            assertNull(StepCutoffMaskPropagation.admit(n, nTargets, CUTOFFS, 7200, nStops, new Object[] {key}, costList));
            assertEquals(builds, counter("stopMajorBuilds"));
            StepCutoffMaskPropagation.retainedBudgetOverrideBytes = retained + scratch + tableBytes;
            var first = StepCutoffMaskPropagation.admit(n, nTargets, CUTOFFS, 7200, nStops, new Object[] {key}, costList);
            assertNotNull(first);
            first.masks.finish();
            assertEquals(builds + 1, counter("stopMajorBuilds"));
            StepCutoffMaskPropagation.retainedBudgetOverrideBytes = 0;
            var second = StepCutoffMaskPropagation.admit(n, nTargets, CUTOFFS, 7200, nStops, new Object[] {key}, costList);
            assertNotNull(second);
            assertTrue(second.egress(0) == first.egress(0));
            second.masks.finish();
            assertEquals(builds + 1, counter("stopMajorBuilds"));
            return null;
        });
    }

    /// Regional step-accessibility tasks on a scheduled grid network give bitwise identical accessibility through the
    /// mask path and, with admission denied, through the per-iteration path. Window lengths of 100 and 130 minutes
    /// give 100 iterations (including the percentiles whose floating-point rank differs from the exact nearest rank)
    /// and three 64-bit mask words.
    @Test
    public void maskAndDeniedPathsAgreeOnGridNetwork () throws Exception {
        GridLayout gridLayout = new GridLayout(SIMPSON_DESERT_CORNER, 40);
        for (int i = 5; i <= 35; i += 10) {
            gridLayout.addHorizontalRoute(i, 10);
            gridLayout.addVerticalRoute(i, 10);
        }
        TransportNetwork network = gridLayout.generateNetwork();
        WebMercatorExtents extents = WebMercatorExtents.forWgsEnvelope(gridLayout.gridEnvelope(), DEFAULT_ZOOM);
        FreeFormPointSet points = GridOpportunities.freeformPointSet(gridLayout);
        Grid grid = GridOpportunities.makeGrid(extents, points);
        int[][] origins = {{15, 15}, {5, 30}, {33, 8}};
        int compared = 0;
        boolean partial = false;
        for (int window : new int[] {100, 130}) {
            for (int[] origin : origins) {
                RegionalTask task = gridLayout.newTaskBuilder().weekdayMorningPeak()
                        .setOrigin(origin[0], origin[1]).recordAccessibility()
                        .cutoffsMinutes(0, 10, 20, 30, 45, 60, 90, 120).griddedDestinations(grid).buildRegional();
                task.fromTime = 7 * 3600;
                task.toTime = task.fromTime + window * 60;
                task.recordTimes = false;
                task.recordTravelTimeHistograms = false;
                task.percentiles = new int[] {7, 14, 50, 55, 90};

                long masksBefore = counter("maskOrigins");
                double[][][] viaMasks = accessibility(new TravelTimeComputer(task, network).computeTravelTimes());
                assertEquals(masksBefore + 1, counter("maskOrigins"), "expected the mask path");

                long deniedBefore = counter("memoryDenied"), fallbackBefore = counter("fallbackPropagations");
                StepCutoffMaskPropagation.retainedBudgetOverrideBytes = 0;
                OneOriginResult denied = onNewThread(() -> new TravelTimeComputer(task, network).computeTravelTimes());
                StepCutoffMaskPropagation.retainedBudgetOverrideBytes = -1;
                assertEquals(deniedBefore + 1, counter("memoryDenied"));
                assertEquals(fallbackBefore + 1, counter("fallbackPropagations"));
                double[][][] viaLoop = accessibility(denied);

                for (int d = 0; d < viaMasks.length; d++) for (int p = 0; p < viaMasks[d].length; p++) {
                    for (int c = 0; c < viaMasks[d][p].length; c++) {
                        assertEquals(Double.doubleToRawLongBits(viaLoop[d][p][c]),
                                Double.doubleToRawLongBits(viaMasks[d][p][c]),
                                "window " + window + " percentile index " + p + " cutoff index " + c);
                        double v = viaMasks[d][p][c];
                        if (v > 0 && v < points.sumTotalOpportunities()) partial = true;
                        compared++;
                    }
                }
            }
        }
        assertEquals(2 * 3 * 5 * 8, compared);
        assertTrue(partial, "Expected some cutoff to reach some but not all opportunities.");
    }

    private static double[][][] accessibility (OneOriginResult result) throws Exception {
        var field = result.accessibility.getClass().getDeclaredField("cumulativeOpportunities");
        field.setAccessible(true);
        return (double[][][]) field.get(result.accessibility);
    }
}
