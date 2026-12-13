package com.conveyal.r5.analyst.network.scene;

import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.profile.ProfileRequest;
import com.conveyal.r5.profile.StreetMode;
import com.conveyal.r5.streets.LinkedPointSet;
import com.conveyal.r5.streets.PointSetTimes;
import com.conveyal.r5.streets.Split;
import com.conveyal.r5.streets.StreetLayer;
import com.conveyal.r5.streets.StreetRouter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that LinkedPointSet.eval enforces per-leg time limits after street vertices
 * (backport of conveyal/r5#1037) on both the 5-argument API and the 4-argument overload
 * used by r5r's R5TravelTimeComputer via StreetRouter#getOriginSplit().
 */
public class LinkedPointSetEvalLimitTest {

    private static final int WALK_SPEED_MM_PER_SEC = 1000;
    private static final int LIMIT_SECONDS = 600;

    private static Scene scene;
    private static StreetLayer streetLayer;
    private static LinkedPointSet linkedDestinations;

    @BeforeAll
    static void buildScene () {
        scene = new Scene();
        SceneJunction mid = scene.junction("mid", 400, 0);
        // Side stub forces an intersection vertex at mid, splitting Main St into [0..400] and [400..1200].
        scene.way(WayPreset.STREET).named("Main St").from(0, 0).via(mid).to(1200, 0);
        scene.way(WayPreset.FOOTPATH).named("Mid Stub").from(mid).south(50);
        streetLayer = scene.buildStreetLayer();

        double[][] xy = new double[][] {
            {250, 50},  // p0: same edge as origin (100, 200), ~400 s (< 600 s)
            {300, 300}, // p1: same edge as origin (100, 200), ~700 s (>= 600 s)
            {430, 20},  // p2: next edge past mid (~500 s), ~550 s (< 600 s)
            {600, 200}  // p3: next edge past mid (~500 s), ~900 s (>= 600 s)
        };
        Coordinate[] coordinates = new Coordinate[xy.length];
        for (int i = 0; i < xy.length; i++) {
            coordinates[i] = new Coordinate(scene.lonForXY(xy[i][0], xy[i][1]), scene.latForY(xy[i][1]));
        }
        FreeFormPointSet destinations = new FreeFormPointSet(coordinates);
        linkedDestinations = new LinkedPointSet(destinations, streetLayer, StreetMode.WALK, null);
    }

    private static StreetRouter routeFromOrigin (int timeLimitSeconds) {
        ProfileRequest request = SceneRouting.defaultRequest();
        request.walkSpeed = 1.0f;
        StreetRouter sr = new StreetRouter(streetLayer);
        sr.profileRequest = request;
        sr.streetMode = StreetMode.WALK;
        sr.quantityToMinimize = StreetRouter.State.RoutingVariable.DURATION_SECONDS;
        sr.timeLimitSeconds = timeLimitSeconds;
        assertTrue(sr.setOrigin(scene.latForY(200), scene.lonForXY(100, 200)));
        sr.route();
        return sr;
    }

    @Test
    void enforcesLimitOnSameEdgeAndPostVertexTravel () {
        StreetRouter sr = routeFromOrigin(LIMIT_SECONDS);
        Split origin = sr.getOriginSplit();
        assertEquals(LIMIT_SECONDS, origin.timeLimitSeconds);

        // Confirm fixture geometry exercises both the same-edge and post-vertex branches.
        assertEquals(origin.edge, linkedDestinations.edges[0]);
        assertEquals(origin.edge, linkedDestinations.edges[1]);
        assertNotEquals(origin.edge, linkedDestinations.edges[2]);
        assertNotEquals(origin.edge, linkedDestinations.edges[3]);

        PointSetTimes fiveArg = linkedDestinations.eval(
                sr::getTravelTimeToVertex,
                WALK_SPEED_MM_PER_SEC,
                WALK_SPEED_MM_PER_SEC,
                origin,
                LIMIT_SECONDS
        );

        // p0 (same edge, ~400 s) and p2 (other edge, ~550 s) stay reachable and below the limit.
        assertTrue(fiveArg.getTravelTimeToPoint(0) < LIMIT_SECONDS);
        assertTrue(fiveArg.getTravelTimeToPoint(2) < LIMIT_SECONDS);

        // p1 (same edge, ~700 s) and p3 (post-vertex extension, ~900 s) must be filtered out.
        assertEquals(Integer.MAX_VALUE, fiveArg.getTravelTimeToPoint(1));
        assertEquals(Integer.MAX_VALUE, fiveArg.getTravelTimeToPoint(3));

        // 4-arg r5r compatibility path must enforce the exact same limit via origin.timeLimitSeconds.
        PointSetTimes fourArg = linkedDestinations.eval(
                sr::getTravelTimeToVertex,
                WALK_SPEED_MM_PER_SEC,
                WALK_SPEED_MM_PER_SEC,
                origin
        );
        assertArrayEquals(fiveArg.travelTimes, fourArg.travelTimes);
    }

    @Test
    void limitIsStrictLessThan () {
        StreetRouter sr = routeFromOrigin(LIMIT_SECONDS);
        Split origin = sr.getOriginSplit();

        PointSetTimes unlimited = linkedDestinations.eval(
                sr::getTravelTimeToVertex,
                WALK_SPEED_MM_PER_SEC,
                WALK_SPEED_MM_PER_SEC,
                origin,
                LinkedPointSet.NO_TIME_LIMIT
        );
        int p0Time = unlimited.getTravelTimeToPoint(0);
        assertNotEquals(Integer.MAX_VALUE, p0Time);
        // Without a limit, both over-cap points are reached above LIMIT_SECONDS.
        assertTrue(unlimited.getTravelTimeToPoint(1) >= LIMIT_SECONDS && unlimited.getTravelTimeToPoint(1) < Integer.MAX_VALUE);
        assertTrue(unlimited.getTravelTimeToPoint(3) >= LIMIT_SECONDS && unlimited.getTravelTimeToPoint(3) < Integer.MAX_VALUE);

        PointSetTimes atExactLimit = linkedDestinations.eval(
                sr::getTravelTimeToVertex,
                WALK_SPEED_MM_PER_SEC,
                WALK_SPEED_MM_PER_SEC,
                origin,
                p0Time
        );
        assertEquals(Integer.MAX_VALUE, atExactLimit.getTravelTimeToPoint(0));

        PointSetTimes justAboveLimit = linkedDestinations.eval(
                sr::getTravelTimeToVertex,
                WALK_SPEED_MM_PER_SEC,
                WALK_SPEED_MM_PER_SEC,
                origin,
                p0Time + 1
        );
        assertEquals(p0Time, justAboveLimit.getTravelTimeToPoint(0));
    }

    @Test
    void zeroRouterTimeLimitLeavesFourArgEvalUnbounded () {
        StreetRouter sr = routeFromOrigin(0);
        Split origin = sr.getOriginSplit();
        assertEquals(0, origin.timeLimitSeconds);

        PointSetTimes fourArg = linkedDestinations.eval(
                sr::getTravelTimeToVertex,
                WALK_SPEED_MM_PER_SEC,
                WALK_SPEED_MM_PER_SEC,
                origin
        );
        assertTrue(fourArg.getTravelTimeToPoint(1) >= LIMIT_SECONDS && fourArg.getTravelTimeToPoint(1) < Integer.MAX_VALUE);
        assertTrue(fourArg.getTravelTimeToPoint(3) >= LIMIT_SECONDS && fourArg.getTravelTimeToPoint(3) < Integer.MAX_VALUE);
    }
}
