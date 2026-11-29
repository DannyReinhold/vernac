// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.lsp;

import org.junit.jupiter.api.Test;
import org.eclipse.lsp4j.*;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RepositoryQuerySymbolsTest {
    final Path root=Path.of("query-workspace").toAbsolutePath();
    final Path model=root.resolve("model/tour.vernac");
    final Path repo=root.resolve("api/repo.vernac");
    final String domain="namespace model; id TourId; value Title(String); aggregate Tour[TourId](Title title) list Tours;";
    VernacProjectSymbols symbols(String text) { return new VernacProjectSymbols(root,Map.of(model,domain,repo,text)); }
    Position at(String text,String marker) { return new Position(0,text.indexOf(marker)+marker.length()); }
    @Test void completesFieldsAndParametersAcrossNamespaces() {
        String prefix="namespace api; import model.*; repository TourRepository for Tour { find Tours named(Title title) ";
        String fields=prefix+"where tit; }";
        var choices=symbols(fields).complete(repo,at(fields,"where tit"));
        assertNotNull(choices);
        assertTrue(choices.stream().anyMatch(c->c.getLabel().equals("title")));
        String params=prefix+"where title = :tit; }";
        assertTrue(symbols(params).complete(repo,at(params,":tit")).stream().anyMatch(c->c.getLabel().equals("title")));
    }
    @Test void completesInsideNestedNegation() {
        String text="namespace api; import model.*; repository TourRepository for Tour { find Tours named(Title title) where title = :title or not (tit); }";
        assertTrue(symbols(text).complete(repo,at(text,"not (tit")).stream().anyMatch(c -> c.getLabel().equals("title")));
        String parameter=text.replace("not (tit)","not (title = :tit)");
        assertTrue(symbols(parameter).complete(repo,at(parameter,"not (title = :tit")).stream().anyMatch(c -> c.getLabel().equals("title")));
    }
    @Test void navigatesFieldAndParameterWithoutConfusingSameNames() {
        String text="namespace api; import model.*; repository TourRepository for Tour { find Tours named(Title title) where title = :title order by title; }";
        var symbols=symbols(text);
        var field=symbols.definition(repo,at(text,"where tit"));
        assertEquals(model.toUri().toString(),field.getFirst().getUri());
        var parameter=symbols.definition(repo,at(text,":tit"));
        assertEquals(repo.toUri().toString(),parameter.getFirst().getUri());
        assertEquals(text.indexOf("Title title")+6,parameter.getFirst().getRange().getStart().getCharacter());
    }
    @Test void offsetQueriesKeepFieldAndParameterNavigation() {
        String text="namespace api; import model.*; repository TourRepository for Tour { find offset Tours paged(Title title) where title = :title order by createdAt desc, id asc counting; }";
        assertEquals(model.toUri().toString(),symbols(text).definition(repo,at(text,"where tit")).getFirst().getUri());
        assertEquals(repo.toUri().toString(),symbols(text).definition(repo,at(text,":tit")).getFirst().getUri());
        String incomplete=text.replace("where title", "where tit");
        assertTrue(symbols(incomplete).complete(repo,at(incomplete,"where tit")).stream().anyMatch(c->c.getLabel().equals("title")));
    }

    @Test void cursorQueriesKeepCrossNamespaceReferencesAndParameterCompletion() {
        String text="namespace api; import model.*; repository TourRepository for Tour { find cursor Tours following(Title title) where title = :title order by createdAt desc, id asc; }";
        assertEquals(model.toUri().toString(),symbols(text).definition(repo,at(text,"where tit")).getFirst().getUri());
        assertEquals(repo.toUri().toString(),symbols(text).definition(repo,at(text,":tit")).getFirst().getUri());
        String partial=text.replace("title = :title","title = :tit");
        assertTrue(symbols(partial).complete(repo,at(partial,":tit")).stream().anyMatch(c->c.getLabel().equals("title")));
    }

    @Test void navigatesAndCompletesReferencedQueryFields() {
        String source = "namespace model; id TourId; id BookingId; value Title(String); "
                + "global aggregate Tour[TourId](Title title); "
                + "global aggregate Booking[BookingId](TourId tour references Tour) list Bookings;";
        String query = "namespace api; import model.*; repository BookingsQuery for Booking { "
                + "find Bookings named(Title title) where tour.title = :title; }";
        var symbols = new VernacProjectSymbols(root, Map.of(model, source, repo, query));
        var position = at(query, "where tour.tit");
        assertEquals(source.indexOf("Title title") + 6,
                symbols.definition(repo, position).getFirst().getRange().getStart().getCharacter());
        var completion = symbols.complete(repo, position).stream()
                .filter(item -> item.getLabel().equals("tour.title")).findFirst().orElseThrow();
        var edit = completion.getTextEdit().getLeft();
        assertEquals("tour.title", edit.getNewText());
        assertEquals(query.indexOf("tour.title"), edit.getRange().getStart().getCharacter());
        assertEquals(query.indexOf("tour.title") + "tour.title".length(), edit.getRange().getEnd().getCharacter());
        String ordered = query.replace("where tour.title = :title", "where id = :title order by tour.title");
        var order = new VernacProjectSymbols(root, Map.of(model, source, repo, ordered));
        assertTrue(order.complete(repo, at(ordered, "order by tour.tit")).stream()
                .anyMatch(item -> item.getLabel().equals("tour.title")));
    }
}
