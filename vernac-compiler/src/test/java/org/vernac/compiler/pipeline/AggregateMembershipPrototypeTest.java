// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.vernac.runtime.BehaviorModification;
import org.vernac.runtime.DomainValidationException;

import static org.junit.jupiter.api.Assertions.*;

class AggregateMembershipPrototypeTest {
    private static final class Stop {
        private int units = 30;
    }

    private record Leg(Stop stop, int limit) {}

    /** Temporary topology adapter using the runtime's candidate storage. */
    private static final class Tour {
        private List<Leg> legs;

        Tour(Leg first, Leg second) {
            legs = List.of(first, second);
        }

        void change(Stop stop, int units, List<Leg> remainingLegs) {
            BehaviorModification.run(this, () -> validate(remainingLegs), () -> {
                if (legs.stream().noneMatch(leg -> leg.stop() == stop)) {
                    throw new IllegalStateException("Stop is outside this tour");
                }
                BehaviorModification.stage(this, "legs", remainingLegs, value -> legs = value);
                BehaviorModification.run(stop, () -> {}, () ->
                        BehaviorModification.stage(stop, "units", units, value -> stop.units = value));
            });
        }

        private void validate(List<Leg> candidate) {
            for (Leg removed : legs) {
                if (candidate.stream().noneMatch(leg -> leg == removed)
                        && candidate.stream().anyMatch(leg -> leg.stop() == removed.stop())) {
                    throw new IllegalStateException("Removed leg still reaches a stop owned by the tour");
                }
            }
            for (Leg leg : candidate) {
                int proposed = BehaviorModification.read(leg.stop(), "units", leg.stop().units);
                if (proposed > leg.limit()) throw new DomainValidationException("Leg limit");
            }
        }
    }

    @Test void diamondRetainsBothPathsOnRejectedWriteAndRejectedDetach() {
        var stop = new Stop();
        var first = new Leg(stop, 80);
        var second = new Leg(stop, 40);
        var tour = new Tour(first, second);
        var original = tour.legs;
        assertThrows(DomainValidationException.class, () -> tour.change(stop, 50, original));
        assertSame(original, tour.legs);
        assertEquals(30, stop.units);

        assertThrows(IllegalStateException.class, () -> tour.change(stop, 35, List.of(first)));
        assertSame(original, tour.legs);
        assertEquals(30, stop.units);
        assertSame(tour.legs.getFirst().stop(), tour.legs.getLast().stop());

        assertThrows(IllegalStateException.class, () -> tour.change(new Stop(), 35, original));
        tour.change(stop, 35, original);
        assertSame(stop, tour.legs.getFirst().stop());
        assertSame(stop, tour.legs.getLast().stop());
        assertEquals(35, stop.units);
    }
}
