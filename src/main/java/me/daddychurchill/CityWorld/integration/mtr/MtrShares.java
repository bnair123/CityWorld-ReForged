package me.daddychurchill.CityWorld.integration.mtr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import me.daddychurchill.CityWorld.worldgen.Railways;

/**
 * Which platform on its side a service passing through a station stops at (7.4 round 31). Each route keeps one
 * platform a stop (MTR works its path out once), so a busy station's through services are shared out over the
 * platforms of each side by how busy each would be: a Local counts 2 (it runs twice as often as an Intercity or
 * ICE), and a train that starts, ends or turns back here counts three times over on the innermost platform, where it
 * stands to reverse. Before, a hash of the service picked among the outer platforms only: at BrandestNewestDay's
 * central station three services shared platform 6 (a train every 28 s at a 67 s headway) while platform 3 stood
 * empty, and the ICE trains queued outside. From the plan alone, so the same world always shares them the same way.
 */
final class MtrShares {
    private MtrShares() {
    }

    private record Key(long hub, int side, int platforms) {
    }

    private static final Map<Railways, Map<Key, Map<Long, Integer>>> SHARES = Collections
            .synchronizedMap(new WeakHashMap<>());

    /**
     * The slot (0 the innermost, counting out) of {@code platforms} on side {@code side} (+1 or -1 of the station's
     * across axis) for this service passing through.
     */
    static int slot(Railways rw, Railways.Hub hub, long service, int side, int platforms) {
        if (platforms <= 1)
            return 0;
        if (rw != null) {
            Key key = new Key(Railways.key(hub.site()), side, platforms);
            Map<Key, Map<Long, Integer>> byHub = SHARES.computeIfAbsent(rw, r -> Collections.synchronizedMap(new HashMap<>()));
            Map<Long, Integer> share = byHub.computeIfAbsent(key, k -> plan(rw, hub, side, platforms));
            Integer slot = share.get(service);
            if (slot != null)
                return slot;
        }
        // not in the plan (no railways): one of the outer platforms by the service, as before round 31
        long h = service * 0x9E3779B97F4A7C15L ^ (long) hub.x(0, 0) * 31 ^ (long) hub.z(0, 0);
        return 1 + (int) Math.floorMod(h ^ h >>> 29, (long) platforms - 1);
    }

    private record Through(long id, int weight) {
    }

    private static Map<Long, Integer> plan(Railways rw, Railways.Hub hub, int side, int platforms) {
        double[] load = new double[platforms];
        List<Through> through = new ArrayList<>();
        long here = Railways.key(hub.site());
        int s = hub.side();
        for (MtrServices.Service service : MtrServices.servicesAt(rw, hub.site()))
            for (MtrServices.Call call : service.calls()) {
                if (!call.stops() || Railways.key(call.hub().site()) != here)
                    continue;
                int weight = service.kind() == MtrServices.Kind.LOCAL ? 2 : 1;
                if (hub.pockets())
                    // a bypass station with turn-back pockets (7.4 round 32): a train ending or turning back here
                    // arrives on one side and leaves from the other, like one passing through, and reverses off
                    // the platforms
                    through.add(new Through(service.id(), weight));
                else if (call.in() == 0 || call.out() == 0 || call.turnsBack()) {
                    // starts, ends or turns back: the innermost platform of the side it arrives at, both ways
                    int arrives = call.in() == 0 ? -call.out() * s : -call.in() * s;
                    if (Integer.signum(arrives) == side)
                        load[0] += 3 * weight;
                } else
                    through.add(new Through(service.id(), weight));
                break;
            }
        // the busiest first, each onto the least busy platform (an outer one where they tie)
        through.sort(Comparator.comparingInt(Through::weight).reversed().thenComparingLong(Through::id));
        Map<Long, Integer> share = new HashMap<>();
        for (Through t : through) {
            int best = platforms - 1;
            for (int i = platforms - 1; i >= 0; i--)
                if (load[i] + (i == 0 ? 0.5 : 0) < load[best] + (best == 0 ? 0.5 : 0))
                    best = i;
            load[best] += t.weight();
            share.put(t.id(), best);
        }
        return share;
    }
}
