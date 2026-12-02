// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr;

import java.util.List;
import java.util.Map;

/** Dependency-free checks run by Gradle's check task. */
public final class MtrCapacityChecks {
    private static final MtrCapacity.Point A = new MtrCapacity.Point(0, 0, 0);
    private static final MtrCapacity.Point B = new MtrCapacity.Point(1, 0, 0);
    private static final MtrCapacity.Turn POCKET = new MtrCapacity.Turn(A, B);

    public static void run() {
        require(MtrCapacity.fleetFrequency(500, 5) == 2, "fleet ceiling rounds down");
        require(new MtrCapacity.Turn(B, A).equals(POCKET), "both directions share the pocket");

        var local = service(1, false, 4, 500, 5, 2);
        var fast = service(2, true, 2, 400, 4, 1);
        local.limitFleet();
        var loads = MtrCapacity.limitTurns(List.of(fast, local), 1.2);
        require(local.applied == 1 && fast.applied == 2, "a shared pocket trims Local service first");
        require(loads.requested().get(POCKET) == 10 && loads.applied().get(POCKET) == 4, "load sums both duties");
        require(local.bindingTurns.contains(POCKET), "report the pocket that reduced frequency");

        var unschedulable = service(3, false, 1, 0, -1, 0);
        var shortFleet = service(4, false, 1, 201, 1, 2);
        var unlimited = service(5, false, 8, 1000, 0, 0);
        for (var service : List.of(unschedulable, shortFleet, unlimited))
            service.limitFleet();
        require(!unschedulable.fleetShortfall.isEmpty(), "manual-only fleet cannot serve even f=1");
        require(shortFleet.applied == 1 && !shortFleet.fleetShortfall.isEmpty(), "report residual fleet shortfall");
        require(unlimited.applied == 8 && unlimited.fleetShortfall.isEmpty(), "unlimited fleet has no ceiling");
        require(MtrCapacity.limitTurns(List.of(shortFleet), 0.3).applied().get(POCKET) == 2,
                "report actual load when a pocket still exceeds budget at f=1");

        // A clock-face depot's departures are fixed: they load the pocket but only frequency services are trimmed.
        var clockFace = service(6, false, 4, 5000, 1, 2);
        clockFace.fixed = true;
        clockFace.limitFleet();
        var frequency = service(7, false, 4, 500, 5, 2);
        var shared = MtrCapacity.limitTurns(List.of(clockFace, frequency), 1.2);
        require(clockFace.applied == 4 && clockFace.fleet.isEmpty(), "a fixed service is neither fleet- nor pocket-trimmed");
        require(frequency.applied == 1 && shared.applied().get(POCKET) == 10, "frequency service absorbs the cut");
    }

    private static MtrCapacity.Service service(long id, boolean fast, int frequency, double seconds,
            long trains, int turns) {
        return new MtrCapacity.Service(id, "depot " + id, fast, frequency, frequency,
                new MtrCapacity.Duty(seconds, trains, turns == 0 ? Map.of() : Map.of(POCKET, turns)));
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}
