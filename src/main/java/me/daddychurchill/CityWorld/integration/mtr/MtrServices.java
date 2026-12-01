package me.daddychurchill.CityWorld.integration.mtr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import me.daddychurchill.CityWorld.worldgen.CitySites;
import me.daddychurchill.CityWorld.worldgen.Railways;

/**
 * The train services over CityWorld's railway lines: multi-station routes, a stopping train and a fast one.
 * <p>
 * At each station the lines are paired: first across it (a line leaving one end with a line leaving the other,
 * straightest first), so a train runs on through; then the lines left over with each other, a train calling there and
 * turning back at its platform. (Ending a service there instead was measured in 7.4's round 24, 12 000 blocks round
 * R23Fix's spawn: a third more Local services and no Intercity left at all, every one of which turns back somewhere.) Following the pairs from station to station makes long runs ("strokes"), each line on
 * exactly one. A stroke is cut evenly (from round 24, {@code Railways.services2}, each cut moved to a big station or a junction next to it, if
 * there is one: the same number of services, ending where passengers change) into {@link Kind#LOCAL} services of about {@link #LOCAL_LINES} lines, calling at
 * every station, and into {@link Kind#INTERCITY} services of up to {@link #INTERCITY_LINES} lines, calling only at their
 * ends, the big cities and where they turn back. Every rule reads the plan alone, so any thread planning any chunk, in
 * any order, gets the same services.
 * <p>
 * From 7.4's round 28 ({@code Railways.hubExpress}) a third kind runs over the same lines: {@link Kind#EXPRESS}
 * ("ICE"), through the central station out to the big cities round it ({@link #expresses}).
 */
public final class MtrServices {
    private MtrServices() {
    }

    public enum Kind {
        /** Calls everywhere ("Local", the stopping train). */
        LOCAL,
        /** Calls at its ends, the big cities and where it turns back ("Intercity"). */
        INTERCITY,
        /**
         * Runs through the central station, out to a big city each way, calling only there, at its ends and at the big
         * cities ("ICE"); never found by {@link #serviceOn}, only by {@link #expresses}.
         */
        EXPRESS
    }

    /**
     * One station on a service: the end of the station the train arrives by and leaves by (0: it starts or ends here;
     * the same end both ways: it turns back here), and whether it calls.
     */
    public record Call(Railways.Hub hub, int in, int out, boolean stops) {
        public boolean turnsBack() {
            return in != 0 && in == out;
        }
    }

    /** A service, its calls in its canonical direction. */
    public record Service(Kind kind, List<Call> calls, long id) {
        public Railways.Hub first() {
            return calls.get(0).hub();
        }

        public Railways.Hub last() {
            return calls.get(calls.size() - 1).hub();
        }

        public List<Call> stops() {
            List<Call> s = new ArrayList<>();
            for (Call c : calls)
                if (c.stops())
                    s.add(c);
            return s;
        }
    }

    /**
     * The same service from its other end: its calls in the other order, each arriving by the end it left by. The same
     * id (it is the same service; its trains just start at the other terminus).
     */
    public static Service reversed(Service service) {
        List<Call> calls = new ArrayList<>();
        for (int i = service.calls().size() - 1; i >= 0; i--) {
            Call c = service.calls().get(i);
            calls.add(new Call(c.hub(), c.out(), c.in(), c.stops()));
        }
        return new Service(service.kind(), Collections.unmodifiableList(calls), service.id());
    }

    /**
     * A service's number, as MTR's boards and maps show it and the Navigator says it: L (Local) or IC (Intercity) and
     * two digits from its id, the same both ways.
     */
    public static String routeNumber(Service service) {
        String kind = switch (service.kind()) {
            case LOCAL -> "L";
            case INTERCITY -> "IC";
            case EXPRESS -> "ICE";
        };
        return kind + (10 + Math.floorMod(service.id() >>> 7, 90L));
    }

    /** A stopping service runs over about this many lines (a stroke is cut evenly). */
    static final int LOCAL_LINES = 5;
    /** An Intercity runs over at most this many. */
    static final int INTERCITY_LINES = 14;
    /** The Intercity calls at cities at least this big, or this big with at least this many lines. */
    static final int BIG_RADIUS = 480, JUNCTION_RADIUS = 400, JUNCTION_LINES = 4;
    /** No stroke runs through more stations than this. */
    static final int MAX_STATIONS = 64;

    private static final Map<Railways.Hub, Map<Long, Long>> PAIRS = Collections.synchronizedMap(new WeakHashMap<>());

    /** A partner's key -> the partner a train arriving from it carries on to, at this station. */
    static Map<Long, Long> pairing(Railways rw, Railways.Hub hub) {
        Map<Long, Long> known = PAIRS.get(hub);
        if (known != null)
            return known;
        CitySites.Site site = hub.site();
        List<CitySites.Site> partners = rw.partnersOf(site);
        record Option(long p, long m, boolean through, double bend) {
        }
        List<Option> options = new ArrayList<>();
        for (int i = 0; i < partners.size(); i++)
            for (int j = i + 1; j < partners.size(); j++) {
                CitySites.Site p = partners.get(i), m = partners.get(j);
                Railways.Attach ap = hub.attach().get(Railways.key(p)), am = hub.attach().get(Railways.key(m));
                if (ap == null || am == null)
                    continue;
                double[] bp = bearing(site, p), bm = bearing(site, m);
                // 0 for dead straight on, up to 180 for a train sent back the way it came
                double bend = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, -(bp[0] * bm[0] + bp[1] * bm[1])))));
                long kp = Railways.key(p), km = Railways.key(m);
                options.add(new Option(Math.min(kp, km), Math.max(kp, km), ap.end() == -am.end(), bend));
            }
        // through pairs first, straightest first; then the rest (a train turning back), straightest first
        options.sort(java.util.Comparator.comparing((Option o) -> !o.through()).thenComparingDouble(Option::bend)
                .thenComparingLong(Option::p).thenComparingLong(Option::m));
        Map<Long, Long> pairs = new HashMap<>();
        for (Option o : options)
            if (!pairs.containsKey(o.p()) && !pairs.containsKey(o.m())) {
                pairs.put(o.p(), o.m());
                pairs.put(o.m(), o.p());
            }
        Map<Long, Long> made = Collections.unmodifiableMap(pairs);
        PAIRS.put(hub, made);
        return made;
    }

    private static double[] bearing(CitySites.Site from, CitySites.Site to) {
        double x = to.centreX() - from.centreX(), z = to.centreZ() - from.centreZ(), l = Math.max(1, Math.hypot(x, z));
        return new double[] { x / l, z / l };
    }

    private static long mix(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }

    /** Whether the Intercity calls here when passing through. */
    static boolean big(Railways rw, Railways.Hub hub) {
        int r = hub.site().radius();
        return r >= BIG_RADIUS || r >= JUNCTION_RADIUS && rw.partnersOf(hub.site()).size() >= JUNCTION_LINES;
    }

    /**
     * With the looser Intercity rule (7.4 round 32): a junction of three lines or more in a city of
     * {@link #JUNCTION_RADIUS} blocks or more, where the Intercity calls too (a place to change trains).
     */
    static boolean junction(Railways rw, Railways.Hub hub) {
        return hub.site().radius() >= JUNCTION_RADIUS && rw.partnersOf(hub.site()).size() >= 3;
    }

    private static CitySites.Site partner(Railways rw, CitySites.Site at, long key) {
        for (CitySites.Site p : rw.partnersOf(at))
            if (Railways.key(p) == key)
                return p;
        return null;
    }

    /**
     * The stations from {@code at} onward, arriving from {@code from}, following the pairs until a station with no
     * partner for the line or one already in {@code seen} (a ring: the walk ends where it began).
     */
    private static List<CitySites.Site> walk(Railways rw, CitySites.Site from, CitySites.Site at, Set<Long> seen) {
        List<CitySites.Site> out = new ArrayList<>();
        CitySites.Site prev = from, cur = at;
        while (out.size() < MAX_STATIONS) {
            if (!seen.add(Railways.key(cur)))
                break;
            out.add(cur);
            Railways.Hub hub = rw.hubOf(cur);
            if (hub == null)
                break;
            Long next = pairing(rw, hub).get(Railways.key(prev));
            CitySites.Site nextSite = next == null ? null : partner(rw, cur, next);
            if (nextSite == null)
                break;
            prev = cur;
            cur = nextSite;
        }
        return out;
    }

    /** The stroke through the line between a and b: its stations in canonical order (the smaller end key first). */
    static List<CitySites.Site> stroke(Railways rw, CitySites.Site a, CitySites.Site b) {
        Set<Long> seen = new HashSet<>();
        List<CitySites.Site> back = walk(rw, b, a, seen);
        List<CitySites.Site> fwd = walk(rw, a, b, seen);
        List<CitySites.Site> sites = new ArrayList<>(back);
        Collections.reverse(sites);
        sites.addAll(fwd);
        int n = sites.size();
        if (n >= 3 && next(rw, sites.get(n - 2), sites.get(n - 1)) == Railways.key(sites.get(0))
                && next(rw, sites.get(1), sites.get(0)) == Railways.key(sites.get(n - 1))) {
            // a ring: from its smallest city, toward the smaller of that city's two neighbours on it, round to it again
            int m = 0;
            for (int i = 1; i < n; i++)
                if (Railways.key(sites.get(i)) < Railways.key(sites.get(m)))
                    m = i;
            List<CitySites.Site> ring = new ArrayList<>();
            for (int i = 0; i < n; i++)
                ring.add(sites.get((m + i) % n));
            if (Railways.key(ring.get(1)) > Railways.key(ring.get(n - 1))) {
                Collections.reverse(ring);
                ring.add(0, ring.remove(n - 1));
            }
            ring.add(ring.get(0));
            return ring;
        }
        if (n >= 2 && Railways.key(sites.get(0)) > Railways.key(sites.get(n - 1)))
            Collections.reverse(sites);
        return sites;
    }

    /** The partner key a train arriving at {@code at} from {@code from} carries on to; 0 for none. */
    private static long next(Railways rw, CitySites.Site from, CitySites.Site at) {
        Railways.Hub hub = rw.hubOf(at);
        Long k = hub == null ? null : pairing(rw, hub).get(Railways.key(from));
        return k == null ? 0 : k;
    }

    /**
     * The service of this kind over the line between {@code a} and {@code b}: null for an Intercity that would call at
     * fewer than three stations, or everywhere (that stretch has only its stopping trains).
     */
    public static Service serviceOn(Railways rw, CitySites.Site a, CitySites.Site b, Kind kind) {
        if (kind == Kind.EXPRESS)
            return null;
        List<CitySites.Site> sites = stroke(rw, a, b);
        int n = sites.size() - 1; // lines
        if (n < 1)
            return null;
        int at = -1;
        for (int i = 0; i < n; i++) {
            long k0 = Railways.key(sites.get(i)), k1 = Railways.key(sites.get(i + 1));
            if (k0 == Railways.key(a) && k1 == Railways.key(b) || k0 == Railways.key(b) && k1 == Railways.key(a))
                at = i;
        }
        if (at < 0)
            return null;
        // cut evenly: k pieces, piece p over lines [round(p n / k), round((p + 1) n / k))
        int k = (int) Math.ceil(n / (double) (kind == Kind.LOCAL ? LOCAL_LINES : INTERCITY_LINES));
        int[] cut = new int[k + 1];
        for (int p = 0; p <= k; p++)
            cut[p] = (int) Math.round(p * (double) n / k);
        if (rw.services2())
            for (int p = 1; p < k; p++) {
                // the cut, or the station before or after it, whichever is first a place to change trains; never
                // past the cut before, nor up to the next one's own place
                int even = cut[p];
                for (int c : new int[] { even, even - 1, even + 1 })
                    if (c > cut[p - 1] && c < cut[p + 1] && interchange(rw, sites.get(c))) {
                        cut[p] = c;
                        break;
                    }
            }
        if (rw.hubStation())
            // never a cut at the central station: every Local there runs through it, so changing there to an ICE
            // never waits on a train turning back
            for (int p = 1; p < k; p++)
                if (rw.isCentral(sites.get(cut[p])))
                    for (int c : new int[] { cut[p] + 1, cut[p] - 1 })
                        if (c > cut[p - 1] && c < cut[p + 1]) {
                            cut[p] = c;
                            break;
                        }
        int from = 0, to = n;
        for (int p = 0; p < k; p++)
            if (at >= cut[p] && at < cut[p + 1]) {
                from = cut[p];
                to = cut[p + 1];
            }
        List<Call> calls = new ArrayList<>();
        int stops = 0;
        List<Integer> junctions = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            Railways.Hub hub = rw.hubOf(sites.get(i));
            if (hub == null)
                return null;
            int in = i == from ? 0 : endTo(hub, sites.get(i - 1)), out = i == to ? 0 : endTo(hub, sites.get(i + 1));
            boolean stop = kind == Kind.LOCAL || i == from || i == to || (in != 0 && in == out) || big(rw, hub);
            if (!stop && kind == Kind.INTERCITY && rw.looseIntercity() && junction(rw, hub)) {
                stop = true;
                junctions.add(calls.size());
            }
            calls.add(new Call(hub, in, out, stop));
            if (stop)
                stops++;
        }
        // calling at its junctions would leave nothing to pass (a short line through one): passes them instead
        if (stops == calls.size() && !junctions.isEmpty()) {
            for (int j : junctions) {
                Call c = calls.get(j);
                calls.set(j, new Call(c.hub(), c.in(), c.out(), false));
            }
            stops -= junctions.size();
        }
        // an Intercity calls at three stations or more and passes one; looser (7.4 round 32): at its two ends, passing
        // one or more (a fast train even where nothing big lies between them; on a bypass station's through tracks it
        // passes the Local standing there)
        if (kind == Kind.INTERCITY && (rw.looseIntercity() ? stops < 2 || stops == calls.size()
                : stops < 3 || stops == calls.size()))
            return null;
        long id = 0x5357_4943L ^ (kind.ordinal() + 1) * 0x9E3779B97F4A7C15L;
        for (Call c : calls)
            id = mix(id ^ Railways.key(c.hub().site()));
        return new Service(kind, Collections.unmodifiableList(calls), id == 0 ? 1 : id);
    }

    /** Whether a service may well end here: a big city, or a station where three or more lines meet. */
    private static boolean interchange(Railways rw, CitySites.Site site) {
        Railways.Hub hub = rw.hubOf(site);
        return hub != null && (big(rw, hub) || rw.partnersOf(site).size() >= 3);
    }

    private static int endTo(Railways.Hub hub, CitySites.Site partner) {
        Railways.Attach at = hub.attach().get(Railways.key(partner));
        return at == null ? 0 : at.end();
    }

    /** Every service (both kinds) running over any of these lines, each once, in a stable order. */
    public static List<Service> servicesOn(Railways rw, List<Railways.Line> lines) {
        Map<Long, Service> found = new LinkedHashMap<>();
        for (Railways.Line line : lines)
            for (Kind kind : Kind.values()) {
                Service s = serviceOn(rw, line.link().a(), line.link().b(), kind);
                if (s != null)
                    found.putIfAbsent(s.id(), s);
            }
        for (Service s : expresses(rw))
            found.putIfAbsent(s.id(), s);
        List<Service> list = new ArrayList<>(found.values());
        list.sort(java.util.Comparator.comparingLong(Service::id));
        return list;
    }

    /** Every service that calls at a city (its lines' services of each kind, and the ICE expresses), each once. */
    public static List<Service> servicesAt(Railways rw, CitySites.Site site) {
        Map<Long, Service> found = new LinkedHashMap<>();
        for (CitySites.Site partner : rw.partnersOf(site))
            for (Kind kind : Kind.values()) {
                Service s = serviceOn(rw, site, partner, kind);
                if (s != null)
                    found.putIfAbsent(s.id(), s);
            }
        for (Service s : expresses(rw))
            for (Call c : s.calls())
                if (Railways.key(c.hub().site()) == Railways.key(site))
                    found.putIfAbsent(s.id(), s);
        return new ArrayList<>(found.values());
    }

    // --- the ICE expresses through the central station ---------------------------------------------------------

    /** An express branch runs over at most this many lines from the central station. */
    static final int EXPRESS_LINES = 24;
    /** The most branches out of each end of the central station. */
    static final int EXPRESS_BRANCHES = 4;
    /**
     * A branch goes no further than this times the straight distance to its big city (city to city along its way):
     * through-only ways in a grid of lines can wind round half the map. Measured on BrandestNewestDay's seed: without it
     * an ICE ran 51 000 blocks to get 13 000.
     */
    static final double EXPRESS_DETOUR = 1.4;
    /** Two branches are joined through the centre only when they leave it at least this opposite (a cosine). */
    static final double EXPRESS_OPPOSITE = -0.3;

    private static final Map<Railways, List<Service>> EXPRESSES = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * The ICE expresses (7.4 round 28, {@code Railways.hubExpress}): from each end of the central station
     * ({@code Railways.centralCity}) the fewest-lines way to every city within {@code hubReach} blocks of it, never
     * reversing (a train arriving by one end of a station leaves by the other); the big cities on it the furthest out
     * along each way are its branches (the farthest {@link #EXPRESS_BRANCHES} each end). Each branch out of one end is
     * joined to the straightest one out of the other (each used once first, then again where one end has more), so an
     * express runs through the central station rather than ending there; it calls at its ends, the central station
     * and the big cities. Where the central station is a terminus (every line from one end) they end there. Once a
     * world, from the plan alone.
     */
    public static List<Service> expresses(Railways rw) {
        if (!rw.hubExpress())
            return List.of();
        List<Service> known = EXPRESSES.get(rw);
        if (known != null)
            return known;
        List<Service> made = List.copyOf(planExpresses(rw));
        EXPRESSES.put(rw, made);
        return made;
    }

    private static List<Service> planExpresses(Railways rw) {
        CitySites.Site centre = rw.centralCity();
        Railways.Hub ch = centre == null ? null : rw.hubOf(centre);
        if (ch == null)
            return List.of();
        int reach = rw.settings().hubReach();
        Map<Integer, List<List<CitySites.Site>>> branches = new HashMap<>();
        for (int end : new int[] { 1, -1 }) {
            Map<Long, CitySites.Site> parent = new HashMap<>();
            Map<Long, Integer> arrived = new HashMap<>(), depth = new HashMap<>();
            List<CitySites.Site> order = new ArrayList<>();
            java.util.ArrayDeque<CitySites.Site> queue = new java.util.ArrayDeque<>();
            for (CitySites.Site p : sorted(rw.partnersOf(centre))) {
                Railways.Attach at = ch.attach().get(Railways.key(p));
                if (at == null || at.end() != end && !ch.terminus())
                    continue;
                visit(rw, centre, p, centre, reach, 1, parent, arrived, depth, order, queue);
            }
            while (!queue.isEmpty()) {
                CitySites.Site s = queue.poll();
                int d = depth.get(Railways.key(s));
                if (d >= EXPRESS_LINES)
                    continue;
                Railways.Hub hs = rw.hubOf(s);
                int in = arrived.get(Railways.key(s));
                for (CitySites.Site q : sorted(rw.partnersOf(s))) {
                    Railways.Attach at = hs.attach().get(Railways.key(q));
                    if (at == null || at.end() != -in)
                        continue; // through only
                    visit(rw, centre, q, s, reach, d + 1, parent, arrived, depth, order, queue);
                }
            }
            // the big cities reached without much of a detour; of those, the furthest out along each way (none has
            // another beyond it)
            Set<Long> fit = new HashSet<>();
            for (CitySites.Site s : order)
                if (big(rw, rw.hubOf(s)) && length(centre, way(centre, s, parent))
                        <= EXPRESS_DETOUR * Math.hypot(s.centreX() - centre.centreX(), s.centreZ() - centre.centreZ()))
                    fit.add(Railways.key(s));
            Set<Long> beyond = new HashSet<>();
            for (int i = order.size() - 1; i >= 0; i--) {
                CitySites.Site s = order.get(i);
                if (beyond.contains(Railways.key(s)) || fit.contains(Railways.key(s))) {
                    CitySites.Site up = parent.get(Railways.key(s));
                    if (up != null && Railways.key(up) != Railways.key(centre))
                        beyond.add(Railways.key(up));
                }
            }
            List<List<CitySites.Site>> ways = new ArrayList<>();
            for (CitySites.Site s : order)
                if (fit.contains(Railways.key(s)) && !beyond.contains(Railways.key(s)))
                    ways.add(way(centre, s, parent));
            ways.sort(java.util.Comparator.comparingDouble((List<CitySites.Site> w) -> -Math.hypot(
                    last(w).centreX() - centre.centreX(), last(w).centreZ() - centre.centreZ()))
                    .thenComparingLong(w -> Railways.key(last(w))));
            branches.put(end, new ArrayList<>(ways.subList(0, Math.min(EXPRESS_BRANCHES, ways.size()))));
            if (ch.terminus())
                break;
        }
        List<List<CitySites.Site>> plus = branches.getOrDefault(1, List.of()), minus = branches.getOrDefault(-1, List.of());
        Map<Long, Service> made = new LinkedHashMap<>();
        // the straightest pairs first, each branch once; then a branch left over with its straightest partner again
        record Pair(int p, int m, double dot) {
        }
        List<Pair> pairs = new ArrayList<>();
        for (int i = 0; i < plus.size(); i++)
            for (int j = 0; j < minus.size(); j++)
                if (disjoint(plus.get(i), minus.get(j))
                        && dot(centre, last(plus.get(i)), last(minus.get(j))) <= EXPRESS_OPPOSITE)
                    pairs.add(new Pair(i, j, dot(centre, last(plus.get(i)), last(minus.get(j)))));
        pairs.sort(java.util.Comparator.comparingDouble(Pair::dot).thenComparingInt(Pair::p).thenComparingInt(Pair::m));
        Set<Integer> usedP = new HashSet<>(), usedM = new HashSet<>();
        for (Pair p : pairs)
            if (!usedP.contains(p.p()) && !usedM.contains(p.m())) {
                usedP.add(p.p());
                usedM.add(p.m());
                add(rw, made, minus.get(p.m()), centre, plus.get(p.p()));
            }
        for (Pair p : pairs)
            if (!usedP.contains(p.p()) || !usedM.contains(p.m())) {
                usedP.add(p.p());
                usedM.add(p.m());
                add(rw, made, minus.get(p.m()), centre, plus.get(p.p()));
            }
        // a branch with no partner (a terminus, or nothing out of the other end): it ends at the central station
        for (int i = 0; i < plus.size(); i++)
            if (!usedP.contains(i))
                add(rw, made, List.of(), centre, plus.get(i));
        for (int j = 0; j < minus.size(); j++)
            if (!usedM.contains(j))
                add(rw, made, minus.get(j), centre, List.of());
        return new ArrayList<>(made.values());
    }

    private static void visit(Railways rw, CitySites.Site centre, CitySites.Site q, CitySites.Site from, int reach,
            int d, Map<Long, CitySites.Site> parent, Map<Long, Integer> arrived, Map<Long, Integer> depth,
            List<CitySites.Site> order, java.util.ArrayDeque<CitySites.Site> queue) {
        long k = Railways.key(q);
        if (k == Railways.key(centre) || parent.containsKey(k)
                || Math.hypot(q.centreX() - centre.centreX(), q.centreZ() - centre.centreZ()) > reach)
            return;
        Railways.Hub hq = rw.hubOf(q);
        if (hq == null || rw.lineBetween(from, q) == null)
            return;
        Railways.Attach back = hq.attach().get(Railways.key(from));
        if (back == null)
            return;
        parent.put(k, from);
        arrived.put(k, back.end());
        depth.put(k, d);
        order.add(q);
        queue.add(q);
    }

    /** The cities from the centre (not included) out to {@code s}, along the search's tree. */
    private static List<CitySites.Site> way(CitySites.Site centre, CitySites.Site s, Map<Long, CitySites.Site> parent) {
        List<CitySites.Site> way = new ArrayList<>();
        for (CitySites.Site at = s; at != null && Railways.key(at) != Railways.key(centre); at = parent.get(Railways.key(at)))
            way.add(0, at);
        return way;
    }

    /** City centre to city centre from the centre along a way. */
    private static double length(CitySites.Site centre, List<CitySites.Site> way) {
        double l = 0;
        CitySites.Site at = centre;
        for (CitySites.Site s : way) {
            l += Math.hypot(s.centreX() - at.centreX(), s.centreZ() - at.centreZ());
            at = s;
        }
        return l;
    }

    private static List<CitySites.Site> sorted(List<CitySites.Site> sites) {
        List<CitySites.Site> s = new ArrayList<>(sites);
        s.sort(java.util.Comparator.comparingLong(Railways::key));
        return s;
    }

    private static CitySites.Site last(List<CitySites.Site> way) {
        return way.get(way.size() - 1);
    }

    private static boolean disjoint(List<CitySites.Site> a, List<CitySites.Site> b) {
        Set<Long> keys = new HashSet<>();
        for (CitySites.Site s : a)
            keys.add(Railways.key(s));
        for (CitySites.Site s : b)
            if (keys.contains(Railways.key(s)))
                return false;
        return true;
    }

    /** -1 for two cities dead opposite each other across the centre, 1 for the same way. */
    private static double dot(CitySites.Site c, CitySites.Site a, CitySites.Site b) {
        double[] ba = bearing(c, a), bb = bearing(c, b);
        return ba[0] * bb[0] + ba[1] * bb[1];
    }

    /** The express from the far end of {@code in} (toward the centre), through the centre, out along {@code out}. */
    private static void add(Railways rw, Map<Long, Service> made, List<CitySites.Site> in, CitySites.Site centre,
            List<CitySites.Site> out) {
        List<CitySites.Site> sites = new ArrayList<>();
        for (int i = in.size() - 1; i >= 0; i--)
            sites.add(in.get(i));
        sites.add(centre);
        sites.addAll(out);
        if (sites.size() < 2)
            return;
        if (Railways.key(sites.get(0)) > Railways.key(sites.get(sites.size() - 1)))
            Collections.reverse(sites);
        List<Call> calls = new ArrayList<>();
        int n = sites.size() - 1;
        for (int i = 0; i <= n; i++) {
            Railways.Hub hub = rw.hubOf(sites.get(i));
            if (hub == null)
                return;
            int a = i == 0 ? 0 : endTo(hub, sites.get(i - 1)), b = i == n ? 0 : endTo(hub, sites.get(i + 1));
            boolean stop = i == 0 || i == n || rw.isCentral(hub.site()) || (a != 0 && a == b) || big(rw, hub);
            calls.add(new Call(hub, a, b, stop));
        }
        long id = 0x5357_4943L ^ (Kind.EXPRESS.ordinal() + 1) * 0x9E3779B97F4A7C15L;
        for (Call c : calls)
            id = mix(id ^ Railways.key(c.hub().site()));
        long key = id == 0 ? 1 : id;
        made.putIfAbsent(key, new Service(Kind.EXPRESS, Collections.unmodifiableList(calls), key));
    }
}
