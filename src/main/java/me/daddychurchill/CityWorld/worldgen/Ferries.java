package me.daddychurchill.CityWorld.worldgen;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A ferry between two cities that face each other across open water, on vanilla land: rare by design, like the cable
 * cars (owner, 2026-11-28: ferries are the least important of the new transport, and every new piece "should be
 * tasteful"). Two neighbouring cities get one only when a straight line along a compass axis runs from the edge of one
 * to the edge of the other over at least {@link #MIN_WATER} blocks of water deep enough for a boat, with a short
 * pier's reach of shallows at each end and nothing else (land, a highway, a railway) in the way.
 * <p>
 * Each end is a timber pier out from the bank to where the water is deep, with a little canopy at its root, and the
 * boats berth along its right-hand side (as one looks along the line from the first city to the second: the lane is
 * {@link #LANE} blocks across). The boats run a shuttle on one lane: out from the first city's pier, across, and back.
 * Every number is a pure function of the two sites and vanilla's heights, memoised per pair.
 */
public final class Ferries {
    /** The least open water between the two pier heads. */
    static final int MIN_WATER = 96;
    /** The most water between the pier heads (a longer crossing is a voyage, not a ferry). */
    static final int MAX_WATER = 2000;
    /** A pier is at least this long (the boat's berth and its siding lie beside it) and at most {@link #MAX_PIER}. */
    public static final int MIN_PIER = 22, MAX_PIER = 72;
    /** The lane's offset across the line, and how deep the water must be under it. */
    public static final int LANE = 3, DEPTH = 2;
    /** The berth (a platform rail) and, at the first city's pier, the siding behind it. */
    public static final int BERTH = 10, SIDING = 8;
    /** How far across the line a neighbour's centre may stand from this city's, as a share of the smaller radius. */
    static final double ACROSS = 0.8;

    /**
     * A ferry: the line runs from {@code (x0, z0)} (beside the first city's centre) along {@code (dx, dz)}; u is the
     * distance along it, v across (+ is the lane's side). The first city's pier runs from {@code shoreA} out to
     * {@code tipA}, the second's from {@code shoreB} back to {@code tipB}.
     */
    public record Ferry(CitySites.Site a, CitySites.Site b, int x0, int z0, int dx, int dz, int shoreA, int tipA, int tipB,
            int shoreB, int water) {
        public int x(int u, int v) {
            return x0 + dx * u - dz * v;
        }

        public int z(int u, int v) {
            return z0 + dz * u + dx * v;
        }

        /** The crossing's length, pier head to pier head. */
        public int crossing() {
            return tipB - tipA;
        }

        /** The block bounds of everything either pier draws: {minX, minZ, maxX, maxZ}. */
        public int[] box() {
            return box(shoreA - 8, shoreB + 8, -4, LANE + 3);
        }

        int[] box(int u0, int u1, int v0, int v1) {
            int xa = x(u0, v0), xb = x(u1, v1), za = z(u0, v0), zb = z(u1, v1);
            return new int[] { Math.min(xa, xb), Math.min(za, zb), Math.max(xa, xb), Math.max(za, zb) };
        }

        /** Whether either pier's drawing reaches into this square (the water between them draws nothing). */
        public boolean touches(int x0, int z0, int x1, int z1) {
            for (int[] b : new int[][] { box(shoreA - 8, tipA + 2, -4, LANE + 3), box(tipB - 2, shoreB + 8, -4, LANE + 3) })
                if (b[0] <= x1 && b[2] >= x0 && b[1] <= z1 && b[3] >= z0)
                    return true;
            return false;
        }

        /** An id for MTR and the log: the two sites' centres. */
        public long id() {
            long h = 0x4645_5252L ^ (long) a.centreX() * 0x9E3779B97F4A7C15L ^ Long.rotateLeft(a.centreZ(), 17)
                    ^ Long.rotateLeft((long) b.centreX() * 31L + b.centreZ(), 41);
            h ^= h >>> 29;
            return h == 0 ? 1 : h;
        }
    }

    /** Why a pair has no ferry (for the survey), or the ferry. */
    public record Verdict(Ferry ferry, String refusal) {
    }

    private final CitySites sites;
    private final Highways highways;
    private final Railways railways;
    /** By the first city and its direction (east 0, south 1). */
    private final ConcurrentHashMap<Long, Verdict> memo = new ConcurrentHashMap<>();

    public Ferries(CitySites sites, Highways highways, Railways railways) {
        this.sites = sites;
        this.highways = highways;
        this.railways = railways;
    }

    /** Every ferry from or to this city (at most four; nearly always none). */
    public List<Ferry> of(CitySites.Site site) {
        List<Ferry> out = new ArrayList<>();
        if (site == null)
            return out;
        int cell = sites.cell();
        for (int dir = 0; dir < 2; dir++) {
            Ferry f = verdict(site, dir).ferry();
            if (f != null)
                out.add(f);
            // the city one or two cells west (or north) of this one, whose ferry runs east (or south) to it
            for (int k = 1; k <= 2; k++) {
                CitySites.Site before = sites.siteAt(site.centreX() - (dir == 0 ? k * cell : 0), site.centreZ() - (dir == 1 ? k * cell : 0));
                if (before != null && before != site) {
                    Ferry g = verdict(before, dir).ferry();
                    if (g != null && g.b().equals(site) && !out.contains(g))
                        out.add(g);
                }
            }
        }
        return out;
    }

    /** The ferry from {@code a} east ({@code dir} 0) or south (1), or why there is none. */
    public Verdict verdict(CitySites.Site a, int dir) {
        long key = (long) a.centreX() * 0x9E3779B97F4A7C15L ^ Long.rotateLeft(a.centreZ(), 32) ^ dir;
        Verdict known = memo.get(key);
        if (known != null)
            return known;
        Verdict v;
        try {
            v = plan(a, dir);
        } catch (RuntimeException e) {
            v = new Verdict(null, "failed: " + e);
        }
        Verdict was = memo.putIfAbsent(key, v);
        return was != null ? was : v;
    }

    /** The ferries whose piers reach into this square of blocks. */
    public List<Ferry> touching(int x0, int z0, int x1, int z1) {
        List<Ferry> found = new ArrayList<>();
        int cell = sites.cell();
        java.util.Set<CitySites.Site> seen = new java.util.HashSet<>();
        for (int[] c : new int[][] { { x0, z0 }, { x1, z0 }, { x0, z1 }, { x1, z1 } }) {
            CitySites.Site s = sites.siteAt(c[0], c[1]);
            if (s == null || !seen.add(s))
                continue;
            for (Ferry f : of(s))
                if (f.touches(x0, z0, x1, z1) && !found.contains(f))
                    found.add(f);
        }
        return found;
    }

    /** Vanilla's ground at a column as a pier meets it: a city's ring's easing applied. */
    private int ground(int x, int z) {
        int top = sites.heights().top(x, z);
        CitySites.Site site = sites.influencing(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        return site == null ? top : sites.groundAt(site, x, z, top);
    }

    private boolean deep(Ferry f, int u, int v) {
        return ground(f.x(u, v), f.z(u, v)) <= sites.seaLevel() - 1 - DEPTH;
    }

    private boolean wet(Ferry f, int u, int v) {
        return ground(f.x(u, v), f.z(u, v)) <= sites.seaLevel() - 2;
    }

    private Verdict plan(CitySites.Site a, int dir) {
        int cell = sites.cell();
        int dx = dir == 0 ? 1 : 0, dz = dir == 1 ? 1 : 0;
        CitySites.Site b = sites.siteAt(a.centreX() + dx * cell, a.centreZ() + dz * cell);
        if (b == null || b == a) // an empty cell between: the city beyond it (the crossing's length still bounds it)
            b = sites.siteAt(a.centreX() + 2 * dx * cell, a.centreZ() + 2 * dz * cell);
        if (b == null || b == a)
            return new Verdict(null, "no neighbour");
        int along = dx * (b.centreX() - a.centreX()) + dz * (b.centreZ() - a.centreZ());
        int across = -dz * (b.centreX() - a.centreX()) + dx * (b.centreZ() - a.centreZ());
        if (Math.abs(across) > ACROSS * Math.min(a.radius(), b.radius()) * 2)
            return new Verdict(null, "neighbour off the axis (" + across + " across)");
        // the line midway across between the two centres
        int c = across / 2;
        int x0 = a.centreX() - dz * c, z0 = a.centreZ() + dx * c;
        Ferry f = new Ferry(a, b, x0, z0, dx, dz, 0, 0, 0, 0, 0);
        // the two cities' edges along the line
        int edgeA = -1, edgeB = -1;
        for (int u = 0; u <= along; u += 2)
            if (sites.edgeDistance(a, f.x(u, 0), f.z(u, 0)) >= 2) {
                edgeA = u;
                break;
            }
        for (int u = along; u >= 0; u -= 2)
            if (sites.edgeDistance(b, f.x(u, 0), f.z(u, 0)) >= 2) {
                edgeB = u;
                break;
            }
        if (edgeA < 0 || edgeB <= edgeA)
            return new Verdict(null, "the cities touch");
        // the widest stretch of water between them: its banks are the shores
        int shoreA = -1, shoreB = -1, runStart = -1, deepest = Integer.MAX_VALUE;
        for (int u = edgeA; u <= edgeB + 2; u += 2) {
            boolean w = u <= edgeB && wet(f, u, 0);
            if (w) {
                if (runStart < 0)
                    runStart = u;
                deepest = Math.min(deepest, ground(f.x(u, 0), f.z(u, 0)));
            } else if (runStart >= 0) {
                if (u - 2 - runStart > shoreB - shoreA) {
                    shoreA = runStart;
                    shoreB = u - 2;
                }
                runStart = -1;
            }
        }
        if (shoreA < 0)
            return new Verdict(null, "no water between them");
        if (shoreA - edgeA > 96)
            return new Verdict(null, "no water at the first city's edge (" + (shoreA - edgeA) + " out)");
        if (edgeB - shoreB > 96)
            return new Verdict(null, "no water at the second city's edge (" + (edgeB - shoreB) + " out)");
        int tipA = pierHead(f, shoreA, 1);
        if (tipA < 0)
            return new Verdict(null, "no deep water off the first city's bank (bed " + deepest + ", sea " + sites.seaLevel() + ")");
        int tipB = pierHead(f, shoreB, -1);
        if (tipB < 0)
            return new Verdict(null, "no deep water off the second city's bank (bed " + deepest + ", sea " + sites.seaLevel() + ")");
        int water = tipB - tipA;
        if (water < MIN_WATER)
            return new Verdict(null, "crossing too short (" + water + ")");
        if (water > MAX_WATER)
            return new Verdict(null, "crossing too long (" + water + ")");
        // open water all the way, across the lane's width
        for (int u = tipA; u <= tipB; u += 4)
            for (int v : new int[] { LANE - 2, LANE, LANE + 2 })
                if (!wet(f, u, v))
                    return new Verdict(null, "land in the way at " + f.x(u, v) + "," + f.z(u, v));
        Ferry ferry = new Ferry(a, b, x0, z0, dx, dz, shoreA, tipA, tipB, shoreB, water);
        int[] box = ferry.box(shoreA, shoreB, -2, LANE + 2);
        if (highways != null && !highways.linksTouching(box[0], box[1], box[2], box[3]).isEmpty())
            return new Verdict(null, "a highway crosses it");
        if (railways != null && (!railways.linesTouching(box[0], box[1], box[2], box[3]).isEmpty()
                || !railways.hubsTouching(box[0], box[1], box[2], box[3]).isEmpty()))
            return new Verdict(null, "a railway crosses it");
        return new Verdict(ferry, null);
    }

    /**
     * A pier from {@code shore} out ({@code step} +1 along the line, -1 back): the nearest head at least
     * {@link #MIN_PIER} out with water under the pier all the way and deep water under the lane beside its berth (and,
     * for the first city, its siding); -1 if none within {@link #MAX_PIER}.
     */
    private int pierHead(Ferry f, int shore, int step) {
        for (int len = MIN_PIER; len <= MAX_PIER; len += 2) {
            boolean ok = true;
            for (int w = 0; w <= len && ok; w += 2)
                ok = wet(f, shore + step * w, 0);
            int berth = BERTH + (step > 0 ? SIDING : 0);
            for (int w = len - berth; w <= len + 4 && ok; w += 2)
                ok = deep(f, shore + step * w, LANE);
            if (ok)
                return shore + step * len;
        }
        return -1;
    }
}
