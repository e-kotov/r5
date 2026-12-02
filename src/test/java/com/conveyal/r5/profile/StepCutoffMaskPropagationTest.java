package com.conveyal.r5.profile;

import com.conveyal.r5.streets.StreetRouter.State.RoutingVariable;
import gnu.trove.map.TIntIntMap;
import gnu.trove.map.hash.TIntIntHashMap;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/// Kernel checks of the step-cutoff mask propagation that use only its constructor, addTransit, countAndClear and
/// finish, compared against counts derived by hand from the per-iteration rule: an iteration reaches a target before
/// cutoff C when its time at a linked stop plus the egress time is strictly below both C and the maximum travel time.
public class StepCutoffMaskPropagationTest {

    private static final int UNREACHED = FastRaptorWorker.UNREACHED;
    private static final int MAX_SECONDS = 3600;
    private static final int[] CUTOFFS_SECONDS = {600, 1200, 1800};

    /// Egress links given as {target, stop, seconds} triples, all walking with durations.
    private static StepCutoffMaskPropagation.StopMajorEgress egress (int nStops, int nTargets, int[]... links) {
        TIntIntMap[] costs = new TIntIntMap[nTargets];
        for (int[] link : links) {
            if (costs[link[0]] == null) costs[link[0]] = new TIntIntHashMap();
            costs[link[0]].put(link[1], link[2]);
        }
        return new StepCutoffMaskPropagation.StopMajorEgress(nStops, nTargets, t -> costs[t]);
    }

    private static int[][] counts (StepCutoffMaskPropagation masks, int nTargets) {
        int[][] counts = new int[nTargets][CUTOFFS_SECONDS.length];
        for (int t = 0; t < nTargets; t++) masks.countAndClear(t, UNREACHED, counts[t]);
        masks.finish();
        return counts;
    }

    /// A stop that is not reached within the maximum travel time on any iteration may be represented by a null row,
    /// as the propagator's unreachable-stop pruning does. With a usable egress link from that stop and another
    /// reachable stop, the null row contributes nothing and the other stop is still counted.
    @Test
    public void nullRowOfStopUnreachableOnEveryIterationIsSkipped () {
        int n = 4, nStops = 3, nTargets = 2;
        int[][] timesToStop = new int[nStops][];
        timesToStop[0] = new int[] {100, 700, 1500, UNREACHED};
        timesToStop[1] = null; // reached on no iteration within the cap
        timesToStop[2] = new int[] {UNREACHED, UNREACHED, 500, 1000};
        // Target 0: stop 1 at 60 s (null row) and stop 0 at 60 s. Target 1: stop 1 at 60 s and stop 2 at 120 s.
        var links = egress(nStops, nTargets, new int[] {0, 1, 60}, new int[] {0, 0, 60},
                new int[] {1, 1, 60}, new int[] {1, 2, 120});
        StepCutoffMaskPropagation masks = new StepCutoffMaskPropagation(n, nTargets, CUTOFFS_SECONDS, MAX_SECONDS);
        masks.addTransit(timesToStop, links, RoutingVariable.DURATION_SECONDS, 1300, 1200, null);
        int[][] counts = counts(masks, nTargets);
        // Target 0 through stop 0: 160, 760, 1560 s. Target 1 through stop 2: 620, 1120 s.
        assertArrayEquals(new int[] {1, 2, 3}, counts[0]);
        assertArrayEquals(new int[] {0, 2, 2}, counts[1]);
    }

    /// An origin that was abandoned on this thread before finish() leaves bits in the reused mask buffer. The next
    /// origin must clear them. The abandoned origin reaches every target on every iteration and the replacement
    /// origin reaches far fewer, so any bit left over changes the replacement's counts.
    @Test
    public void abandonedOriginMasksAreClearedBeforeReuse () {
        int n = 70, nStops = 2, nTargets = 3; // two 64-bit words per mask
        var links = egress(nStops, nTargets, new int[] {0, 0, 30}, new int[] {1, 0, 300}, new int[] {2, 1, 30});
        int[][] everywhere = new int[nStops][n]; // all zero: every iteration reaches every linked target
        StepCutoffMaskPropagation abandoned = new StepCutoffMaskPropagation(n, nTargets, CUTOFFS_SECONDS, MAX_SECONDS);
        abandoned.addTransit(everywhere, links, RoutingVariable.DURATION_SECONDS, 1300, 1200, null);
        // No countAndClear and no finish for the abandoned origin.

        int[][] sparse = new int[nStops][n];
        for (int[] row : sparse) Arrays.fill(row, UNREACHED);
        sparse[0][3] = 400;   // target 0 at 430 s, target 1 at 700 s
        sparse[0][65] = 1000; // second word: target 0 at 1030 s, target 1 at 1300 s
        sparse[1][10] = 1700; // target 2 at 1730 s
        StepCutoffMaskPropagation masks = new StepCutoffMaskPropagation(n, nTargets, CUTOFFS_SECONDS, MAX_SECONDS);
        masks.addTransit(sparse, links, RoutingVariable.DURATION_SECONDS, 1300, 1200, null);
        int[][] counts = counts(masks, nTargets);
        assertArrayEquals(new int[] {1, 2, 2}, counts[0]);
        assertArrayEquals(new int[] {0, 1, 2}, counts[1]);
        assertArrayEquals(new int[] {0, 0, 1}, counts[2]);
    }
}
