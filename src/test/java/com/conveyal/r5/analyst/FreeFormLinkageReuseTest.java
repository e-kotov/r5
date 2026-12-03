package com.conveyal.r5.analyst;

import com.conveyal.gtfs.model.Route;
import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.analyst.network.SimpsonDesertTests;
import com.conveyal.r5.analyst.scenario.AddTrips;
import com.conveyal.r5.analyst.scenario.Scenario;
import com.conveyal.r5.analyst.scenario.StopSpec;
import com.conveyal.r5.kryo.KryoNetworkSerializer;
import com.conveyal.r5.profile.StreetMode;
import com.conveyal.r5.streets.EgressCostTable;
import com.conveyal.r5.streets.LinkedPointSet;
import com.conveyal.r5.streets.OnDemandEgressTable;
import com.conveyal.r5.streets.PointSetTimes;
import com.conveyal.r5.streets.StreetLayer;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.conveyal.r5.streets.VertexStore.fixedDegreesToFloating;
import static com.conveyal.r5.streets.VertexStore.floatingDegreesToFixed;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for FreeFormPointSet spatial indexing and coordinate-keyed LinkageCache reuse across
 * plain and scenario networks.
 */
public class FreeFormLinkageReuseTest {

    private static GridLayout makeGridLayout () {
        GridLayout layout = new GridLayout(SimpsonDesertTests.SIMPSON_DESERT_CORNER, 14);
        layout.addHorizontalRoute(4, 15);
        layout.addVerticalRoute(6, 15);
        return layout;
    }

    private static Coordinate[] sampleCoordinates (GridLayout layout) {
        List<Coordinate> coords = new ArrayList<>();
        for (int x = 2; x <= 11; x += 2) {
            for (int y = 2; y <= 10; y += 2) {
                coords.add(layout.getPointLatLon(x + 0.25, y + 0.25));
            }
        }
        return coords.toArray(new Coordinate[0]);
    }

    private static FreeFormPointSet streamPointSet (Coordinate[] coords, String idPrefix, double[] counts)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(coords.length);
        for (int i = 0; i < coords.length; i++) {
            out.writeUTF(idPrefix + i);
        }
        for (Coordinate c : coords) {
            out.writeDouble(c.y);
        }
        for (Coordinate c : coords) {
            out.writeDouble(c.x);
        }
        for (double count : counts) {
            out.writeDouble(count);
        }
        out.close();
        return new FreeFormPointSet(new ByteArrayInputStream(bytes.toByteArray()));
    }

    private static FreeFormPointSet csvPointSet (Coordinate[] coords, String idPrefix, double[] counts)
            throws IOException {
        StringBuilder sb = new StringBuilder("id,lat,lon,count\n");
        for (int i = 0; i < coords.length; i++) {
            sb.append(idPrefix).append(i).append(',')
                    .append(Double.toString(coords[i].y)).append(',')
                    .append(Double.toString(coords[i].x)).append(',')
                    .append(Double.toString(counts[i])).append('\n');
        }
        byte[] csvBytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        return FreeFormPointSet.fromCsv(() -> new ByteArrayInputStream(csvBytes), "lat", "lon", "id", "count");
    }

    private static double[] unitCounts (int n) {
        double[] counts = new double[n];
        Arrays.fill(counts, 1.0);
        return counts;
    }

    private static Scenario emptyScenario () {
        return new Scenario();
    }

    private static Scenario streetSplittingScenario (GridLayout layout) {
        AddTrips addTrips = new AddTrips();
        addTrips.bidirectional = true;
        Coordinate c0 = layout.getPointLatLon(3, 5.5);
        Coordinate c1 = layout.getPointLatLon(7, 5.5);
        Coordinate c2 = layout.getPointLatLon(11, 5.5);
        addTrips.stops = Arrays.asList(
                new StopSpec(c0.x, c0.y),
                new StopSpec(c1.x, c1.y),
                new StopSpec(c2.x, c2.y)
        );
        addTrips.mode = Route.BUS;
        AddTrips.PatternTimetable tt = new AddTrips.PatternTimetable();
        tt.headwaySecs = 900;
        tt.monday = tt.tuesday = tt.wednesday = tt.thursday = tt.friday = true;
        tt.hopTimes = new int[] { 90, 90 };
        tt.dwellTimes = new int[] { 0, 15, 0 };
        tt.startTime = 6 * 3600;
        tt.endTime = 10 * 3600;
        addTrips.frequencies = List.of(tt);
        Scenario scenario = new Scenario();
        scenario.modifications = new ArrayList<>(List.of(addTrips));
        return scenario;
    }

    private static LinkedPointSet requestAndTranspose (TransportNetwork net, FreeFormPointSet ps, StreetMode mode) {
        LinkedPointSet linkage = net.linkageCache.getLinkage(ps, net.streetLayer, mode);
        linkage.getEgressCostTable().destructivelyTransposeForPropagationAsNeeded();
        return linkage;
    }

    private static LinkedPointSet uncachedReference (TransportNetwork net, FreeFormPointSet ps, StreetMode mode) {
        StreetLayer sl = net.streetLayer;
        LinkedPointSet base = sl.isScenarioCopy()
                ? new LinkedPointSet(ps, sl.baseStreetLayer, mode, null)
                : null;
        LinkedPointSet linkage = new LinkedPointSet(ps, sl, mode, base);
        linkage.getEgressCostTable().destructivelyTransposeForPropagationAsNeeded();
        return linkage;
    }

    private static void assertLinkageAndTablesEqual (LinkedPointSet expected, LinkedPointSet actual) {
        assertArrayEquals(expected.edges, actual.edges);
        assertArrayEquals(expected.distancesToEdge_mm, actual.distancesToEdge_mm);
        assertArrayEquals(expected.distances0_mm, actual.distances0_mm);
        assertArrayEquals(expected.distances1_mm, actual.distances1_mm);
        EgressCostTable etExpected = expected.getEgressCostTable();
        EgressCostTable etActual = actual.getEgressCostTable();
        assertEquals(etExpected.linkageCostUnit, etActual.linkageCostUnit);
        if (etExpected.stopToPointLinkageCostTables != null || etActual.stopToPointLinkageCostTables != null) {
            assertNotNull(etExpected.stopToPointLinkageCostTables);
            assertNotNull(etActual.stopToPointLinkageCostTables);
            assertEquals(etExpected.stopToPointLinkageCostTables.size(), etActual.stopToPointLinkageCostTables.size());
            for (int s = 0; s < etExpected.stopToPointLinkageCostTables.size(); s++) {
                assertArrayEquals(
                        etExpected.stopToPointLinkageCostTables.get(s),
                        etActual.stopToPointLinkageCostTables.get(s)
                );
            }
        } else {
            for (int p = 0; p < actual.size(); p++) {
                assertEquals(etExpected.getCostTableForPoint(p), etActual.getCostTableForPoint(p));
            }
        }
    }

    @Test
    public void spatialIndexMatchesLinearScan () {
        Random rng = new Random(42L);
        int n = 400;
        Coordinate[] coords = new Coordinate[n + 4];
        for (int i = 0; i < n; i++) {
            coords[i] = new Coordinate(136.5 + rng.nextDouble() * 0.1, -25.5 + rng.nextDouble() * 0.1);
        }
        // Boundary and non-finite coordinates to check open-interval and filtering behavior.
        double westDeg = fixedDegreesToFloating(floatingDegreesToFixed(136.52));
        double eastDeg = fixedDegreesToFloating(floatingDegreesToFixed(136.57));
        double southDeg = fixedDegreesToFloating(floatingDegreesToFixed(-25.48));
        double northDeg = fixedDegreesToFloating(floatingDegreesToFixed(-25.43));
        coords[n] = new Coordinate(westDeg, (southDeg + northDeg) / 2);
        coords[n + 1] = new Coordinate(eastDeg, northDeg);
        coords[n + 2] = new Coordinate(Double.NaN, -25.45);
        coords[n + 3] = new Coordinate(136.55, Double.POSITIVE_INFINITY);

        FreeFormPointSet ps = new FreeFormPointSet(coords);
        Envelope fixedEnv = new Envelope(
                floatingDegreesToFixed(136.52),
                floatingDegreesToFixed(136.57),
                floatingDegreesToFixed(-25.48),
                floatingDegreesToFixed(-25.43)
        );
        var got = ps.getPointsInEnvelope(fixedEnv);
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < ps.featureCount(); i++) {
            double lat = ps.getLat(i);
            double lon = ps.getLon(i);
            if (lat < northDeg && lat > southDeg && lon < eastDeg && lon > westDeg) {
                expected.add(i);
            }
        }
        assertEquals(expected.size(), got.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).intValue(), got.get(i));
        }

        // Empty point sets, all-non-finite point sets, and degenerate envelopes return empty lists cleanly.
        FreeFormPointSet empty = new FreeFormPointSet(new Coordinate[0]);
        assertTrue(empty.getPointsInEnvelope(fixedEnv).isEmpty());
        FreeFormPointSet nonFinite = new FreeFormPointSet(new Coordinate(Double.NaN, -25.45));
        assertTrue(nonFinite.getPointsInEnvelope(fixedEnv).isEmpty());
        assertTrue(ps.getPointsInEnvelope(new Envelope(
                floatingDegreesToFixed(136.55),
                floatingDegreesToFixed(136.55),
                floatingDegreesToFixed(-25.48),
                floatingDegreesToFixed(-25.43)
        )).isEmpty());
    }

    @Test
    public void equalFreeFormInstancesShareLinkageAndEgressTable () throws IOException {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);
        double[] weighted = new double[coords.length];
        for (int i = 0; i < weighted.length; i++) {
            weighted[i] = (i + 1) * 2.0;
        }

        FreeFormPointSet streamA = streamPointSet(coords, "a-", ones);
        FreeFormPointSet streamB = streamPointSet(coords, "b-", weighted);
        FreeFormPointSet csvC = csvPointSet(coords, "c-", ones);
        FreeFormPointSet coordD = new FreeFormPointSet(coords);
        FreeFormPointSet coordWeightedE = new FreeFormPointSet(coords, weighted);

        LinkedPointSet lStreamA = net.linkageCache.getLinkage(streamA, net.streetLayer, StreetMode.WALK);
        EgressCostTable tableA = lStreamA.getEgressCostTable();
        for (FreeFormPointSet other : Arrays.asList(streamB, csvC, coordD, coordWeightedE)) {
            LinkedPointSet lOther = net.linkageCache.getLinkage(other, net.streetLayer, StreetMode.WALK);
            assertSame(other, lOther.pointSet);
            assertSame(lStreamA.edges, lOther.edges);
            assertSame(tableA, lOther.getEgressCostTable());
        }

        // Merging per-mode times across calls with distinct equal instances accepts caller-owned PointSetTimes.
        LinkedPointSet lWalkB = net.linkageCache.getLinkage(streamB, net.streetLayer, StreetMode.WALK);
        LinkedPointSet lBikeB = net.linkageCache.getLinkage(streamB, net.streetLayer, StreetMode.BICYCLE);
        PointSetTimes merged = PointSetTimes.minMerge(
                lWalkB.eval(v -> Integer.MAX_VALUE),
                lBikeB.eval(v -> Integer.MAX_VALUE)
        );
        PointSetTimes.minMerge(PointSetTimes.allUnreached(streamB), merged);

        // Callers still observe their own opportunity counts when computing accessibility on shared linkages.
        TransportNetwork s1 = emptyScenario().applyToTransportNetwork(net);
        TransportNetwork s2 = emptyScenario().applyToTransportNetwork(net);
        RegionalTask tOnes = layout.newTaskBuilder()
                .weekdayMorningPeak()
                .setOrigin(6, 4)
                .recordAccessibility()
                .cutoffsMinutes(60)
                .monteCarloDraws(10)
                .freeformDestinations(streamA)
                .buildRegional();
        RegionalTask tWeighted = layout.newTaskBuilder()
                .weekdayMorningPeak()
                .setOrigin(6, 4)
                .recordAccessibility()
                .cutoffsMinutes(60)
                .monteCarloDraws(10)
                .freeformDestinations(streamB)
                .buildRegional();
        OneOriginResult rOnes = new TravelTimeComputer(tOnes, s1).computeTravelTimes();
        OneOriginResult rWeighted = new TravelTimeComputer(tWeighted, s2).computeTravelTimes();
        assertTrue(rOnes.accessibility.getIntValues()[0][0][0] > 0);
        assertTrue(rWeighted.accessibility.getIntValues()[0][0][0] > rOnes.accessibility.getIntValues()[0][0][0]);

        LinkedPointSet ref = new LinkedPointSet(csvPointSet(coords, "ref-", ones), net.streetLayer, StreetMode.WALK, null);
        ref.getEgressCostTable();
        assertLinkageAndTablesEqual(ref, lStreamA);
    }

    @Test
    public void changedInputsAreNotShared () throws IOException {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);

        FreeFormPointSet base = streamPointSet(coords, "base-", ones);
        LinkedPointSet lBase = net.linkageCache.getLinkage(base, net.streetLayer, StreetMode.WALK);
        lBase.getEgressCostTable();

        int mid = coords.length / 2;
        Coordinate[] movedLat = coords.clone();
        movedLat[mid] = new Coordinate(coords[mid].x, coords[mid].y + 0.002);
        Coordinate[] movedLon = coords.clone();
        movedLon[mid] = new Coordinate(coords[mid].x + 0.002, coords[mid].y);
        Coordinate[] ulpLon = coords.clone();
        ulpLon[mid] = new Coordinate(Math.nextUp(coords[mid].x), coords[mid].y);
        Coordinate[] reversed = new Coordinate[coords.length];
        for (int i = 0; i < coords.length; i++) {
            reversed[i] = coords[coords.length - 1 - i];
        }
        Coordinate[] added = Arrays.copyOf(coords, coords.length + 1);
        added[coords.length] = layout.getPointLatLon(5.2, 5.2);
        Coordinate[] removed = Arrays.copyOf(coords, coords.length - 1);

        for (Coordinate[] variant : Arrays.asList(movedLat, movedLon, ulpLon, reversed, added, removed)) {
            FreeFormPointSet ps = streamPointSet(variant, "v-", unitCounts(variant.length));
            LinkedPointSet lv = net.linkageCache.getLinkage(ps, net.streetLayer, StreetMode.WALK);
            assertNotSame(lBase.edges, lv.edges);
            assertNotSame(lBase.getEgressCostTable(), lv.getEgressCostTable());
            assertSame(ps, lv.pointSet);
        }

        LinkedPointSet bike = net.linkageCache.getLinkage(
                streamPointSet(coords, "bike-", ones), net.streetLayer, StreetMode.BICYCLE
        );
        assertNotSame(lBase.edges, bike.edges);
        assertNotSame(lBase.getEgressCostTable(), bike.getEgressCostTable());

        TransportNetwork net2 = layout.generateNetwork();
        LinkedPointSet otherLayer = net.linkageCache.getLinkage(
                streamPointSet(coords, "other-", ones), net2.streetLayer, StreetMode.WALK
        );
        assertNotSame(lBase.edges, otherLayer.edges);
        LinkedPointSet otherCache = net2.linkageCache.getLinkage(
                streamPointSet(coords, "cache2-", ones), net2.streetLayer, StreetMode.WALK
        );
        assertNotSame(lBase.edges, otherCache.edges);
    }

    @Test
    public void sameInstanceAcrossScenariosSharesBaseLinkage () throws IOException {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        FreeFormPointSet p = streamPointSet(coords, "shared-", unitCounts(coords.length));

        TransportNetwork x = emptyScenario().applyToTransportNetwork(net);
        TransportNetwork y = streetSplittingScenario(layout).applyToTransportNetwork(net);

        LinkedPointSet lx = net.linkageCache.getLinkage(p, x.streetLayer, StreetMode.WALK);
        LinkedPointSet ly = net.linkageCache.getLinkage(p, y.streetLayer, StreetMode.WALK);

        assertNotNull(lx.baseLinkage);
        assertSame(lx.baseLinkage, ly.baseLinkage);
        assertSame(lx.baseLinkage.getEgressCostTable(), ly.baseLinkage.getEgressCostTable());
        assertSame(p, lx.baseLinkage.pointSet);

        lx.getEgressCostTable().destructivelyTransposeForPropagationAsNeeded();
        ly.getEgressCostTable().destructivelyTransposeForPropagationAsNeeded();
        assertLinkageAndTablesEqual(uncachedReference(x, p, StreetMode.WALK), lx);
        assertLinkageAndTablesEqual(uncachedReference(y, p, StreetMode.WALK), ly);
    }

    @Test
    public void scenarioBaseSharingAndIsolationFromTransposedBase () throws IOException {
        GridLayout layout = makeGridLayout();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);

        // Order 1: transposed base -> scenario x -> transposed base -> scenario y (distinct equal instances).
        {
            TransportNetwork net = layout.generateNetwork();
            LinkedPointSet b1 = requestAndTranspose(net, streamPointSet(coords, "b1-", ones), StreetMode.WALK);
            TransportNetwork x = emptyScenario().applyToTransportNetwork(net);
            FreeFormPointSet px = streamPointSet(coords, "sx-", ones);
            LinkedPointSet sx = requestAndTranspose(x, px, StreetMode.WALK);
            LinkedPointSet b2 = requestAndTranspose(net, streamPointSet(coords, "b2-", ones), StreetMode.WALK);
            TransportNetwork y = streetSplittingScenario(layout).applyToTransportNetwork(net);
            FreeFormPointSet py = streamPointSet(coords, "sy-", ones);
            LinkedPointSet sy = requestAndTranspose(y, py, StreetMode.WALK);

            assertSame(px, sx.pointSet);
            assertSame(py, sy.pointSet);
            assertSame(b1.getEgressCostTable(), b2.getEgressCostTable());
            assertNotNull(sx.baseLinkage);
            assertNotNull(sy.baseLinkage);
            assertSame(sx.baseLinkage.edges, sy.baseLinkage.edges);
            assertSame(sx.baseLinkage.getEgressCostTable(), sy.baseLinkage.getEgressCostTable());
            assertNotSame(b1.getEgressCostTable(), sx.baseLinkage.getEgressCostTable());
            assertLinkageAndTablesEqual(uncachedReference(x, px, StreetMode.WALK), sx);
            assertLinkageAndTablesEqual(uncachedReference(y, py, StreetMode.WALK), sy);
        }

        // Order 2: scenario x (p) -> transposed base -> scenario y (same p).
        {
            TransportNetwork net = layout.generateNetwork();
            FreeFormPointSet p = streamPointSet(coords, "p-", ones);
            TransportNetwork x = emptyScenario().applyToTransportNetwork(net);
            LinkedPointSet sx = requestAndTranspose(x, p, StreetMode.WALK);
            requestAndTranspose(net, streamPointSet(coords, "base-", ones), StreetMode.WALK);
            TransportNetwork y = emptyScenario().applyToTransportNetwork(net);
            LinkedPointSet sy = requestAndTranspose(y, p, StreetMode.WALK);
            assertSame(sx.baseLinkage, sy.baseLinkage);
            assertLinkageAndTablesEqual(uncachedReference(y, p, StreetMode.WALK), sy);
        }

        // Order 3: same instance p on transposed base then scenario.
        {
            TransportNetwork net = layout.generateNetwork();
            FreeFormPointSet p = streamPointSet(coords, "same-", ones);
            requestAndTranspose(net, p, StreetMode.WALK);
            TransportNetwork x = emptyScenario().applyToTransportNetwork(net);
            LinkedPointSet sx = requestAndTranspose(x, p, StreetMode.WALK);
            assertSame(p, sx.pointSet);
            assertLinkageAndTablesEqual(uncachedReference(x, p, StreetMode.WALK), sx);
        }

        // Same scenario layer with two equal instances reuses the scenario linkage and transposed table.
        {
            TransportNetwork net = layout.generateNetwork();
            TransportNetwork x = emptyScenario().applyToTransportNetwork(net);
            FreeFormPointSet p1 = streamPointSet(coords, "s1-", ones);
            FreeFormPointSet p2 = streamPointSet(coords, "s2-", ones);
            LinkedPointSet s1 = requestAndTranspose(x, p1, StreetMode.WALK);
            LinkedPointSet s2 = requestAndTranspose(x, p2, StreetMode.WALK);
            assertSame(p1, s1.pointSet);
            assertSame(p2, s2.pointSet);
            assertSame(s1.edges, s2.edges);
            assertSame(s1.getEgressCostTable(), s2.getEgressCostTable());
        }
    }

    @Test
    public void concurrentBaseAndScenarioRequests () throws Exception {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);
        LinkedPointSet ref = uncachedReference(net, streamPointSet(coords, "ref-", ones), StreetMode.WALK);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 4; round++) {
                CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<LinkedPointSet>> futures = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    final boolean useBase = t % 2 == 0;
                    futures.add(pool.submit(() -> {
                        FreeFormPointSet own = streamPointSet(coords, "t-", ones);
                        TransportNetwork target = useBase ? net : emptyScenario().applyToTransportNetwork(net);
                        barrier.await();
                        return requestAndTranspose(target, own, StreetMode.WALK);
                    }));
                }
                for (Future<LinkedPointSet> future : futures) {
                    assertLinkageAndTablesEqual(ref, future.get());
                }
            }
        } finally {
            pool.shutdown();
        }
    }

    private static boolean allCleared (WeakReference<?>... refs) {
        for (int i = 0; i < 40; i++) {
            boolean done = true;
            for (WeakReference<?> ref : refs) {
                if (ref.get() != null) {
                    done = false;
                    break;
                }
            }
            if (done) return true;
            System.gc();
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
        return false;
    }

    @Test
    public void freeFormSubclassIsNotCoordinateKeyed () {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        Coordinate[] shiftedCoords = new Coordinate[coords.length];
        for (int i = 0; i < coords.length; i++) {
            shiftedCoords[i] = new Coordinate(coords[i].x + 0.003, coords[i].y);
        }
        FreeFormPointSet shiftedDelegate = new FreeFormPointSet(shiftedCoords);

        FreeFormPointSet exact = new FreeFormPointSet(coords);
        FreeFormPointSet subclass = new FreeFormPointSet(coords) {
            @Override
            public double getLat (int i) {
                return shiftedDelegate.getLat(i);
            }

            @Override
            public double getLon (int i) {
                return shiftedDelegate.getLon(i);
            }

            @Override
            public gnu.trove.list.TIntList getPointsInEnvelope (Envelope envelope) {
                return shiftedDelegate.getPointsInEnvelope(envelope);
            }
        };

        LinkedPointSet lExact = net.linkageCache.getLinkage(exact, net.streetLayer, StreetMode.WALK);
        lExact.getEgressCostTable();
        LinkedPointSet lSub = net.linkageCache.getLinkage(subclass, net.streetLayer, StreetMode.WALK);
        assertSame(subclass, lSub.pointSet);
        assertNotSame(lExact.edges, lSub.edges);
        assertNotSame(lExact.getEgressCostTable(), lSub.getEgressCostTable());

        TransportNetwork s0 = emptyScenario().applyToTransportNetwork(net);
        LinkedPointSet lExactScen = net.linkageCache.getLinkage(exact, s0.streetLayer, StreetMode.WALK);
        LinkedPointSet lSubScen = net.linkageCache.getLinkage(subclass, s0.streetLayer, StreetMode.WALK);
        assertSame(subclass, lSubScen.pointSet);
        assertSame(subclass, lSubScen.baseLinkage.pointSet);
        assertNotSame(lExactScen.baseLinkage, lSubScen.baseLinkage);
        assertNotSame(lExactScen.edges, lSubScen.edges);

        // Build scenario egress tables before transposing the base table for propagation.
        lSubScen.getEgressCostTable().destructivelyTransposeForPropagationAsNeeded();
        lSub.getEgressCostTable().destructivelyTransposeForPropagationAsNeeded();
        assertLinkageAndTablesEqual(uncachedReference(net, subclass, StreetMode.WALK), lSub);
        assertLinkageAndTablesEqual(uncachedReference(s0, subclass, StreetMode.WALK), lSubScen);
    }

    @Test
    public void onDemandEgressTableSharedAcrossViewsAndUnmodifiedScenarios () throws IOException {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);

        FreeFormPointSet p1 = streamPointSet(coords, "od1-", ones);
        FreeFormPointSet p2 = streamPointSet(coords, "od2-", ones);
        FreeFormPointSet p3 = streamPointSet(coords, "od3-", ones);

        TransportNetwork unmod1 = emptyScenario().applyToTransportNetwork(net);
        TransportNetwork unmod2 = emptyScenario().applyToTransportNetwork(net);
        TransportNetwork streetModified = streetSplittingScenario(layout).applyToTransportNetwork(net);

        LinkedPointSet l1 = net.linkageCache.getLinkage(p1, unmod1.streetLayer, StreetMode.CAR);
        LinkedPointSet l2 = net.linkageCache.getLinkage(p2, unmod2.streetLayer, StreetMode.CAR);
        LinkedPointSet l1View = net.linkageCache.getLinkage(p3, unmod1.streetLayer, StreetMode.CAR);

        OnDemandEgressTable od1 = l1.getOnDemandEgressTable();
        assertSame(od1, l2.getOnDemandEgressTable());
        assertSame(od1, l1View.getOnDemandEgressTable());

        LinkedPointSet lMod = net.linkageCache.getLinkage(p1, streetModified.streetLayer, StreetMode.CAR);
        LinkedPointSet lModView = net.linkageCache.getLinkage(p3, streetModified.streetLayer, StreetMode.CAR);
        OnDemandEgressTable odMod = lMod.getOnDemandEgressTable();
        assertNotSame(od1, odMod);
        assertSame(odMod, lModView.getOnDemandEgressTable());
    }

    private static WeakReference<?>[] populateViewsAndCollectRefs (
            TransportNetwork net,
            Coordinate[] coords,
            double[] ones
    ) throws IOException {
        FreeFormPointSet first = streamPointSet(coords, "first-", ones);
        FreeFormPointSet second = streamPointSet(coords, "second-", ones);
        FreeFormPointSet third = streamPointSet(coords, "third-", ones);
        TransportNetwork s0 = emptyScenario().applyToTransportNetwork(net);
        TransportNetwork s1 = emptyScenario().applyToTransportNetwork(net);

        LinkedPointSet canonical = net.linkageCache.getLinkage(first, s0.streetLayer, StreetMode.WALK);
        LinkedPointSet view = net.linkageCache.getLinkage(second, s0.streetLayer, StreetMode.WALK);
        LinkedPointSet viewS1 = net.linkageCache.getLinkage(third, s1.streetLayer, StreetMode.WALK);

        assertSame(first, canonical.pointSet);
        assertNotNull(canonical.baseLinkage);
        assertSame(first, canonical.baseLinkage.pointSet);

        assertSame(second, view.pointSet);
        assertNotNull(view.baseLinkage);
        assertSame(second, view.baseLinkage.pointSet);
        assertNotSame(canonical, view);
        assertNotSame(canonical.baseLinkage, view.baseLinkage);
        assertSame(canonical.baseLinkage.edges, view.baseLinkage.edges);
        assertSame(canonical.baseLinkage.getEgressCostTable(), view.baseLinkage.getEgressCostTable());

        assertSame(third, viewS1.pointSet);
        assertNotNull(viewS1.baseLinkage);
        assertSame(third, viewS1.baseLinkage.pointSet);
        assertSame(canonical.baseLinkage.edges, viewS1.baseLinkage.edges);
        assertSame(canonical.baseLinkage.getEgressCostTable(), viewS1.baseLinkage.getEgressCostTable());

        for (LinkedPointSet cached : net.linkageCache.linkageCache.asMap().values()) {
            assertNotSame(second, cached.pointSet);
            assertNotSame(third, cached.pointSet);
            assertSame(cached, cached.forEquivalentPointSet(cached.pointSet));
            if (cached.baseLinkage != null) {
                assertSame(cached.baseLinkage, cached.baseLinkage.forEquivalentPointSet(cached.baseLinkage.pointSet));
                assertSame(canonical.baseLinkage, cached.baseLinkage);
            }
        }

        return new WeakReference<?>[] {
                new WeakReference<>(view),
                new WeakReference<>(view.baseLinkage),
                new WeakReference<>(second),
                new WeakReference<>(viewS1),
                new WeakReference<>(viewS1.baseLinkage),
                new WeakReference<>(canonical),
                new WeakReference<>(canonical.baseLinkage),
                new WeakReference<>(first),
                new WeakReference<>(third)
        };
    }

    @Test
    public void cacheRemainsBoundedAndNeverStoresViews () throws IOException {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);

        WeakReference<?>[] refs = populateViewsAndCollectRefs(net, coords, ones);
        assertTrue(allCleared(refs[0], refs[1], refs[2], refs[3], refs[4]), "Views should not be retained by cache");

        for (int i = 0; i < 15; i++) {
            Coordinate[] distinctCoords = coords.clone();
            distinctCoords[0] = new Coordinate(coords[0].x + (i + 1) * 1e-4, coords[0].y);
            net.linkageCache.getLinkage(
                    streamPointSet(distinctCoords, "evict-" + i + "-", ones),
                    net.streetLayer,
                    StreetMode.WALK
            );
        }
        net.linkageCache.linkageCache.cleanUp();
        assertTrue(net.linkageCache.linkageCache.size() <= LinkageCache.LINKAGE_CACHE_SIZE);
        assertTrue(allCleared(refs[5], refs[6], refs[7], refs[8]), "Evicted canonical linkages and bases should be GC'd");
    }

    @Test
    public void kryoRoundTripAfterCacheUse (@TempDir Path tempDir) throws Exception {
        GridLayout layout = makeGridLayout();
        TransportNetwork net = layout.generateNetwork();
        Coordinate[] coords = sampleCoordinates(layout);
        double[] ones = unitCounts(coords.length);

        LinkedPointSet before = net.linkageCache.getLinkage(
                streamPointSet(coords, "k1-", ones), net.streetLayer, StreetMode.WALK
        );
        before.getEgressCostTable();

        File netFile = tempDir.resolve("network.dat").toFile();
        KryoNetworkSerializer.write(net, netFile);
        TransportNetwork readBack = KryoNetworkSerializer.read(netFile);

        LinkedPointSet after = readBack.linkageCache.getLinkage(
                streamPointSet(coords, "k2-", ones), readBack.streetLayer, StreetMode.WALK
        );
        assertLinkageAndTablesEqual(before, after);
        assertNotNull(after.edges);
    }
}
