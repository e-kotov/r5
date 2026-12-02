package com.conveyal.r5.profile;

import com.conveyal.r5.streets.EgressCostTable;
import com.conveyal.r5.streets.StreetRouter;
import gnu.trove.map.TIntIntMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 *
 * Memory: the propagator obtains instances through {@link #admit}, which allocates any buffer growth and any missing
 * stop-major table only when both fit (see there); otherwise the caller falls back to the per-iteration propagation,
 * which gives the same results. A thread's buffers grow to the largest size admitted on that thread and are retained
 * for the thread's lifetime, counted against the budget while the thread is alive. Stop-major tables are retained as
 * long as their point-major cost table, which is held alongside them.
 */
public final class StepCutoffMaskPropagation {

    private static final AtomicLong maskOrigins = new AtomicLong();
    private static final AtomicLong maskTargets = new AtomicLong();
    private static final AtomicLong fallbackPropagations = new AtomicLong();
    private static final AtomicLong stopMajorBuilds = new AtomicLong();
    private static final AtomicLong stopsSorted = new AtomicLong();
    private static final AtomicLong egressLinksVisited = new AtomicLong();
    private static final AtomicLong memoryDenied = new AtomicLong();

    /**
     * Stop-major egress tables derived from transposed (point-major) cost tables, built once per table. The monitor
     * of this map also guards every change to a thread's buffers and the admission decision, so that the bytes
     * retained by all threads are counted consistently whatever the number of workers.
     */
    private static final Map<Object, StopMajorEgress> STOP_MAJOR = new WeakHashMap<>();

    /** The buffers of every live thread that has used this class. An entry disappears with its thread. */
    private static final Set<Scratch> LIVE_SCRATCH = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * Share of the maximum heap that may be retained by the mask path: the buffers of all threads and all cached
     * stop-major tables together.
     */
    static final double RETAINED_HEAP_SHARE = 0.25;

    /** For tests only: when non-negative, replaces the retained-byte budget derived from the maximum heap. */
    static volatile long retainedBudgetOverrideBytes = -1;

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Upper bound on the reusable mask buffer, in 64-bit words, set by the JVM array index limit only. */
    private static final long MAX_MASK_WORDS = Integer.MAX_VALUE - 64;

    /** Egress links of each stop as parallel arrays in increasing order of cost, then target. */
    public static final class StopMajorEgress {
        final int nStops;
        final int[] firstLink;
        final int[] target;
        final int[] cost;

        /** Bytes retained by a table with this many stops and links. */
        static long bytes (int nStops, long nLinks) {
            return 4L * (nStops + 1) + 8L * nLinks;
        }

        long bytes () {
            return 4L * ((long) firstLink.length + target.length + cost.length);
        }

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

        long bytes () {
            return 8L * masks.length + 8L * keys.length + 4L * sortedTimes.length + 8L * prefixes.length
                    + 4L * rank.length;
        }
    }

    /** A successful admission: the propagation for one origin and the stop-major form of each egress table. */
    public static final class Admission {
        public final StepCutoffMaskPropagation masks;
        private final StopMajorEgress[] egress;

        private Admission (StepCutoffMaskPropagation masks, StopMajorEgress[] egress) {
            this.masks = masks;
            this.egress = egress;
        }

        /** The stop-major form of the i-th table passed to admit. */
        public StopMajorEgress egress (int i) {
            return egress[i];
        }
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

    /**
     * Whether the mask and prefix buffers for this many iterations, targets and cutoffs stay within the JVM array index
     * limit. This says nothing about memory: whether the buffers fit in the heap is decided by {@link #admit}.
     */
    public static boolean supports (int nIterations, int nTargets, int nCutoffs) {
        long words = (nIterations + 63L) / 64;
        return nIterations > 0 && nCutoffs > 0 && words * nTargets * nCutoffs <= MAX_MASK_WORDS
                && (nIterations + 1L) * words <= MAX_MASK_WORDS;
    }

    /**
     * Allocates any buffer growth directly, without the memory check of {@link #admit}, and so can throw
     * OutOfMemoryError for large dimensions. The propagator obtains instances only through admit; direct use is
     * for tests.
     */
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
        synchronized (STOP_MAJOR) {
            LIVE_SCRATCH.add(scratch);
            // After admit() these buffers are already large enough and nothing is allocated here. Direct callers
            // (tests) allocate without the memory check.
            if (scratch.masks.length < maskWords) {
                scratch.masks = new long[maskWords];
                scratch.masksDirty = false;
            }
            if (scratch.keys.length < nIterations) {
                scratch.keys = new long[nIterations];
                scratch.sortedTimes = new int[nIterations];
                scratch.prefixes = new long[(nIterations + 1) * nWords];
            }
            if (scratch.rank.length < nCutoffs) scratch.rank = new int[nCutoffs];
        }
        if (scratch.masksDirty) {
            // An earlier origin on this thread did not finish, so its masks may not have been cleared.
            Arrays.fill(scratch.masks, 0L);
        }
        scratch.masksDirty = true;
    }

    /**
     * Admit the mask path for one origin on the calling thread, or return null when its arrays do not fit, in which
     * case nothing has been allocated and the caller must use the per-iteration propagation instead.
     *
     * Admission counts, in bytes: the growth of this thread's buffers (masks of nTargets * cutoffs * words longs,
     * sort keys, sorted times, prefix masks and ranks), each stop-major table that is not cached yet together with
     * its build temporaries, the buffers retained by every live thread and every cached stop-major table. The point-major
     * tables they are derived from are already allocated and so are part of the heap in use. It admits when the
     * retained total after this call stays within {@link #RETAINED_HEAP_SHARE} of the maximum heap and the new
     * allocations fit in the heap not currently in use. The check and the allocations happen under one lock, so
     * concurrent workers cannot together exceed the share. A thread whose buffers and tables already suffice is
     * admitted without any check, so the path does not depend on garbage collection timing in that case. The heap
     * in use includes garbage not yet collected, so the second check is conservative, and neither check can
     * exclude an OutOfMemoryError caused by allocations elsewhere in the process.
     *
     * @param tables the egress cost tables, in point-major (transposed) form, of the modes to propagate
     */
    public static Admission admit (
            int nIterations, int nTargets, int[] cutoffsSeconds, int maxTravelTimeSeconds, int nStops,
            List<EgressCostTable> tables
    ) {
        List<IntFunction<TIntIntMap>> costs = new ArrayList<>(tables.size());
        for (EgressCostTable table : tables) costs.add(table::getCostTableForPoint);
        return admit(nIterations, nTargets, cutoffsSeconds, maxTravelTimeSeconds, nStops, tables.toArray(), costs);
    }

    /** As above, with the cache key and point-major costs of each table given separately (for tests). */
    static Admission admit (
            int nIterations, int nTargets, int[] cutoffsSeconds, int maxTravelTimeSeconds, int nStops,
            Object[] tableKeys, List<IntFunction<TIntIntMap>> costsForTables
    ) {
        final int nCutoffs = cutoffsSeconds.length;
        if (!supports(nIterations, nTargets, nCutoffs)) return null;
        final long words = (nIterations + 63L) / 64;
        final long maskWords = (long) nTargets * nCutoffs * words;
        final long prefixWords = (nIterations + 1L) * words;
        final StopMajorEgress[] egress = new StopMajorEgress[tableKeys.length];
        synchronized (STOP_MAJOR) {
            final Scratch scratch = SCRATCH.get();
            LIVE_SCRATCH.add(scratch);
            final boolean growMasks = scratch.masks.length < maskWords;
            final boolean growSort = scratch.keys.length < nIterations;
            final boolean growRank = scratch.rank.length < nCutoffs;
            long growth = 0, released = 0;
            if (growMasks) {
                growth += 8 * maskWords;
                released += 8L * scratch.masks.length;
            }
            if (growSort) {
                growth += 12L * nIterations + 8 * prefixWords;
                released += 8L * scratch.keys.length + 4L * scratch.sortedTimes.length + 8L * scratch.prefixes.length;
            }
            if (growRank) {
                growth += 4L * nCutoffs;
                released += 4L * scratch.rank.length;
            }
            long tableBytes = 0, buildTemporary = 0;
            boolean[] build = new boolean[tableKeys.length];
            tables:
            for (int i = 0; i < tableKeys.length; i++) {
                for (int j = 0; j < i; j++) {
                    if (tableKeys[j] == tableKeys[i]) continue tables;
                }
                StopMajorEgress cached = STOP_MAJOR.get(tableKeys[i]);
                if (cached != null && cached.nStops == nStops) {
                    egress[i] = cached;
                    continue;
                }
                long links = countLinks(costsForTables.get(i), nTargets);
                build[i] = true;
                tableBytes += StopMajorEgress.bytes(nStops, links);
                if (cached != null) released += cached.bytes();
                // The per-stop cursor array and, at most, one sort key per link.
                buildTemporary = Math.max(buildTemporary, 4L * nStops + 8L * links);
            }
            if (growth + tableBytes > 0) {
                long retained = 0;
                for (Scratch s : LIVE_SCRATCH) retained += s.bytes();
                for (StopMajorEgress e : STOP_MAJOR.values()) retained += e.bytes();
                long retainedAfter = retained - released + growth + tableBytes;
                Runtime runtime = Runtime.getRuntime();
                long unused = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
                if (retainedAfter > retainedBudgetBytes() || growth + tableBytes + buildTemporary > unused) {
                    memoryDenied.incrementAndGet();
                    return null;
                }
                if (growMasks) {
                    scratch.masks = new long[(int) maskWords];
                    scratch.masksDirty = false;
                }
                if (growSort) {
                    scratch.keys = new long[nIterations];
                    scratch.sortedTimes = new int[nIterations];
                    scratch.prefixes = new long[(int) prefixWords];
                }
                if (growRank) scratch.rank = new int[nCutoffs];
                for (int i = 0; i < tableKeys.length; i++) {
                    if (!build[i]) continue;
                    egress[i] = new StopMajorEgress(nStops, nTargets, costsForTables.get(i));
                    STOP_MAJOR.put(tableKeys[i], egress[i]);
                    stopMajorBuilds.incrementAndGet();
                }
            }
            for (int i = 0; i < tableKeys.length; i++) {
                for (int j = 0; j < i && egress[i] == null; j++) {
                    if (tableKeys[j] == tableKeys[i]) egress[i] = egress[j];
                }
            }
        }
        return new Admission(
                new StepCutoffMaskPropagation(nIterations, nTargets, cutoffsSeconds, maxTravelTimeSeconds), egress);
    }

    private static long countLinks (IntFunction<TIntIntMap> costsForTarget, int nTargets) {
        long links = 0;
        for (int t = 0; t < nTargets; t++) {
            TIntIntMap costs = costsForTarget.apply(t);
            if (costs != null) links += costs.size();
        }
        return links;
    }

    static long retainedBudgetBytes () {
        long override = retainedBudgetOverrideBytes;
        return override >= 0 ? override : (long) (Runtime.getRuntime().maxMemory() * RETAINED_HEAP_SHARE);
    }

    /** Bytes currently retained by the buffers of all live threads and all cached stop-major tables. */
    static long retainedBytes () {
        synchronized (STOP_MAJOR) {
            long retained = 0;
            for (Scratch s : LIVE_SCRATCH) retained += s.bytes();
            for (StopMajorEgress e : STOP_MAJOR.values()) retained += e.bytes();
            return retained;
        }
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
                + ";stopsSorted=" + stopsSorted.get() + ";egressLinksVisited=" + egressLinksVisited.get()
                + ";memoryDenied=" + memoryDenied.get();
    }

    static void checkIterations (int nIterations, int expected) {
        checkState(nIterations == expected, "Number of times supplied must match the number of iterations in this search.");
    }
}
