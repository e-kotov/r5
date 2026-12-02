package com.conveyal.r5.profile;

import com.conveyal.r5.streets.EgressCostTable;
import com.conveyal.r5.streets.StreetRouter;
import gnu.trove.map.TIntIntMap;

import java.util.Arrays;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;

/**
 * Propagation for requests that only accumulate step-decay accessibility. Instead of computing a travel time for
 * every iteration at every target, this records for every target and cutoff the set of iterations that reach the
 * target in strictly less than the cutoff, as a bitmask with one bit per iteration.
 *
 * For a target, iteration i reaches it before cutoff C exactly when its non-transit time is below C, or some
 * linked stop s with egress time e has travelTimesToStop[s][i] + e strictly below both C and the maximum travel
 * time. With a stop's reached times sorted once per origin, the iterations reaching that stop in strictly less than
 * any number of seconds r are a prefix of that order, so they are retained as one prefix bitmask per rank. Every
 * egress link then costs one OR of a prefix bitmask per cutoff instead of a loop over all iterations. The links of
 * each stop are ordered by increasing egress cost, so the rank for each cutoff only moves down while they are
 * visited. A percentile at sorted index p is below cutoff C exactly when more than p iterations are below C, so the
 * popcount of each mask is all the reducer needs.
 *
 * Instances are used by one thread for one origin. The large buffers are reused per thread.
 */
public final class StepCutoffMaskPropagation {

    private static final AtomicLong maskOrigins = new AtomicLong();
    private static final AtomicLong maskTargets = new AtomicLong();
    private static final AtomicLong fallbackPropagations = new AtomicLong();
    private static final AtomicLong stopMajorBuilds = new AtomicLong();
    private static final AtomicLong stopsSorted = new AtomicLong();
    private static final AtomicLong egressLinksVisited = new AtomicLong();

    /** Stop-major egress tables derived from transposed (point-major) cost tables, built once per table. */
    private static final Map<EgressCostTable, StopMajorEgress> STOP_MAJOR = new WeakHashMap<>();

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Upper bound on the reusable mask buffer, in 64-bit words. */
    private static final long MAX_MASK_WORDS = Integer.MAX_VALUE - 64;

    /** Egress links of each stop as parallel arrays in increasing order of cost, then target. */
    public static final class StopMajorEgress {
        final int nStops;
        final int[] firstLink;
        final int[] target;
        final int[] cost;

        /**
         * @param costsForTarget for each target, the map from stop index to linkage cost, or null where none
         */
        public StopMajorEgress (int nStops, int nTargets, IntFunction<TIntIntMap> costsForTarget) {
            this.nStops = nStops;
            firstLink = new int[nStops + 1];
            for (int t = 0; t < nTargets; t++) {
                TIntIntMap costs = costsForTarget.apply(t);
                if (costs == null) continue;
                for (int stop : costs.keys()) {
                    checkArgument(stop >= 0 && stop < nStops, "Egress stop index out of range.");
                    firstLink[stop + 1]++;
                }
            }
            for (int s = 0; s < nStops; s++) firstLink[s + 1] += firstLink[s];
            target = new int[firstLink[nStops]];
            cost = new int[firstLink[nStops]];
            int[] next = Arrays.copyOf(firstLink, nStops);
            for (int t = 0; t < nTargets; t++) {
                TIntIntMap costs = costsForTarget.apply(t);
                if (costs == null) continue;
                final int targetIndex = t;
                costs.forEachEntry((stop, linkCost) -> {
                    checkArgument(linkCost >= 0, "Egress costs must be non-negative.");
                    int link = next[stop]++;
                    target[link] = targetIndex;
                    cost[link] = linkCost;
                    return true;
                });
            }
            long[] keys = new long[0];
            for (int s = 0; s < nStops; s++) {
                int from = firstLink[s], n = firstLink[s + 1] - from;
                if (n < 2) continue;
                if (keys.length < n) keys = new long[n];
                for (int i = 0; i < n; i++) keys[i] = ((long) cost[from + i] << 32) | target[from + i];
                Arrays.sort(keys, 0, n);
                for (int i = 0; i < n; i++) {
                    cost[from + i] = (int) (keys[i] >>> 32);
                    target[from + i] = (int) keys[i];
                }
            }
        }
    }

    private static final class Scratch {
        long[] masks = new long[0];
        boolean masksDirty = false;
        long[] keys = new long[0];
        int[] sortedTimes = new int[0];
        long[] prefixes = new long[0];
        int[] rank = new int[0];
    }

    private final int nIterations;
    private final int nWords;
    private final int nCutoffs;
    private final int nTargets;
    private final int[] cutoffsSeconds;
    /** Transit arrivals count toward a cutoff only when also strictly below the maximum travel time. */
    private final int[] transitLimitsSeconds;
    private final Scratch scratch;
    private long sortedHere = 0;
    private long visitedHere = 0;

    /** Whether the per-thread mask buffer for this many iterations, targets and cutoffs can be allocated. */
    public static boolean supports (int nIterations, int nTargets, int nCutoffs) {
        long words = (nIterations + 63L) / 64;
        return nIterations > 0 && nCutoffs > 0 && words * nTargets * nCutoffs <= MAX_MASK_WORDS
                && (nIterations + 1L) * words <= MAX_MASK_WORDS;
    }

    public StepCutoffMaskPropagation (int nIterations, int nTargets, int[] cutoffsSeconds, int maxTravelTimeSeconds) {
        checkArgument(supports(nIterations, nTargets, cutoffsSeconds.length));
        for (int c = 1; c < cutoffsSeconds.length; c++) {
            checkArgument(cutoffsSeconds[c] >= cutoffsSeconds[c - 1], "Cutoffs must be in ascending order.");
        }
        this.nIterations = nIterations;
        this.nWords = (nIterations + 63) / 64;
        this.nCutoffs = cutoffsSeconds.length;
        this.nTargets = nTargets;
        this.cutoffsSeconds = cutoffsSeconds.clone();
        this.transitLimitsSeconds = new int[nCutoffs];
        for (int c = 0; c < nCutoffs; c++) {
            transitLimitsSeconds[c] = Math.min(cutoffsSeconds[c], maxTravelTimeSeconds);
        }
        scratch = SCRATCH.get();
        int maskWords = nTargets * nCutoffs * nWords;
        if (scratch.masks.length < maskWords) {
            scratch.masks = new long[maskWords];
        } else if (scratch.masksDirty) {
            // An earlier origin on this thread did not finish, so its masks may not have been cleared.
            Arrays.fill(scratch.masks, 0L);
        }
        scratch.masksDirty = true;
        if (scratch.keys.length < nIterations) {
            scratch.keys = new long[nIterations];
            scratch.sortedTimes = new int[nIterations];
            scratch.prefixes = new long[(nIterations + 1) * nWords];
        }
        if (scratch.rank.length < nCutoffs) scratch.rank = new int[nCutoffs];
    }

    /** Return the stop-major form of a transposed egress cost table, deriving it on first use. */
    public static StopMajorEgress stopMajor (EgressCostTable table, int nStops, int nTargets) {
        synchronized (STOP_MAJOR) {
            StopMajorEgress egress = STOP_MAJOR.get(table);
            if (egress == null || egress.nStops != nStops) {
                egress = new StopMajorEgress(nStops, nTargets, table::getCostTableForPoint);
                STOP_MAJOR.put(table, egress);
                stopMajorBuilds.incrementAndGet();
            }
            return egress;
        }
    }

    /**
     * Add the iterations reaching each target through transit and one egress mode.
     *
     * @param travelTimesToStop for each stop, the travel time in seconds for each iteration
     * @param egressLimitSeconds egress legs must take strictly less than this, excluding any pickup delay
     * @param stopDelaysSeconds per-stop pickup delay, negative where egress is not allowed, or null
     */
    public void addTransit (
            int[][] travelTimesToStop,
            StopMajorEgress egress,
            StreetRouter.State.RoutingVariable unit,
            int speedMillimetersPerSecond,
            int egressLimitSeconds,
            int[] stopDelaysSeconds
    ) {
        final boolean distance;
        if (unit == StreetRouter.State.RoutingVariable.DISTANCE_MILLIMETERS) {
            distance = true;
        } else if (unit == StreetRouter.State.RoutingVariable.DURATION_SECONDS) {
            distance = false;
        } else {
            if (egress.firstLink[egress.nStops] > 0) {
                throw new UnsupportedOperationException("Linkage costs have an unknown unit.");
            }
            return;
        }
        final int nStops = Math.min(egress.nStops, travelTimesToStop.length);
        final int maxLimit = transitLimitsSeconds[nCutoffs - 1];
        final int lastCutoff = nCutoffs - 1;
        final int words = nWords;
        final int targetStride = nCutoffs * words;
        final long[] masks = scratch.masks;
        final long[] keys = scratch.keys;
        final int[] sortedTimes = scratch.sortedTimes;
        final long[] prefixes = scratch.prefixes;
        final int[] rank = scratch.rank;
        final int[] linkTarget = egress.target;
        final int[] linkCost = egress.cost;
        for (int stop = 0; stop < nStops; stop++) {
            final int firstLink = egress.firstLink[stop];
            final int endLink = egress.firstLink[stop + 1];
            if (firstLink == endLink) continue;
            int delay = 0;
            if (stopDelaysSeconds != null) {
                delay = stopDelaysSeconds[stop];
                // Pickup for this mode is not allowed at this stop.
                if (delay < 0) continue;
            }
            int minEgress = distance ? linkCost[firstLink] / speedMillimetersPerSecond : linkCost[firstLink];
            if (minEgress >= egressLimitSeconds) continue;
            // A time must be strictly below this bound to qualify through any link of this stop.
            final int bound = maxLimit - (minEgress + delay);
            if (bound <= 0) continue;
            final int[] times = travelTimesToStop[stop];
            // A stop that is not reached within the maximum travel time on any iteration may be given as a null row.
            // No iteration can reach a target through it.
            if (times == null) continue;
            int m = 0;
            for (int i = 0; i < nIterations; i++) {
                int t = times[i];
                if (t < bound) keys[m++] = ((long) t << 32) | i;
            }
            if (m == 0) continue;
            sortedHere++;
            Arrays.sort(keys, 0, m);
            Arrays.fill(prefixes, 0, words, 0L);
            for (int k = 0; k < m; k++) {
                int iteration = (int) keys[k];
                sortedTimes[k] = (int) (keys[k] >>> 32);
                int from = k * words, to = from + words;
                System.arraycopy(prefixes, from, prefixes, to, words);
                prefixes[to + (iteration >>> 6)] |= 1L << iteration;
            }
            Arrays.fill(rank, 0, nCutoffs, m);
            for (int link = firstLink; link < endLink; link++) {
                int egressSeconds = distance ? linkCost[link] / speedMillimetersPerSecond : linkCost[link];
                // Links are in increasing cost order, so no later link of this stop is within the limit either.
                if (egressSeconds >= egressLimitSeconds) break;
                egressSeconds += delay;
                visitedHere++;
                final int maskBase = linkTarget[link] * targetStride;
                int c = lastCutoff;
                for (; c >= 0; c--) {
                    final int threshold = transitLimitsSeconds[c] - egressSeconds;
                    int k = rank[c];
                    while (k > 0 && sortedTimes[k - 1] >= threshold) k--;
                    rank[c] = k;
                    if (k == 0) break;
                    final int p = k * words, q = maskBase + c * words;
                    for (int w = 0; w < words; w++) masks[q + w] |= prefixes[p + w];
                }
                // Nothing reaches the largest cutoff through this link, nor through any costlier link of the stop.
                if (c == lastCutoff) break;
            }
        }
    }

    /**
     * Count the iterations below each cutoff at one target and clear its masks.
     *
     * @param nonTransitSeconds the travel time without transit, identical for all iterations
     */
    public void countAndClear (int target, int nonTransitSeconds, int[] iterationsBelowCutoffs) {
        checkArgument(nonTransitSeconds >= 0, "Travel times must be positive.");
        final long[] masks = scratch.masks;
        int q = target * nCutoffs * nWords;
        for (int c = 0; c < nCutoffs; c++) {
            int count = 0;
            for (int w = 0; w < nWords; w++, q++) {
                count += Long.bitCount(masks[q]);
                masks[q] = 0L;
            }
            iterationsBelowCutoffs[c] = nonTransitSeconds < cutoffsSeconds[c] ? nIterations : count;
        }
    }

    /** Record that one origin has been completed and every target's masks have been counted and cleared. */
    public void finish () {
        scratch.masksDirty = false;
        maskOrigins.incrementAndGet();
        maskTargets.addAndGet(nTargets);
        stopsSorted.addAndGet(sortedHere);
        egressLinksVisited.addAndGet(visitedHere);
    }

    public static void countFallback () {
        fallbackPropagations.incrementAndGet();
    }

    public static String counters () {
        return "maskOrigins=" + maskOrigins.get() + ";maskTargets=" + maskTargets.get()
                + ";fallbackPropagations=" + fallbackPropagations.get() + ";stopMajorBuilds=" + stopMajorBuilds.get()
                + ";stopsSorted=" + stopsSorted.get() + ";egressLinksVisited=" + egressLinksVisited.get();
    }

    static void checkIterations (int nIterations, int expected) {
        checkState(nIterations == expected, "Number of times supplied must match the number of iterations in this search.");
    }
}
