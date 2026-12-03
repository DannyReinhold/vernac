// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import org.vernac.compiler.testutil.InMemoryJavaCompiler;

class AggregateInvariantBaselineTest {
    @Test void validatesWholeGraphAndRejectsNestedFailures() throws Exception {
        var generated = new VernacCompiler().compileSource("""
                namespace inquiry;
                id TourId; id LegId; id StopId; value Units(int);
                entity Stop[StopId](mut Units units)
                validates { require java (self.units().intValue() >= 0, "negative"); }
                behavior { modify void change(Units n) java { self.units(n); } };
                entity Leg[LegId](Stop stop, Units limit)
                validates { require java (self.stop().units().intValue() <= self.limit().intValue(), "leg limit"); };
                aggregate Route[TourId](mut Leg? first, mut Leg? second)
                behavior {
                    modify void deliver(Units units) java { self.first().orElseThrow().stop().change(units); }
                    modify void replaceFirst(Leg? next) java { self.first(next); }
                    modify void detach() java { self.first(null); self.second(null); }
                    modify void attachAndChange(Leg leg, Leg second, Units next) java {
                        self.first(leg); self.second(second); leg.stop().change(next);
                    }
                    modify void failAttach(Leg leg) java {
                        self.first(leg); throw new IllegalArgumentException("rejected");
                    }
                };
                aggregate Tour[TourId](Leg leg, Stop primaryStop, mut Units capacity)
                validates { require self leg stop units intValue <= self capacity intValue else TourLimit. }
                behavior {
                    modify void deliver(Units n) java { self.leg().stop().change(n); }
                    modify void deliverNative(Units n) vernac {
                        self primaryStop change: n.
                    }
                    read int accidentalWrite(Units n) java { self.leg().stop().change(n); return self.leg().stop().units().intValue(); }
                    modify void swallowReadWrite(Units n) java {
                        self.capacity(n);
                        try { self.accidentalWrite(n); }
                        catch (IllegalStateException expected) { }
                    }
                    modify void catchBadInput(Units n) java {
                        self.capacity(n);
                        try { self.leg().stop().change(null); }
                        catch (org.vernac.runtime.DomainValidationException e) { }
                    }
                };
                """);
        var sources = new LinkedHashMap<String,String>();
        generated.generatedFiles().forEach(f -> sources.put(f.packageName() + "." + f.typeSpec().name(), f.toString()));
        sources.put("inquiry.Cases", """
                package inquiry;
                import inquiry.domain.*;
                import org.vernac.runtime.DomainValidationException;
                public class Cases {
                    static void expect(boolean value) { if (!value) throw new AssertionError(); }
                    static Tour tour(int cap, int legLimit) {
                        var stop = Stop.create(Units.of(30));
                        return Tour.create(Leg.create(stop, Units.of(legLimit)), stop, Units.of(cap));
                    }
                    static void membershipLifecycle() {
                        var stop = Stop.create(Units.of(30));
                        var first = Leg.create(stop, Units.of(80));
                        var second = Leg.create(stop, Units.of(35));
                        Route route = Route.create(first, second);
                        try { route.deliver(Units.of(36)); throw new AssertionError("shared parent limit"); }
                        catch (DomainValidationException expected) { }
                        expect(stop.units().intValue() == 30);
                        try { route.replaceFirst(null); throw new AssertionError("partial detach"); }
                        catch (IllegalStateException expected) { }
                        expect(route.first().orElseThrow() == first && route.second().orElseThrow() == second);
                        try { Route.create(first, null); throw new AssertionError("second owner"); }
                        catch (IllegalStateException expected) { }
                        route.detach();
                        stop.change(Units.of(31));
                        try { route.failAttach(first); throw new AssertionError("failed attachment"); }
                        catch (IllegalArgumentException expected) { }
                        expect(route.first().isEmpty());
                        stop.change(Units.of(32));
                        try { route.attachAndChange(first, second, Units.of(-1)); throw new AssertionError("invalid child"); }
                        catch (DomainValidationException expected) { }
                        expect(route.first().isEmpty() && stop.units().intValue() == 32);
                        Route other = Route.create();
                        route.attachAndChange(first, second, Units.of(35));
                        expect(route.first().orElseThrow() == first && stop.units().intValue() == 35);
                        try { other.replaceFirst(first); throw new AssertionError("other root"); }
                        catch (IllegalStateException expected) { }
                        expect(other.first().isEmpty());
                    }
                    public static void run() {
                        Tour a = tour(40, 55);
                        Stop retained = a.leg().stop();
                        var initialTime = a.updatedAt();
                        a.deliverNative(Units.of(31));
                        expect(a.primaryStop() == retained && retained.units().intValue() == 31);
                        a.deliverNative(Units.of(30));
                        initialTime = a.updatedAt();
                        try { a.deliver(Units.of(50)); throw new AssertionError(); }
                        catch (DomainValidationException expected) { }
                        expect(retained.units().intValue() == 30 && a.updatedAt().equals(initialTime));
                        try { retained.change(Units.of(50)); throw new AssertionError(); }
                        catch (IllegalStateException expected) { }
                        expect(retained.units().intValue() == 30 && a.capacity().intValue() == 40 && a.updatedAt().equals(initialTime));
                        Tour b = tour(100, 40);
                        try { b.deliver(Units.of(50)); throw new AssertionError(); }
                        catch (DomainValidationException expected) { }
                        expect(b.leg().stop().units().intValue() == 30 && b.leg().limit().intValue() == 40);
                        Tour c = tour(40, 55);
                        try { c.accidentalWrite(Units.of(50)); throw new AssertionError(); }
                        catch (IllegalStateException expected) { }
                        expect(c.primaryStop().units().intValue() == 30);
                        try { c.swallowReadWrite(Units.of(35)); throw new AssertionError(); }
                        catch (IllegalStateException expected) { }
                        expect(c.primaryStop().units().intValue() == 30 && c.capacity().intValue() == 40);
                        Tour d = tour(40, 55);
                        try { d.catchBadInput(Units.of(60)); throw new AssertionError(); }
                        catch (IllegalStateException expected) { expect(expected.getCause() instanceof DomainValidationException); }
                        expect(d.capacity().intValue() == 40);
                        membershipLifecycle();
                    }
                }
                """);
        var compiled = InMemoryJavaCompiler.compile(sources);
        if (!compiled.success()) throw new AssertionError(compiled.diagnostics());
        compiled.loadClass("inquiry.Cases").getMethod("run").invoke(null);
    }
}
