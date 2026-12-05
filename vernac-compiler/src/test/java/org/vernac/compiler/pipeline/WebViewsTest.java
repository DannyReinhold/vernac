// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.compiler.analyzer.SemanticValidationException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class WebViewsTest {
    @TempDir Path directory;

    private static final String SOURCE = """
            namespace house;
            id RoomId;
            value RoomName(String);
            aggregate Room[RoomId](RoomName name);
            value RoomSummary(String name);
            usecase Read() returns RoomSummary behavior { execute java { return RoomSummary.of("Kitchen"); } }
            usecase Add(RoomName name) behavior { execute java {} }

            component Name(String value) { text value; }
            view Rooms(RoomModel rooms) {
                page "Rooms & details" layout workspace theme "/house.css" {
                    heading "Rooms";
                    include Name(rooms.name);
                    form submit HouseWeb.add {
                        textField name label "Room name";
                        button "Save" variant primary;
                    }
                }
            }

            adapter HouseWeb inbound mvc uses Read read, Add add {
                base "/rooms";
                error view "problem";
                schema RoomModel(String name);
                mapping projectRoom: RoomModel <- RoomSummary { name <- source.name; }
                index {
                    GET "/";
                    execute read {}
                    render Rooms model rooms as RoomModel using projectRoom;
                }
                add {
                    POST "/";
                    form String name;
                    execute add { name <- form.name; }
                    redirect index message "Saved.";
                    errors { when validation then redisplay index status 422 "INVALID" "Check the name."; }
                }
            }
            """;

    @Test
    void rendersTheMappedModelAndBindsFormsToNamedEndpoints() throws IOException {
        var file = directory.resolve("house/rooms.vernac");
        Files.createDirectories(file.getParent());
        Files.writeString(file, SOURCE);
        var compiler = new VernacCompiler();
        var project = compiler.analyzeProject(directory);
        String html = project.webTemplates().get("vernac-generated/house/Rooms.html");
        assertNotNull(html);
        assertTrue(html.contains("Rooms &amp; details"));
        assertTrue(html.contains("th:text=\"$" + "{rooms.name()}\""));
        assertTrue(html.contains("th:action=\"@{/rooms}\""));
        assertTrue(html.contains("name=\"name\""));
        var generated = compiler.compileProject(directory).generatedFiles().toString();
        assertTrue(generated.contains("HouseWebMappings.projectRoom(__result)"));
        assertTrue(generated.contains("MvcResponses.redirect(\"/rooms\""));
    }

    @Test
    void generatedPageFragmentUsesThePageModelContract() throws IOException {
        var file = directory.resolve("house/rooms.vernac");
        Files.createDirectories(file.getParent());
        var source = SOURCE.replace("render Rooms model", "render fragment Rooms model");
        Files.writeString(file, source);
        var compiler = new VernacCompiler();
        var result = compiler.compileProject(directory);
        assertTrue(result.generatedFiles().toString().contains("vernac-generated/house/Rooms :: content"));
        assertTrue(compiler.analyzeProject(directory).webTemplates()
                .get("vernac-generated/house/Rooms.html").contains("th:fragment=\"content\""));
        Files.writeString(file, source.replace("fragment Rooms", "fragment UnknownPage"));
        var failure = assertThrows(SemanticValidationException.class, () -> compiler.compileProject(directory));
        assertTrue(failure.getMessage().contains("Unknown Vernac page view"));
    }

    @Test
    void navigationAndFormatterUseTheSameViewSyntax() throws IOException {
        var file = directory.resolve("house/rooms.vernac");
        Files.createDirectories(file.getParent());
        Files.writeString(file, SOURCE);
        var compiler = new VernacCompiler();
        var refs = new org.vernac.compiler.tooling.VernacTypeReferences().build(
                compiler.readProject(directory), file, java.util.Map.of(file, SOURCE));
        assertTrue(refs.stream().anyMatch(ref -> ref.target().name().equals("Rooms")
                && SOURCE.substring(ref.start(), ref.end()).equals("Rooms")));
        assertTrue(refs.stream().anyMatch(ref -> ref.target().name().equals("Name")));
        assertTrue(refs.stream().anyMatch(ref -> ref.target().name().equals("index")));
        String formatted = org.vernac.compiler.format.VernacFormatter.format(SOURCE);
        assertEquals(formatted, org.vernac.compiler.format.VernacFormatter.format(formatted));
        assertDoesNotThrow(() -> compiler.compileSource(formatted));
    }

    @Test
    void rendersStyledSemanticContentAndRejectsInvalidPresentationBindings() throws IOException {
        var styled = SOURCE.replace("heading \"Rooms\";", """
                group section style summary {
                    copy h2 style title "Room & details";
                    copy span style name rooms.name;
                }
                """).replace("HouseWeb.add {", "HouseWeb.add style addRoom {")
                .replace("label \"Room name\";", "label \"Room name\" placeholder \"A & B\" maxLength 30;");
        var file = directory.resolve("house/rooms.vernac");
        Files.createDirectories(file.getParent());
        Files.writeString(file, styled);
        var compiler = new VernacCompiler();
        var html = compiler.analyzeProject(directory).webTemplates().get("vernac-generated/house/Rooms.html");
        assertTrue(html.contains("<section class=\"summary\">"));
        assertTrue(html.contains("<h2 class=\"title\">Room &amp; details</h2>"));
        assertTrue(html.contains("<span class=\"name\" th:text="));
        assertTrue(html.contains("<form class=\"addRoom\""));
        assertTrue(html.contains("placeholder=\"A &amp; B\" maxlength=\"30\""));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(styled.replace("group section", "group script")));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(styled.replace("copy h2", "copy script")));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(styled.replace("maxLength 30", "maxLength 0")));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(styled.replace("copy span style name rooms.name;", "count rooms style total;")));
    }

    @Test
    void compilesTypedControlsForCreateEditAndFilterForms() throws IOException {
        var source = """
                namespace house;
                id RoomId;
                value Choice(String code, String caption) list Choices;
                value FormData(Choices, String title, String? description, boolean accepted);
                usecase Read() returns FormData behavior {
                    execute java { return FormData.of(Choices.of(Choice.of("kitchen", "Kitchen")), "Draft", true); }
                }
                usecase StoreRoom() behavior { execute java {} }
                adapter House inbound mvc uses Read, StoreRoom {
                    base "/rooms";
                    error view "problem";
                    board { GET "/"; query String? search blank absent;
                        execute read {} render Board model data; }
                    save { POST "/"; query String originQuery; form String title; form String? description blank absent;
                        form String? location blank absent; form String category;
                        form boolean accepted default "false"; form String origin; form LocalDate date;
                        execute storeRoom {} redirect when form.origin equals "board" then board otherwise detail;
                    }
                    detail { GET "/detail"; render "detail"; }
                }
                view Board(FormData data) {
                    page "Rooms" {
                        form submit House.board {
                            inputField search as search label "Filter";
                            button "Search";
                        }
                        form submit House.save {
                            query originQuery <- data.title;
                            textField title label "Title" initial data.title;
                            textarea description label "Description" rows 6 initial data.description;
                            selectField location label "Location" { options data.choices value code label caption; }
                            radioGroup category label "Category" { option "a" label "A"; option "b" label "B"; }
                            checkbox accepted label "Accepted" initial data.accepted;
                            hiddenField origin initial data.title;
                            inputField date as date label "Date";
                            button "Save";
                        }
                    }
                }
                """;
        var file = directory.resolve("house/rooms.vernac");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        String html = new VernacCompiler().analyzeProject(directory).webTemplates().get("vernac-generated/house/Board.html");
        assertTrue(html.contains("method=\"get\""));
        assertTrue(html.contains("originQuery=${data.title()}"));
        assertTrue(html.contains("<textarea name=\"description\" rows=\"6\""));
        assertTrue(html.contains("<select name=\"location\""));
        assertTrue(html.contains("th:each=\"vernacViewItem"));
        assertTrue(html.contains("<fieldset><legend>Category</legend>"));
        assertTrue(html.contains("type=\"checkbox\" name=\"accepted\" value=\"true\""));
        assertTrue(html.contains("type=\"date\" name=\"date\""));
        assertTrue(html.contains("type=\"hidden\" name=\"origin\""));
        var compiler = new VernacCompiler();
        for (var invalid : new String[] {
                source.replace("form String origin", "sensitive form String origin"),
                source.replace("when form.origin", "when form.missing"),
                source.replace("otherwise detail", "otherwise save"),
                source.replace("rows 6", "rows 0"),
                source.replace("label caption;", "label missing;"),
                source.replace("default \"false\"", "default \"true\""),
                source.replace("as date label", "as email label"),
                source.replace("form String? description blank absent", "form String description blank absent")}) {
            assertThrows(SemanticValidationException.class, () -> compiler.compileSource(invalid));
        }
    }

    @Test
    void composesSlotsAndChecksNamedLinks() throws IOException {
        var source = """
                namespace house;
                id RoomId;
                value Card(RoomId, String filter, boolean editable);
                usecase Details(RoomId) returns Card behavior {
                    execute java { return Card.of(roomId, "active", true); }
                }
                adapter House inbound mvc uses Details {
                    base "/rooms";
                    error view "problem";
                    detail { GET "/{id}"; path UUID id; query String? filter;
                        execute details { roomId <- path.id; } render Detail model card; }
                }
                component Shell(Card frame) {
                    slot toolbar { text "Default toolbar"; }
                    group section style content { slot main; }
                }
                view Detail(Card card) {
                    page "Details" {
                        include Shell(card) {
                            fill main {
                                when card.editable is true { text "Editable"; } otherwise { text "Read only"; }
                                link "Open" to House.detail {
                                    path id <- card.roomId.value;
                                    query filter <- card.filter;
                                }
                            }
                        }
                    }
                }
                """;
        var file = directory.resolve("house/views.vernac");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        var compiler = new VernacCompiler();
        String html = compiler.analyzeProject(directory).webTemplates().get("vernac-generated/house/Detail.html");
        assertTrue(html.contains("Default toolbar"));
        assertTrue(html.contains("th:unless=\"${card.editable() == true}\""));
        assertTrue(html.contains("@{/rooms/{id}(id=${card.roomId().value()},filter=${card.filter()})}"));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(source.replace("fill main", "fill missing")));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(source.replace("path id <- card.roomId.value;", "")));
    }

    @Test
    void generatesAStaleEditCheckBeforeSaving() {
        var source = """
                namespace house;
                id RoomId;
                value Title(String);
                value EditVersion(long);
                aggregate Room[RoomId](mut Title);
                repository Rooms for Room {}
                usecase ReadVersion(RoomId) returns EditVersion uses Rooms behavior {
                    execute vernac {
                        let room = rooms byId: roomId.
                        return EditVersion longValue: (room persistedVersion).
                    }
                }
                usecase ConfirmEdit(RoomId, EditVersion) uses Rooms behavior {
                    execute vernac {
                        let room = rooms byId: roomId expectedVersion: (editVersion longValue).
                        rooms save: room.
                    }
                }
                """;
        var generated = new VernacCompiler().compileSource(source).generatedFiles().toString();
        assertTrue(generated.contains("persistenceState().version()"), generated);
        assertTrue(generated.contains("persistenceState().requireVersion"), generated);
    }

    @Test
    void rejectsAggregateModelsAndUnknownFieldAndActionBindings() {
        var compiler = new VernacCompiler();
        for (String invalid : new String[] {
                SOURCE.replace("RoomModel rooms", "Room rooms"),
                SOURCE.replace("rooms.name", "rooms.unknown"),
                SOURCE.replace("HouseWeb.add", "HouseWeb.index"),
                SOURCE.replace("textField name", "textField unknown"),
                SOURCE.replace("render Rooms", "render Missing")
        }) {
            assertThrows(SemanticValidationException.class, () -> compiler.compileSource(invalid));
        }
    }
}
