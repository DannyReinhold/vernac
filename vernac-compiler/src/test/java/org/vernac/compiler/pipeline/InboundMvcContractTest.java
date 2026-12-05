// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.modules.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

class InboundMvcContractTest {
    @TempDir Path temporary;
    private final VernacCompiler compiler = new VernacCompiler();
    private static final String MODEL =
            """
            namespace example;
            id ItemId; value Text(String); value Reason = ALREADY_DONE;
            usecase Read() returns Text behavior { execute java { return Text.of("page"); } }
            usecase Write(Text) returns ItemId behavior { execute java { return ItemId.create(); } }
            usecase Nothing() behavior { execute java {} }
            """;

    private String adapter(String endpoints) {
        return MODEL
                + "adapter Web inbound mvc uses Read read, Write write, Nothing nothing {base"
                + " \"/\";error view \"problem\";"
                + endpoints
                + "}";
    }

    @Test
    void templateRouteAccessAppliesToTheDeclaredMethodAndPath() {
        var source = """
                namespace example;
                adapter Pages inbound mvc {
                    access public;
                    home { GET "/"; render "home"; }
                }
                """;
        var generated = compiler.compileSource(source).generatedFiles().toString();
        assertTrue(generated.contains("HttpMethod.GET"));
        assertTrue(generated.contains("MvcResponses.view(\"home\", 200, null, null, MvcInputs.empty())"));
        assertTrue(generated.contains("permitAll()"));
        var protectedPage = compiler.compileSource(source.replace("access public", "access authenticated"))
                .generatedFiles().toString();
        assertTrue(protectedPage.contains("SecurityContextHolder"));
        assertFalse(protectedPage.contains("permitAll()"));
        assertThrows(SemanticValidationException.class,
                () -> compiler.compileSource(source.replace("GET", "POST")));
    }

    @Test
    void textAttachmentUsesADeclaredStringFieldAndAStaticFilename() {
        String endpoint = "download {GET \"/file\";execute read {} export \"note.txt\" from content;}";
        String source = adapter(endpoint).replace("value Text(String)", "value Text(String content)");
        String generated = compiler.compileSource(source).generatedFiles().toString();
        assertTrue(generated.contains("MvcResponses.attachment(\"note.txt\", __result.content())"));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(source.replace("note.txt", "../note.txt")));
        assertThrows(SemanticValidationException.class, () -> compiler.compileSource(source.replace("from content", "from missing")));
    }

    @Test
    void binaryAttachmentUsesAnAuthenticatedGetAndAnExactVersionField() {
        String source = """
                namespace example;
                value Download(UUID version);
                value Lookup(UUID uuid);
                usecase Read(Lookup lookup) returns Download behavior {
                    execute java { return Download.of(lookup.uuid()); }
                }
                adapter Web inbound mvc uses Read read {
                    base "/";
                    access authenticated;
                    error view "problem";
                    download {
                        GET "/files/{id}";
                        path UUID id;
                        execute read { lookup <- path.id; }
                        export "document.pdf" from version binary;
                    }
                }
                """;
        String generated = compiler.compileSource(source).generatedFiles().toString();
        assertTrue(generated.contains("AttachmentStorage __attachmentStorage"));
        assertTrue(generated.contains("application/octet-stream"));
        assertTrue(generated.contains("new MvcResponses.ApprovedVersion(__result.version(), \"document.pdf\")"));
        String dynamic = source.replace("UUID version);", "UUID version, String filename);")
                .replace("lookup.uuid())", "lookup.uuid(), \"document.pdf\")")
                .replace("export \"document.pdf\"", "export filename");
        String dynamicJava = compiler.compileSource(dynamic).generatedFiles().toString();
        assertTrue(dynamicJava.contains("new MvcResponses.ApprovedVersion(__result.version(), __result.filename())"));
        assertThrows(SemanticValidationException.class,
                () -> compiler.compileSource(dynamic.replace("export filename", "export version")));
        assertThrows(SemanticValidationException.class,
                () -> compiler.compileSource(dynamic.replace("version binary", "version")));
        for (String invalid : List.of(
                source.replace("access authenticated", "access public"),
                source.replace("GET", "POST"),
                source.replace("document.pdf", "../document.pdf"),
                source.replace("from version", "from missing"))) {
            assertThrows(SemanticValidationException.class, () -> compiler.compileSource(invalid));
        }
    }

    @Test
    void multipartRequiresAuthenticatedSubmissionAndSeparatesReservationFromRegistration() {
        String source = """
                namespace example;
                value Reservation(UUID version);
                value Lookup(UUID uuid);
                usecase Reserve(Lookup lookup) returns Reservation behavior {
                    execute java { return Reservation.of(lookup.uuid()); }
                }
                usecase Register(Lookup lookup) behavior { execute java {} }
                adapter Web inbound mvc uses Reserve allocate, Register register {
                    base "/";
                    access authenticated;
                    error view "problem";
                    submit {
                        POST "/files/{id}";
                        path UUID id;
                        upload "file" maxBytes 1024 reserve allocate { lookup <- path.id; } version version;
                        execute register { lookup <- upload.version; }
                        redirect "/";
                    }
                }
                """;
        var generated = compiler.compileSource(source).generatedFiles().toString();
        assertTrue(generated.contains("multipart/form-data"));
        assertTrue(generated.contains("AttachmentUpload.submit"));
        for (String invalid : List.of(
                source.replace("access authenticated", "access public"),
                source.replace("1024", "0"),
                source.replace("upload \"file\"", "upload \"not a name\""),
                source.replace("version version", "version missing"),
                source.replace("lookup <- upload.version", "lookup <- path.id"),
                source.replace("lookup <- path.id", "lookup <- upload.version"))) {
            assertThrows(SemanticValidationException.class, () -> compiler.compileSource(invalid));
        }
    }

    private static final String BOARD =
            "board {GET \"/\";execute read {} render \"board\" model page;}";

    @Test
    void reportsDeterministicLiteralAndVariableOverlapWithoutRejectingTheProject() throws IOException {
        var source = temporary.resolve("example/model.vernac");
        Files.createDirectories(source.getParent());
        Files.writeString(source, adapter("""
                fresh { GET "/tickets/new"; render "new"; }
                ticket { GET "/tickets/{id}"; path String id; execute read {} render "ticket" model page; }
                """));
        var result = compiler.compileProject(temporary);
        assertTrue(result.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.message().contains("more specific path wins: GET /tickets/new")));
    }

    @Test
    void rejectsFragmentSelectorsThatAreNotLiteralNames() {
        for (String selector : List.of("board", "../board :: panel", "board :: panel(value=1)")) {
            for (String endpoint : List.of(
                    "board { GET \"/\"; render fragment \"%s\"; }".formatted(selector),
                    "board { GET \"/\"; render \"board\"; errors { when validation then render fragment \"%s\" status 422; } }".formatted(selector))) {
                var failure = assertThrows(SemanticValidationException.class,
                        () -> compiler.compileSource(adapter(endpoint)));
                assertTrue(failure.getMessage().contains("literal template path and fragment name"));
            }
        }
    }

    @Test
    void generatesViewsFormsRedirectsAndTypedSharedErrorSelectors() {
        var result =
                compiler.compileSource(
                        adapter(
                                BOARD
                                        + """
                                        create {
                                            POST "/items";
                                            form String title;
                                            sensitive form String? password;
                                            form boolean accepted default "false";
                                            execute write { text <- form.title; }
                                            redirect "/" message "Saved.";
                                            errors {
                                                when validation then redisplay board status 422 "BAD_TITLE" "Check the title.";
                                                when rejection Reason.ALREADY_DONE then render "conflict" status 409;
                                                when integration remote TIMEOUT then render "problem" status 503 "DEPENDENCY_DOWN" "Try later.";
                                            }
                                        }
                                        """));
        String java =
                result.generatedFiles().stream().map(Object::toString).reduce("", String::concat);
        assertTrue(java.contains("@Controller"));
        assertFalse(java.contains("@RestController"));
        assertTrue(java.contains("Text.of(__wire0)"));
        assertTrue(java.contains("inputs.required(\"form.accepted\", \"false\")"));
        assertTrue(
                java.contains("new MvcInputs.Binding(\"form\", \"password\", \"password\", true)"));
        assertTrue(java.contains("MvcResponses.redisplay(() -> __board(inputs.forLoader("));
        assertTrue(java.contains("InboundHttpErrors.rejection(error, Reason.ALREADY_DONE)"));
        assertTrue(java.contains("IntegrationCategory.TIMEOUT"));
        assertFalse(
                result.generatedFiles().stream()
                        .filter(f -> f.typeSpec().name().equals("Web"))
                        .findFirst()
                        .orElseThrow()
                        .toString()
                        .contains("@Transactional"));
    }

    @Test
    void redisplayFeedbackRequiresDistinctDeclaredFormFields() {
        String endpoints = BOARD + """
                edit { POST "/edit"; form String title; form String? note; query String? filter;
                    execute write { text <- form.title; }
                    redirect "/";
                    errors { when validation then redisplay board status 422 field title field note; }
                }
                """;
        assertDoesNotThrow(() -> compiler.compileSource(adapter(endpoints)));
        for (String invalid : List.of("field title field title", "field title field filter", "field title field unknown")) {
            assertThrows(SemanticValidationException.class,
                    () -> compiler.compileSource(adapter(endpoints.replace("field title field note", invalid))), invalid);
        }
    }

    @Test
    void requiresAFormBoundedValueObjectWithScalarColumns() {
        String source = """
                namespace example;
                value Line(String title, int quantity) list Lines;
                usecase Write(Lines lines) behavior { execute java {} }
                adapter Page inbound mvc uses Write write {
                    error view "problem";
                    save { POST "/"; form rows 5 Line lines;
                        execute write { lines <- form.lines; } redirect "/"; }
                }
                """;
        assertDoesNotThrow(() -> compiler.compileSource(source));
        for (String invalid : List.of(
                source.replace("rows 5", "rows 0"),
                source.replace("form rows", "query rows"),
                source.replace("Line lines", "int lines"),
                source.replace("int quantity", "Line quantity"),
                source.replace("Line lines;", "Line lines; query int shadow named \"lines[0].quantity\";"))) {
            assertThrows(SemanticValidationException.class, () -> compiler.compileSource(invalid), invalid);
        }
    }

    @Test
    void rejectsIncompleteOrUnsafeNamedRedirectBindings() {
        String endpoints = """
                item { GET "/items/{id}"; path UUID id; execute read {} render "item" model item; }
                create { POST "/items"; form String title; execute write { text <- form.title; }
                    redirect item { id <- result; }; }
                """;
        assertDoesNotThrow(() -> compiler.compileSource(adapter(endpoints)));
        for (String altered : List.of(
                endpoints.replace("item { id <- result; }", "item"),
                endpoints.replace("id <- result;", "unknown <- result;"),
                endpoints.replace("id <- result;", "id <- result; id <- result;"),
                endpoints.replace("id <- result;", "id <- form.title;"),
                endpoints.replace("id <- result;", "id <- path.missing;"),
                endpoints.replace("path UUID id;", "path String id;"),
                endpoints.replace("GET", "POST"),
                endpoints.replace("path UUID id;", "path UUID id; query int page;"))) {
            assertThrows(SemanticValidationException.class, () -> compiler.compileSource(adapter(altered)), altered);
        }
    }

    @Test
    void explainsHowToBindAFormValueObject() {
        var failure = assertThrows(SemanticValidationException.class, () -> compiler.compileSource(
                adapter("""
                        save { POST "/"; form Text title;
                            execute write { text <- form.title; } redirect "/";
                        }
                        """)));
        assertTrue(failure.getMessage().contains("Form binding 'title' has unsupported wire type 'Text'"));
        assertTrue(failure.getMessage().contains("form String title"));
        assertTrue(failure.getMessage().contains("value object's factory"));
    }

    @Test
    void identifiesTheSourceAndBranchOfAnInvalidRedirectArgument() {
        var failure = assertThrows(SemanticValidationException.class, () -> compiler.compileSource(
                adapter("""
                        item { GET "/items/{id}"; path UUID id; execute read {} render "item" model page; }
                        save { POST "/items"; form String title; execute write { text <- form.title; }
                            redirect when form.title equals "new" then item { id <- result; }
                                otherwise item { id <- form.title; };
                        }
                        """)));
        assertTrue(failure.getMessage().contains(
                "Invalid source 'form.title' for parameter 'id' in otherwise branch of redirect to item"));
    }

    @Test
    void rejectsIncorrectViewsRepliesDefaultsAndReloadContractsWithVernacDiagnostics() {
        for (var text :
                List.of(
                        adapter("x {GET \"/\";execute read {} render \"board\";}"),
                        adapter("x {GET \"/\";execute nothing {} render \"board\" model page;}"),
                        adapter("x {GET \"/\";execute read {} render \"../board\" model page;}"),
                        adapter(
                                "x {GET \"/\";execute read {} render \"redirect:/elsewhere\" model"
                                        + " page;}"),
                        adapter("x {GET \"/\";execute read {} render \"board\" model inputs;}"),
                        adapter("x {GET \"/\";execute nothing {} redirect \"//evil.example\";}"),
                        adapter(
                                "x {GET \"/\";execute nothing {} redirect"
                                        + " \"https://evil.example\";}"),
                        adapter(
                                "x {GET \"/\";form String title;execute write {text <- form.title;}"
                                        + " redirect \"/\";}"),
                        adapter(
                                "x {GET \"/\";query int page default \"one\";execute read {} render"
                                        + " \"board\" model page;}"),
                        adapter(
                                "x {GET \"/\";query int? page;execute read {} render \"board\""
                                        + " model page;}"),
                        adapter(
                                "x {POST \"/\";form String csrf named \"_csrf\";execute nothing {}"
                                        + " redirect \"/\";}"),
                        adapter(
                                "x {POST \"/\";query String x;form String y named \"x\";execute"
                                        + " nothing {} redirect \"/\";}"),
                        adapter(
                                "x {POST \"/\";execute nothing {} redirect \"/\";errors {when"
                                        + " validation then redisplay missing status 422;}}"),
                        adapter(
                                "x {GET \"/\";execute nothing {} render \"page\"; errors {when"
                                        + " validation then redisplay x status 422;}}"),
                        adapter(
                                "x {GET \"/{id}\";path UUID id;execute read {} render \"board\""
                                        + " model page;} y {POST \"/\";execute nothing {} redirect"
                                        + " \"/\";errors {when validation then redisplay x status"
                                        + " 422;}}"),
                        adapter(
                                BOARD
                                        + "errors {when validation then redisplay board status"
                                        + " 422;}"),
                        adapter(BOARD).replace("error view \"problem\";", ""),
                        adapter("x {GET \"/\";execute nothing {} respond 204;}"),
                        adapter(BOARD).replace("inbound mvc", "inbound http"))) {
            var error =
                    assertThrows(
                            SemanticValidationException.class,
                            () -> compiler.compileSource(text),
                            text);
            assertFalse(error.getMessage().contains("Syntax error"), error.getMessage());
        }
    }

    @Test
    void redisplayCannotSatisfyARequiredLoaderFromAnOptionalOrDifferentWireType() {
        for (String binding : List.of("query Integer? page;", "query String page;")) {
            var error =
                    assertThrows(
                            SemanticValidationException.class,
                            () ->
                                    compiler.compileSource(
                                            adapter(
                                                    "board {GET \"/\";query Integer page;execute"
                                                        + " read {} render \"board\" model"
                                                        + " page;}save {POST \"/\";"
                                                            + binding
                                                            + "execute nothing {} redirect"
                                                            + " \"/\";errors {when validation then"
                                                            + " redisplay board status 422;}}")));
            assertTrue(
                    error.getMessage().contains("requires unavailable binding query.page"),
                    error.getMessage());
        }
    }

    @Test
    void optionalResultsRequireExplicitAbsentViewsAndRoutesCollideWithJson() {
        String optional =
                MODEL
                        + "usecase Maybe() returns Text? behavior {execute java {return"
                        + " java.util.Optional.empty();}}";
        String endpoint =
                "adapter Web inbound mvc uses Maybe maybe {base \"/\";error view \"problem\"; x"
                        + " {GET \"/\";execute maybe {} render \"page\" model result;";
        assertThrows(
                SemanticValidationException.class,
                () -> compiler.compileSource(optional + endpoint + "}}"));
        assertDoesNotThrow(
                () ->
                        compiler.compileSource(
                                optional
                                        + endpoint
                                        + "on absent render \"missing\" status 404;}}"));
        var error =
                assertThrows(
                        SemanticValidationException.class,
                        () ->
                                compiler.compileSource(
                                        adapter(BOARD)
                                                + "adapter Json inbound http uses Nothing nothing"
                                                + " {base \"/\";x {GET \"/\";execute nothing {}"
                                                + " respond 204;}}"));
        assertTrue(error.getMessage().contains("Duplicate HTTP route"));
    }

    @Test
    void moduleActivationAndDebuggerMetadataUseTheActualGeneratedMvcClass() throws Exception {
        Path source = temporary.resolve("example/model.vernac");
        Files.createDirectories(source.getParent());
        Files.writeString(
                source,
                adapter(
                        BOARD
                                + "create {POST \"/items\";form String title;execute write {text <-"
                                + " form.title;}redirect \"/\";}"));
        var resolved = compiler.analyzeProject(temporary);
        var result = compiler.compileProject(temporary);
        assertTrue(
                result.debugMap().entries().stream()
                        .anyMatch(
                                e ->
                                        e.javaClass().equals("example.adapter.inbound.http.Web")
                                                && e.method().equals("__create")));
        var module =
                ModuleDefinition.parse(
                        temporary.resolve("vernac-module.vmodule"),
                        "module example.web { export example.Text; }");
        var descriptor =
                ModuleContracts.publish(
                        module,
                        resolved,
                        result.generatedFiles(),
                        "example",
                        "web",
                        "1",
                        List.of());
        assertTrue(
                descriptor.components().stream()
                        .anyMatch(
                                c ->
                                        c.kind().equals("INBOUND_HTTP_ADAPTER")
                                                && c.javaName()
                                                        .equals(
                                                                "example.adapter.inbound.http.Web")));
        assertTrue(
                descriptor.components().stream()
                        .anyMatch(
                                c ->
                                        c.kind().equals("INBOUND_HTTP_ADVICE")
                                                && c.javaName()
                                                        .equals(
                                                                "example.adapter.inbound.http.WebErrors")));
    }
}
