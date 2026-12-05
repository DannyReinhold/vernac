// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.maven;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.sun.jdi.*;
import com.sun.jdi.event.*;
import com.sun.jdi.request.EventRequest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.access.ExceptionTranslationFilter;
import org.springframework.mock.web.MockPart;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.View;
import org.vernac.compiler.pipeline.VernacCompiler;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.http.inbound.InboundHttpErrors;
import org.vernac.runtime.http.inbound.FileUploadStorage;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

import java.io.ByteArrayInputStream;

import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.logging.*;

import javax.tools.ToolProvider;

/**
 * Real generated controllers/usecases and Spring MVC. The starter suite separately renders
 * Thymeleaf and checks CSRF.
 */
class InboundMvcExecutionTest {
    @TempDir Path temporary;
    private static final String MODEL =
            """
            namespace mvc;
            id ItemId;
            value DownloadLookup(UUID uuid);
            value DownloadGrant(UUID version, String filename);
            usecase ResolveDownload(DownloadLookup lookup) returns DownloadGrant behavior {
                execute java { return DownloadGrant.of(lookup.uuid(), "Beleg März.pdf"); }
            }
            adapter Downloads inbound mvc uses ResolveDownload resolve {
                base "/downloads";
                access authenticated;
                error view "problem";
                file {
                    GET "/{id}";
                    path UUID id;
                    execute resolve { lookup <- path.id; }
                    export filename from version binary;
                }
            }
            value Reservation(UUID version);
            usecase ReserveUpload(Text title) returns Reservation behavior {
                java imports { fixture.Probe; }
                execute java { return Reservation.of(Probe.reserve(title.string())); }
            }
            usecase RegisterUpload(DownloadLookup lookup) behavior {
                java imports { fixture.Probe; }
                execute java { Probe.register(lookup.uuid()); }
            }
            view UploadPage() {
                page "Upload" {
                    form submit Uploads.send {
                        textField title label "Title";
                        fileField "file" label "Document";
                        button "Upload";
                    }
                }
            }
            adapter Uploads inbound mvc uses ReserveUpload reserve, RegisterUpload register {
                base "/uploads";
                access authenticated;
                error view "problem";
                page { GET "/"; render UploadPage; }
                send {
                    POST "/"; form String title;
                    upload "file" maxBytes 3 reserve reserve { title <- form.title; } version version;
                    execute register { lookup <- upload.version; }
                    redirect page;
                }
            }
            value Text(String) validates {require java (!self.string().isBlank() && !self.string().equals("bad-note"), "PRIVATE_TITLE_DETAIL");};
            value Index(int) validates {require java (self.intValue() > 0, "PRIVATE_PAGE_DETAIL");};
            value Reason = CLOSED;
            value OtherReason = CLOSED;
            usecase Read(Index) returns Text behavior {
                java imports { fixture.Probe; }
                execute java {return Probe.read(index.intValue());}
            }
            value Tag(String) list Tags;
            usecase Submit(Text text, Text? password, Text? note, Tags? tags) behavior {
                java imports { fixture.Probe; }
                execute java {if (tags != null) Probe.labels = tags.asList().stream().map(Tag::string).toList();
                    Probe.submit(text.string());}
            }
            value Address(String city, String postcode);
            value Line(String description, int quantity, String? note, Address? address)
                validates { require java (self.quantity() > 0, "PRIVATE_ROW_DETAIL"); }
                list Lines;
            usecase SubmitRows(Lines lines) behavior {
                java imports { fixture.Probe; }
                execute java { Probe.labels = lines.asList().stream()
                    .map(line -> line.description() + ":" + line.quantity() + ":" + line.note().orElse("") + line.address().map(a -> ":" + a.city() + ":" + a.postcode()).orElse(""))
                    .toList(); }
            }
            usecase ValidateRows(Lines ordered) behavior {
                execute vernac {
                    ordered rejectRowsWhere: [line | (line quantity) > 10].
                }
            }
            value Choice(String code, String caption) list Choices;
            value EditModel(Choices, Tags, String title, String? description, boolean accepted, Lines lines);
            usecase EditData() returns EditModel behavior {
                execute java { return EditModel.of(Choices.of(Choice.of("alpha", "<Alpha>"), Choice.of("beta", "Beta")),
                    Tags.of(Tag.of("alpha")), "Starting title", "First line", true, Lines.of(Line.of("Initial", 1, null, Address.of("Bremen", "28199")))); }
            }
            usecase Maybe() returns Text? behavior {execute java {return java.util.Optional.empty();}}
            usecase CreateItem() returns ItemId behavior {
                execute java { return ItemId.of("00000000-0000-4000-8000-000000000001"); }
            }
            usecase ReadItem(ItemId) returns Text behavior {
                execute java { return Text.of(itemId.asString()); }
            }
            usecase ConfirmItem(ItemId) behavior { execute java {} }
            adapter Items inbound mvc uses CreateItem, ReadItem, ConfirmItem {
                base "/items";
                error view "problem";
                item { GET "/{id}"; path UUID id;
                    execute readItem { itemId <- path.id; }
                    render "detail" model item;
                }
                create { POST "/"; execute createItem {}
                    redirect item { id <- result; } message "Created.";
                }
                createFrom { POST "/from"; query String? origin named "from";
                    execute createItem {}
                    redirect when query.origin equals "board" then board otherwise item { id <- result; }
                        htmx message "Created.";
                }
                board { GET "/board"; query UUID id default "00000000-0000-4000-8000-000000000001";
                    execute readItem {itemId <- query.id;} render "detail" model item;
                }
                confirm { POST "/{id}/confirm"; path UUID id;
                    execute confirmItem { itemId <- path.id; }
                    redirect item { id <- path.id; };
                }
                filter { POST "/{id}/filter"; path UUID id; query String filter; query String? sort;
                    execute confirmItem { itemId <- path.id; }
                    redirect mvc.Details.item { id <- path.id; filter <- query.filter; sort <- query.sort; } htmx message "Saved filter.";
                }
            }
            adapter Details inbound mvc uses ReadItem {
                base "/detail";
                error view "problem";
                item { GET "/{id}"; path UUID id; query String filter named "q"; query String? sort;
                    execute readItem { itemId <- path.id; }
                    render "detail" model item;
                }
            }
            adapter Landing inbound mvc {
                base "/info";
                access public;
                about { GET "/about"; render "about"; }
            }
            usecase PrivateAction() behavior { execute java {} }
            adapter PrivatePage inbound mvc {
                base "/private";
                access authenticated;
                error view "problem";
                account { GET "/account"; render "account"; }
            }
            adapter PrivateApi inbound http uses PrivateAction action {
                base "/private";
                access authenticated;
                submit { POST "/submit"; execute action {} respond 204; }
            }
            view EditPage(EditModel draft) {
                page "Edit" {
                    form submit Page.editPage {
                        inputField search as search label "Search";
                        button "Find";
                    }
                    form submit Page.editRows {
                        rows lines label "Lines" initial draft.lines {
                            field description label "Description";
                            field quantity label "Quantity";
                            field note label "Note";
                            field address.city label "City";
                            field address.postcode label "Postcode";
                        }
                        button "Save lines";
                    }
                    form submit Page.validateRows {
                        rows lines label "Validate lines" {
                            field description label "Description";
                            field quantity label "Quantity";
                            field note label "Note";
                            field address.city label "City";
                            field address.postcode label "Postcode";
                        }
                        button "Validate lines";
                    }
                    form submit Page.edit {
                        textField title label "Title" initial draft.title;
                        textarea note label "Description" rows 4 initial draft.description;
                        selectField category label "Category" { options draft.choices value code label caption; }
                        checkbox accepted label "Accepted" initial draft.accepted;
                        multiSelect labels label "Labels" initial draft.tags { options draft.choices value code label caption; }
                        checkboxGroup flags label "Flags" { option "1" label "Primary"; }
                        textField password label "Secret";
                        button "Save" send intent value "save";
                        button "Save and close" send intent value "close";
                    }
                }
            }
            adapter Page inbound mvc uses Read reader, Submit submitter, Maybe maybe, EditData editData, SubmitRows submitRows, ValidateRows validateRows {
                base "/";
                error view "problem";
                board {
                    GET "/"; query int page default "1"; header String? authorization named "Authorization";
                    execute reader {index <- query.page;}
                    render "board" model page;
                }
                submit {
                    POST "/submit";
                    form String title; sensitive form String? password; form String? note;
                    form boolean accepted default "false";
                    header String? authorization named "AUTHORIZATION";
                    execute submitter {text <- form.title; password <- form.password; note <- form.note;}
                    redirect "/" message "Saved.";
                    errors {
                        when invalid request then redisplay board status 400 "FORM_INPUT" "Check the submitted fields.";
                        when validation then redisplay board status 422 "FORM_VALIDATION" "Choose valid values.";
                        when is error "BUDGET_EXHAUSTED" then redisplay board status 409 "BUDGET_EXHAUSTED" "No planning budget remains.";
                        when rejection Reason.CLOSED then render "conflict" status 409 "ALREADY_CLOSED" "Already closed.";
                        when integration remote TIMEOUT then render "problem" status 503 "DEPENDENCY_DOWN" "Try later.";
                    }
                }
                submitFragment {
                    POST "/submit-fragment"; form String title; sensitive form String? password;
                    execute submitter {text <- form.title; password <- form.password;}
                    render fragment "planning :: panel" status 200;
                    errors {
                        when is error "BUDGET_EXHAUSTED" then render fragment "planning :: panel" status 409
                            "BUDGET_EXHAUSTED" "No planning budget remains." message key "planning.budget";
                    }
                }
                editPage {
                    GET "/edit"; query String? search blank absent; execute editData {} render EditPage model draft;
                }
                edit {
                    POST "/edit"; form String intent default "save"; form String title; form String? note blank absent;
                    form String category; form boolean accepted default "false"; sensitive form String? password;
                    form many 2 String labels; form many 5 int flags;
                    execute submitter { text <- form.title; note <- form.note; password <- form.password; tags <- form.labels; }
                    redirect when form.intent equals "close" then board otherwise editPage;
                    errors {
                        when invalid request then redisplay editPage status 400 "INVALID_INPUT" "Check the submitted fields.";
                        when rejection Reason.CLOSED then redisplay editPage status 409 "EDIT_CONFLICT" "Review title and description." field title field note;
                        when validation then redisplay editPage status 422 "INVALID_EDIT" "Review title." field title;
                    }
                }
                editRows {
                    POST "/rows"; form rows 3 Line lines;
                    execute submitRows { lines <- form.lines; }
                    redirect editPage;
                    errors {
                        when invalid request then redisplay editPage status 400 "INVALID_ROWS" "Review the lines.";
                        when validation then redisplay editPage status 422 "INVALID_LINE" "Review the lines.";
                    }
                }
                validateRows {
                    POST "/validate-rows"; form rows 3 Line lines;
                    execute validateRows { ordered <- form.lines; }
                    redirect editPage;
                    errors {
                        when validation then redisplay editPage status 422 "ROW_LIMIT" "Reduce the quantity.";
                    }
                }
                customPolicy {
                    POST "/custom"; form String title;
                    execute submitter {text <- form.title;}
                    redirect "/";
                    errors implemented by fixture.Policy;
                }
                optional {GET "/maybe";execute maybe {} render "detail" model detail;on absent render "missing" status 404;}
                errors {
                    when validation then render "problem" status 409 "ADAPTER_VALIDATION" "Adapter-level validation.";
                    when not found then render "problem" status 404;
                    when optimistic conflict then render "conflict" status 409;
                }
            }
            """;
    private static final String PROBE =
            """
            package fixture;
            public final class Probe {
                public static int loads, submits, policies, reservations, registrations;
                public static java.util.UUID reserved;
                public static java.util.UUID reserve(String title) {
                    if (!title.equals("invoice")) throw new IllegalArgumentException("Missing title");
                    reservations++;
                    return reserved = java.util.UUID.randomUUID();
                }
                public static void register(java.util.UUID version) {
                    if (!version.equals(reserved)) throw new IllegalArgumentException("Wrong version");
                    registrations++;
                }
                public static java.util.List<String> labels = java.util.List.of();
                public static void main(String[] args) {
                    var events = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                        .getBeanProvider(org.vernac.runtime.events.EventHandler.class);
                    var controller = new mvc.adapter.inbound.http.Page(new mvc.usecase.Read(events),
                        new mvc.usecase.Submit(events), new mvc.usecase.Maybe(events), new mvc.usecase.EditData(events), new mvc.usecase.SubmitRows(events), new mvc.usecase.ValidateRows(events));
                    var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/submit");
                    request.setContentType("application/x-www-form-urlencoded");
                    request.addParameter("title", "parcel");
                    request.setAttribute(org.springframework.web.servlet.DispatcherServlet.OUTPUT_FLASH_MAP_ATTRIBUTE,
                        new org.springframework.web.servlet.FlashMap());
                    controller.submit(request);
                }
                public static boolean failLoad, failPolicy;
                public static mvc.domain.Text read(int index) {
                    loads++;
                    if (failLoad) throw new IllegalStateException("PRIVATE_LOAD_DETAIL");
                    return mvc.domain.Text.of("Fresh page " + index);
                }
                public static void submit(String value) {
                    submits++;
                    var context = org.vernac.runtime.ports.AdapterInvocation.create("Payments", "Remote", "charge");
                    switch (value) {
                        case "auth-denied" -> throw new org.vernac.runtime.authorization.AuthorizationException(org.vernac.runtime.authorization.AuthorizationException.Code.ACCESS_DENIED);
                        case "auth-unavailable" -> throw new org.vernac.runtime.authorization.AuthorizationException(org.vernac.runtime.authorization.AuthorizationException.Code.AUTHORIZATION_UNAVAILABLE);
                        case "invalid" -> throw new org.vernac.runtime.DomainValidationException("PRIVATE_DOMAIN_DETAIL");
                        case "budget" -> throw new IllegalStateException("BUDGET_EXHAUSTED");
                        case "native-budget" -> throw new org.vernac.runtime.NativeValidation.Rejection("BUDGET_EXHAUSTED");
                        case "budget-detail" -> throw new IllegalStateException("BUDGET_EXHAUSTED PRIVATE_DETAIL");
                        case "bug" -> throw new IllegalStateException("PRIVATE_INTERNAL_DETAIL");
                        case "conflict" -> throw new org.springframework.dao.OptimisticLockingFailureException("PRIVATE_LOCK_DETAIL");
                        case "stale" -> throw new org.vernac.runtime.StaleAggregateVersionException();
                        case "missing" -> throw new org.vernac.runtime.AggregateNotFoundException(mvc.domain.ItemId.class, "PRIVATE_ID");
                        case "reject" -> throw new org.vernac.runtime.ports.PortRejectedException(context, mvc.domain.Reason.CLOSED, "PRIVATE_REJECTION_DETAIL");
                        case "other-reject" -> throw new org.vernac.runtime.ports.PortRejectedException(context, mvc.domain.OtherReason.CLOSED, "PRIVATE_REJECTION_DETAIL");
                        case "timeout" -> throw new org.vernac.runtime.ports.RemoteIntegrationException(context, org.vernac.runtime.ports.IntegrationCategory.TIMEOUT, "PRIVATE_REMOTE_DETAIL");
                        default -> {}
                    }
                }
            }
            """;
    private static final String POLICY =
            """
            package fixture;
            public final class Policy {
                public static org.vernac.runtime.http.inbound.InboundHttpErrors.Reply handle(String endpoint, Exception error) {
                    Probe.policies++;
                    if (Probe.failPolicy) throw new IllegalStateException("PRIVATE_POLICY_DETAIL");
                    return new org.vernac.runtime.http.inbound.InboundHttpErrors.Reply(409,"CUSTOM_CONFLICT","Custom public message.");
                }
            }
            """;

    private Fixture fixture() throws Exception {
        Path source = temporary.resolve("src/main/vernac/mvc/model.vernac");
        Files.createDirectories(source.getParent());
        Files.writeString(source, MODEL);
        var compiler = new VernacCompiler();
        var project = compiler.analyzeProject(temporary.resolve("src/main/vernac"));
        var result = compiler.compileProject(temporary.resolve("src/main/vernac"));
        Path classes = temporary.resolve("classes"), java = temporary.resolve("java");
        Files.createDirectories(classes);
        List<String> sources = new ArrayList<>();
        for (var file : result.generatedFiles()) {
            Path path =
                    java.resolve(file.packageName().replace('.', '/'))
                            .resolve(file.typeSpec().name() + ".java");
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.toString());
            sources.add(path.toString());
        }
        for (var entry : Map.of("Probe", PROBE, "Policy", POLICY).entrySet()) {
            Path path = java.resolve("fixture/" + entry.getKey() + ".java");
            Files.createDirectories(path.getParent());
            Files.writeString(path, entry.getValue());
            sources.add(path.toString());
        }
        var args =
                new ArrayList<>(
                        List.of(
                                "--release",
                                "25",
                                "-Xlint:deprecation,removal",
                                "-Werror",
                                "-g",
                                "-parameters",
                                "-classpath",
                                System.getProperty("java.class.path"),
                                "-d",
                                classes.toString()));
        args.addAll(sources);
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, args.toArray(String[]::new)));
        var loader =
                new URLClassLoader(
                        new java.net.URL[] {classes.toUri().toURL()}, getClass().getClassLoader());
        var events = new DefaultListableBeanFactory().getBeanProvider(EventHandler.class);
        Object read = loader.loadClass("mvc.usecase.Read").getConstructors()[0].newInstance(events);
        Object submit =
                loader.loadClass("mvc.usecase.Submit").getConstructors()[0].newInstance(events);
        Object maybe =
                loader.loadClass("mvc.usecase.Maybe").getConstructors()[0].newInstance(events);
        Object controller =
                loader.loadClass("mvc.adapter.inbound.http.Page")
                        .getConstructors()[0]
                        .newInstance(read, submit, maybe,
                                loader.loadClass("mvc.usecase.EditData").getConstructors()[0].newInstance(events),
                                loader.loadClass("mvc.usecase.SubmitRows").getConstructors()[0].newInstance(events),
                                loader.loadClass("mvc.usecase.ValidateRows").getConstructors()[0].newInstance(events));
        Object advice =
                loader.loadClass("mvc.adapter.inbound.http.PageErrors")
                        .getConstructors()[0]
                        .newInstance(controller);
        Object landing = loader.loadClass("mvc.adapter.inbound.http.Landing")
                .getConstructor().newInstance();
        Object privatePage = loader.loadClass("mvc.adapter.inbound.http.PrivatePage")
                .getConstructor().newInstance();
        Object privateAction = loader.loadClass("mvc.usecase.PrivateAction")
                .getConstructors()[0].newInstance(events);
        Object privateApi = loader.loadClass("mvc.adapter.inbound.http.PrivateApi")
                .getConstructors()[0].newInstance(privateAction);
        Object privateApiAdvice = loader.loadClass("mvc.adapter.inbound.http.PrivateApiErrors")
                .getConstructor().newInstance();
        var items = loader.loadClass("mvc.adapter.inbound.http.Items").getConstructors()[0].newInstance(
                loader.loadClass("mvc.usecase.CreateItem").getConstructors()[0].newInstance(events),
                loader.loadClass("mvc.usecase.ReadItem").getConstructors()[0].newInstance(events),
                loader.loadClass("mvc.usecase.ConfirmItem").getConstructors()[0].newInstance(events));
        var details = loader.loadClass("mvc.adapter.inbound.http.Details").getConstructors()[0].newInstance(
                loader.loadClass("mvc.usecase.ReadItem").getConstructors()[0].newInstance(events));
        var downloads = loader.loadClass("mvc.adapter.inbound.http.Downloads").getConstructors()[0].newInstance(
                loader.loadClass("mvc.usecase.ResolveDownload").getConstructors()[0].newInstance(events),
                new FileUploadStorage(temporary.resolve("attachments")));
        var uploads = loader.loadClass("mvc.adapter.inbound.http.Uploads").getConstructors()[0].newInstance(
                loader.loadClass("mvc.usecase.ReserveUpload").getConstructors()[0].newInstance(events),
                loader.loadClass("mvc.usecase.RegisterUpload").getConstructors()[0].newInstance(events),
                new FileUploadStorage(temporary.resolve("attachments")));
        var uploadsAdvice = loader.loadClass("mvc.adapter.inbound.http.UploadsErrors").getConstructors()[0].newInstance(uploads);
        var engine = new org.thymeleaf.spring6.SpringTemplateEngine();
        engine.setTemplateResolver(new org.thymeleaf.templateresolver.StringTemplateResolver());
        var messages = new org.springframework.web.context.support.StaticWebApplicationContext();
        messages.refresh();
        messages.getStaticMessageSource().addMessage("planning.budget", Locale.GERMAN, "Kein Planungsbudget verfügbar.");
        MockMvc web =
                MockMvcBuilders.standaloneSetup(controller, landing, privatePage, privateApi, items, details, downloads, uploads, new NewItemController())
                        .setControllerAdvice(advice, privateApiAdvice, uploadsAdvice)
                        .addInterceptors(new org.springframework.web.servlet.HandlerInterceptor() {
                            @Override
                            public boolean preHandle(jakarta.servlet.http.HttpServletRequest request,
                                    jakarta.servlet.http.HttpServletResponse response, Object handler) {
                                request.setAttribute(org.springframework.web.servlet.DispatcherServlet.WEB_APPLICATION_CONTEXT_ATTRIBUTE,
                                        messages);
                                return true;
                            }
                        })
                        .addFilters(new ExceptionTranslationFilter(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                        .setViewResolvers(
                                (name, locale) ->
                                        new View() {
                                            @Override
                                            public String getContentType() {
                                                return "text/html";
                                            }

                                            @Override
                                            public void render(
                                                    Map<String, ?> model,
                                                    jakarta.servlet.http.HttpServletRequest request,
                                                    jakarta.servlet.http.HttpServletResponse
                                                            response)
                                                    throws Exception {
                                                response.setContentType("text/html");
                                                var template = project.webTemplates().get(name + ".html");
                                                boolean fragment = name.equals("planning :: panel");
                                                if (fragment) {
                                                    template = "<main><aside>Full layout</aside><section th:fragment='panel'>"
                                                            + "<span th:text=\"${inputs.get('form.title')}\"></span>"
                                                            + "<p th:if=\"${error != null}\" th:text=\"${error.message()}\"></p>"
                                                            + "</section></main>";
                                                }
                                                if (template == null) {
                                                    response.getWriter().write("<html>MVC fixture</html>");
                                                    return;
                                                }
                                                var app = org.thymeleaf.web.servlet.JakartaServletWebApplication
                                                        .buildApplication(request.getServletContext());
                                                var context = new org.thymeleaf.context.WebContext(
                                                        app.buildExchange(request, response), locale, new HashMap<>(model));
                                                if (fragment) engine.process(template, Set.of("panel"), context, response.getWriter());
                                                else engine.process(template, context, response.getWriter());
                                            }
                                        })
                        .build();
        return new Fixture(loader, web, loader.loadClass("fixture.Probe"));
    }

    @org.springframework.stereotype.Controller
    @org.springframework.web.bind.annotation.RequestMapping("/items")
    static class NewItemController {
        @org.springframework.web.bind.annotation.GetMapping("/new")
        @org.springframework.web.bind.annotation.ResponseBody
        String newItem() {
            return "New item";
        }
    }

    @Test
    void mixedSpringRouteAuditFindsTheLiteralHandlerAndHonorsTheRequestMethod() throws Exception {
        try (var f = fixture()) {
            var servlet = f.web.getDispatcherServlet();
            var context = servlet.getWebApplicationContext();
            var mapping = context.getBean(
                    org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
            var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/items/new");
            var overlap = org.vernac.runtime.http.inbound.MvcRouteAudit.inspect(mapping, request).orElseThrow();
            assertEquals(2, overlap.candidates().size());
            assertEquals("newItem", overlap.winner().orElseThrow().getMethod().getName());
            f.web.perform(get("/items/new")).andExpect(status().isOk()).andExpect(content().string("New item"));

            request.setMethod("DELETE");
            assertTrue(org.vernac.runtime.http.inbound.MvcRouteAudit.inspect(mapping, request).isEmpty());
        }
    }

    private record Fixture(URLClassLoader loader, MockMvc web, Class<?> probe)
            implements AutoCloseable {
        int count(String field) throws Exception {
            return probe.getField(field).getInt(null);
        }

        void flag(String field) throws Exception {
            probe.getField(field).setBoolean(null, true);
        }

        @Override
        public void close() throws Exception {
            loader.close();
        }
    }

    private MockHttpServletRequestBuilder submit(String text) {
        return post("/submit")
                .contentType("application/x-www-form-urlencoded")
                .param("title", text);
    }

    private static InboundHttpErrors.Body error(MvcResult result) {
        return (InboundHttpErrors.Body)
                Objects.requireNonNull(result.getModelAndView()).getModel().get("error");
    }

    @Test
    void postRedirectsToTheCreatedItemOrBackToTheCurrentItem() throws Exception {
        try (var fixture = fixture()) {
            var web = fixture.web();
            String id = "00000000-0000-4000-8000-000000000001";
            web.perform(post("/items")).andExpect(status().isSeeOther())
                    .andExpect(redirectedUrl("/items/" + id)).andExpect(flash().attribute("notice", "Created."));
            web.perform(post("/items/{id}/confirm", id)).andExpect(status().isSeeOther())
                    .andExpect(redirectedUrl("/items/" + id));
            web.perform(get("/items/{id}", id)).andExpect(status().isOk()).andExpect(view().name("detail"));
        }

        assertEquals("/items/a%2Fb%3Fx%23y",
                org.vernac.runtime.http.inbound.MvcResponses.redirectPath("/items/{id}", Map.of("id", "a/b?x#y")));
        assertThrows(IllegalArgumentException.class,
                () -> org.vernac.runtime.http.inbound.MvcResponses.redirectPath("/items/{id}", Map.of("id", "..")));
    }

    @Test
    void structuredInputBindsTypedRowsAndRedisplaysErrorsAtTheirSubmittedIndices() throws Exception {
        try (var fixture = fixture()) {
            var initial = org.jsoup.Jsoup.parse(fixture.web().perform(get("/edit"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            assertEquals("Initial", initial.getElementsByAttributeValue("name", "lines[0].description").first().val());
            fixture.web().perform(post("/rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[2].description", "Later").param("lines[2].quantity", "2")
                            .param("lines[0].description", "First").param("lines[0].quantity", "1")
                            .param("lines[0].note", "note"))
                    .andExpect(status().isSeeOther()).andExpect(redirectedUrl("/edit"));
            assertEquals(List.of("First:1:note", "Later:2:"), fixture.probe().getField("labels").get(null));

            var invalidWire = fixture.web().perform(post("/rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[0].description", "Retained").param("lines[0].quantity", "oops")
                            .param("lines[2].description", "one", "two").param("lines[2].quantity", "2")
                            .param("lines[3].quantity", "99"))
                    .andExpect(status().isBadRequest()).andReturn();
            var wireModel = invalidWire.getModelAndView().getModel();
            assertEquals(Map.of("Page.editRows.lines", "Use the declared form fields and row limit.",
                            "Page.editRows.lines[0].quantity", "Enter a valid value.",
                            "Page.editRows.lines[2].description", "Submit only one value."),
                    wireModel.get("vernacFieldErrors"));
            var rendered = org.jsoup.Jsoup.parse(invalidWire.getResponse().getContentAsString());
            var quantity = rendered.getElementsByAttributeValue("name", "lines[0].quantity").first();
            assertNotNull(quantity);
            assertEquals("oops", quantity.val());
            assertEquals("true", quantity.attr("aria-invalid"));
            assertEquals("Enter a valid value.", rendered.getElementById(quantity.attr("aria-describedby")).text());
            assertNotNull(rendered.selectFirst("template [data-vernac-name]"));
            var redisplayed = (Map<?, ?>) wireModel.get("vernacFormRows");
            assertEquals(Map.of(0, Map.of("description", "Retained", "quantity", "oops"),
                    2, Map.of("quantity", "2")), redisplayed.get("Page.editRows.lines"));

            var invalidDomain = fixture.web().perform(post("/rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[2].description", "Invalid").param("lines[2].quantity", "0"))
                    .andExpect(status().isUnprocessableContent()).andReturn();
            assertEquals(Map.of("Page.editRows.lines[2]", "The row does not meet the value requirements."),
                    invalidDomain.getModelAndView().getModel().get("vernacFieldErrors"));
            assertEquals(List.of("First:1:note", "Later:2:"), fixture.probe().getField("labels").get(null));
            fixture.web().perform(post("/rows").contentType("application/x-www-form-urlencoded"))
                    .andExpect(status().isSeeOther());
            assertEquals(List.of(), fixture.probe().getField("labels").get(null));
        }
    }

    @Test
    void optionalNestedRowGroupsBindOnlyWhenEnteredAndReportMissingCells() throws Exception {
        try (var fixture = fixture()) {
            var initial = org.jsoup.Jsoup.parse(fixture.web().perform(get("/edit"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            assertEquals("Bremen", initial.getElementsByAttributeValue("name", "lines[0].address.city").first().val());

            var invalid = fixture.web().perform(post("/rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[0].description", "First").param("lines[0].quantity", "1")
                            .param("lines[0].address.city", "Bremen").param("lines[0].address.postcode", ""))
                    .andExpect(status().isBadRequest()).andReturn();
            assertEquals(Map.of("Page.editRows.lines[0].address.postcode", "Enter a valid value."),
                    invalid.getModelAndView().getModel().get("vernacFieldErrors"));

            fixture.web().perform(post("/rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[0].description", "First").param("lines[0].quantity", "1")
                            .param("lines[0].address.city", "Bremen").param("lines[0].address.postcode", "28199")
                            .param("lines[1].description", "Second").param("lines[1].quantity", "2")
                            .param("lines[1].address.city", "").param("lines[1].address.postcode", " "))
                    .andExpect(status().isSeeOther());
            assertEquals(List.of("First:1::Bremen:28199", "Second:2:"), fixture.probe().getField("labels").get(null));
        }
    }

    @Test
    void nativeUsecaseRejectionMapsEveryListPositionBackToItsSubmittedRow() throws Exception {
        try (var fixture = fixture()) {
            var response = fixture.web().perform(post("/validate-rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[2].description", "Later").param("lines[2].quantity", "12")
                            .param("lines[0].description", "First").param("lines[0].quantity", "11"))
                    .andExpect(status().isUnprocessableContent()).andReturn();
            assertEquals(Map.of("Page.validateRows.lines[0]", "Reduce the quantity.",
                            "Page.validateRows.lines[2]", "Reduce the quantity."),
                    response.getModelAndView().getModel().get("vernacFieldErrors"));
            var page = org.jsoup.Jsoup.parse(response.getResponse().getContentAsString());
            assertEquals(2, page.select("form[action=/validate-rows] [data-vernac-row] > p").size());
            assertEquals(List.of("Reduce the quantity.", "Reduce the quantity."),
                    page.select("form[action=/validate-rows] [data-vernac-row] > p").eachText());
            fixture.web().perform(post("/validate-rows").contentType("application/x-www-form-urlencoded")
                            .param("lines[1].description", "Valid").param("lines[1].quantity", "10"))
                    .andExpect(status().isSeeOther());
        }
    }

    @Test
    void generatedFormShowsIndependentWireErrorsWithoutInvokingTheUsecase() throws Exception {
        try (var fixture = fixture()) {
            var response = fixture.web().perform(post("/edit")
                            .contentType("application/x-www-form-urlencoded")
                            .param("title", "PRIVATE_DUPLICATE", "second")
                            .param("note", "<b>keep this</b>")
                            .param("labels", "alpha", "beta", "third")
                            .param("category", "beta")
                            .param("password", "PRIVATE_SECRET"))
                    .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
            var html = org.jsoup.Jsoup.parse(response);
            var title = html.selectFirst("[name=title]");
            var labels = html.selectFirst("[name=labels]");
            assertEquals("true", title.attr("aria-invalid"));
            assertEquals("true", labels.attr("aria-invalid"));
            assertEquals("Submit only one value.", html.getElementById(title.attr("aria-describedby")).text());
            assertEquals("Choose fewer values.", html.getElementById(labels.attr("aria-describedby")).text());
            assertFalse(html.selectFirst("[name=category]").hasAttr("aria-invalid"));
            assertEquals("<b>keep this</b>", html.selectFirst("[name=note]").val());
            assertFalse(response.contains("PRIVATE_"));
            assertEquals(0, fixture.count("submits"));
        }
    }

    @Test
    void generatedFormShowsIndependentValueObjectConstraintsBeforeInvokingTheUsecase() throws Exception {
        try (var fixture = fixture()) {
            var response = fixture.web().perform(post("/edit")
                            .contentType("application/x-www-form-urlencoded")
                            .param("title", "")
                            .param("note", "bad-note")
                            .param("category", "beta"))
                    .andExpect(status().isUnprocessableContent()).andReturn().getResponse().getContentAsString();
            var html = org.jsoup.Jsoup.parse(response);
            var title = html.selectFirst("[name=title]");
            var note = html.selectFirst("[name=note]");
            assertEquals("true", title.attr("aria-invalid"));
            assertEquals("true", note.attr("aria-invalid"));
            assertEquals("Review title.", html.getElementById(title.attr("aria-describedby")).text());
            assertEquals("The value does not meet the field requirements.",
                    html.getElementById(note.attr("aria-describedby")).text());
            assertFalse(response.contains("PRIVATE_TITLE_DETAIL"));
            var noteOnly = fixture.web().perform(post("/edit")
                            .contentType("application/x-www-form-urlencoded")
                            .param("title", "valid")
                            .param("note", "bad-note")
                            .param("category", "beta"))
                    .andExpect(status().isUnprocessableContent()).andReturn().getResponse().getContentAsString();
            assertFalse(org.jsoup.Jsoup.parse(noteOnly).selectFirst("[name=title]").hasAttr("aria-invalid"));
            assertEquals(0, fixture.count("submits"));
        }
    }

    @Test
    void businessRejectionCanAssociateOneMessageWithEveryParticipatingControl() throws Exception {
        try (var fixture = fixture()) {
            var response = fixture.web().perform(post("/edit")
                            .contentType("application/x-www-form-urlencoded")
                            .param("title", "reject")
                            .param("note", "My description")
                            .param("category", "beta"))
                    .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
            var html = org.jsoup.Jsoup.parse(response);
            var title = html.selectFirst("[name=title]");
            var note = html.selectFirst("[name=note]");
            assertEquals("true", title.attr("aria-invalid"));
            assertEquals("true", note.attr("aria-invalid"));
            assertNotEquals(title.attr("aria-describedby"), note.attr("aria-describedby"));
            assertEquals("Review title and description.", html.getElementById(title.attr("aria-describedby")).text());
            assertEquals("Review title and description.", html.getElementById(note.attr("aria-describedby")).text());
            assertFalse(html.selectFirst("[name=category]").hasAttr("aria-invalid"));
            assertEquals("My description", note.val());
            assertFalse(response.contains("PRIVATE_REJECTION_DETAIL"));
            assertEquals(1, fixture.count("submits"));
        }
    }

    @Test
    void generatedEditFormKeepsPermittedSubmissionAndDiscardsSecretsOnRedisplay() throws Exception {
        try (var fixture = fixture()) {
            var initial = fixture.web().perform(get("/edit").queryParam("search", "my filter")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            var initialHtml = org.jsoup.Jsoup.parse(initial);
            assertEquals("get", initialHtml.selectFirst("form").attr("method"));
            assertEquals("my filter", initialHtml.selectFirst("[name=search]").val());
            assertTrue(initial.contains("Starting title"));
            assertEquals(List.of("save", "close"), initialHtml.select("button[name=intent]").eachAttr("value"));
            assertTrue(initial.contains("First line"));
            assertTrue(initial.contains("&lt;Alpha&gt;"), initial);
            assertTrue(initial.contains("checked=\"checked\""), initial);
            assertEquals(List.of("alpha"), org.jsoup.Jsoup.parse(initial)
                    .select("[name=labels] option[selected]").eachAttr("value"));

            var response = fixture.web().perform(post("/edit").contentType("application/x-www-form-urlencoded").param("title", "invalid")
                            .param("note", "<b>Draft</b>").param("category", "beta").param("password", "private-value")
                            .param("labels", "alpha", "beta").param("flags", "1"))
                    .andExpect(status().isUnprocessableContent()).andReturn().getResponse().getContentAsString();
            assertTrue(response.contains("&lt;b&gt;Draft&lt;/b&gt;"), response);
            assertTrue(response.contains("value=\"beta\" selected=\"selected\""), response);
            var html = org.jsoup.Jsoup.parse(response);
            var title = html.selectFirst("[name=title]");
            assertEquals("true", title.attr("aria-invalid"), response);
            assertEquals("Review title.", html.getElementById(title.attr("aria-describedby")).text());
            assertFalse(html.selectFirst("[name=accepted]").hasAttr("checked"), response);
            assertEquals(List.of("alpha", "beta"), html.select("[name=labels] option[selected]").eachAttr("value"));
            assertTrue(html.selectFirst("[name=flags]").hasAttr("checked"), response);
            assertFalse(response.contains("private-value"), response);

            fixture.web().perform(post("/edit").contentType("application/x-www-form-urlencoded").param("title", "valid")
                            .param("note", " ").param("category", "beta").param("labels", "beta", "alpha"))
                    .andExpect(status().isSeeOther()).andExpect(redirectedUrl("/edit"));
            assertEquals(List.of("beta", "alpha"), fixture.probe().getField("labels").get(null));

            fixture.web().perform(post("/edit").contentType("application/x-www-form-urlencoded").param("title", "valid")
                            .param("category", "beta").param("labels", "alpha", "beta", "third"))
                    .andExpect(status().isBadRequest());
            assertEquals(List.of("beta", "alpha"), fixture.probe().getField("labels").get(null));
            fixture.web().perform(post("/edit").contentType("application/x-www-form-urlencoded").param("title", "valid")
                            .param("category", "beta").param("flags", "invalid"))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void conditionalRedirectBindsEitherNamedTargetAndPreservesHtmx() throws Exception {
        try (var fixture = fixture()) {
            var web = fixture.web();
            String path = "/items/from";
            String item = "/items/00000000-0000-4000-8000-000000000001";
            web.perform(post(path).contentType("application/x-www-form-urlencoded").queryParam("from", "board")).andExpect(status().isSeeOther())
                    .andExpect(redirectedUrl("/items/board")).andExpect(flash().attribute("notice", "Created."));
            web.perform(post(path).contentType("application/x-www-form-urlencoded")).andExpect(status().isSeeOther()).andExpect(redirectedUrl(item));
            web.perform(post(path).contentType("application/x-www-form-urlencoded").queryParam("from", "https://example.net"))
                    .andExpect(status().isSeeOther()).andExpect(redirectedUrl(item));
            web.perform(post(path).contentType("application/x-www-form-urlencoded").queryParam("from", "board").header("HX-Request", "true"))
                    .andExpect(status().isOk()).andExpect(header().string("HX-Redirect", "/items/board"));
        }
    }

    @Test
    void redirectsAcrossAdaptersWithEncodedQueryAndHtmxFallback() throws Exception {
        try (var fixture = fixture()) {
            var web = fixture.web();
            String id = "00000000-0000-4000-8000-000000000001";
            String destination = "/detail/" + id + "?q=a%20b%26c%3D%23";
            web.perform(post("/items/{id}/filter", id).queryParam("filter", "a b&c=#"))
                    .andExpect(status().isSeeOther()).andExpect(redirectedUrl(destination))
                    .andExpect(header().string("Vary", "HX-Request"));
            web.perform(post("/items/{id}/filter", id).queryParam("filter", "a b&c=#").queryParam("sort", "z/z"))
                    .andExpect(status().isSeeOther()).andExpect(redirectedUrl(destination + "&sort=z%2Fz"));
            web.perform(post("/app/items/{id}/filter", id).contextPath("/app")
                            .queryParam("filter", "a b&c=#").header("HX-Request", "true"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("HX-Redirect", "/app" + destination))
                    .andExpect(header().doesNotExist("Location"))
                    .andExpect(flash().attribute("notice", "Saved filter."));
        }
    }

    @Test
    void authenticatesMvcAndHttpThroughSpringSecurity() throws Exception {
        try (var fixture = fixture()) {
            var context = SecurityContextHolder.getContext();
            fixture.web().perform(get("/private/account")).andExpect(status().isUnauthorized());

            context.setAuthentication(new AnonymousAuthenticationToken("fixture", "anonymous",
                    AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
            fixture.web().perform(get("/info/about")).andExpect(status().isOk());
            fixture.web().perform(get("/private/account")).andExpect(status().isUnauthorized());
            fixture.web().perform(post("/private/submit")).andExpect(status().isUnauthorized());

            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated("fixture", null,
                            AuthorityUtils.createAuthorityList("ROLE_USER")));
            fixture.web().perform(get("/private/account"))
                    .andExpect(status().isOk())
                    .andExpect(view().name("account"));
            fixture.web().perform(post("/private/submit")).andExpect(status().isNoContent());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void nativeBinaryEndpointStreamsApprovedContentForAuthenticatedTenant() throws Exception {
        try (var fixture = fixture()) {
            var tenant = TenantId.of(UUID.randomUUID());
            var version = UUID.randomUUID();
            byte[] bytes = {1, 2, 3};
            var storage = new FileUploadStorage(temporary.resolve("attachments"));
            try (var staged = storage.staging(tenant.value(), version).open()) {
                staged.write(new ByteArrayInputStream(bytes));
                staged.complete();
            }
            storage.approve(tenant.value(), version);

            String route = "/downloads/" + version;
            fixture.web().perform(get(route)).andExpect(status().isUnauthorized());
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated("fixture", null,
                            AuthorityUtils.createAuthorityList("ROLE_USER")));
            try (var scope = TenantContext.openVerified(tenant)) {
                fixture.web().perform(get(route))
                        .andExpect(status().isOk())
                        .andExpect(content().contentType("application/octet-stream"))
                        .andExpect(header().string("Cache-Control", "private, no-store"))
                        .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("Beleg%20M%C3%A4rz.pdf")))
                        .andExpect(content().bytes(bytes));
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void nativeMultipartRoutesReserveStageAndRegisterOnlyValidFiles() throws Exception {
        try (var fixture = fixture()) {
            var tenant = TenantId.of(UUID.randomUUID());
            fixture.web().perform(multipart("/uploads").part(new MockPart("file", "invoice.pdf", new byte[] {1})))
                    .andExpect(status().isUnauthorized());
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated("fixture", null,
                            AuthorityUtils.createAuthorityList("ROLE_USER")));
            try (var scope = TenantContext.openVerified(tenant)) {
                fixture.web().perform(get("/uploads"))
                        .andExpect(status().isOk())
                        .andExpect(content().string(org.hamcrest.Matchers.containsString("enctype=\"multipart/form-data\"")))
                        .andExpect(content().string(org.hamcrest.Matchers.containsString("type=\"file\" name=\"file\"")));
                fixture.web().perform(multipart("/uploads").param("title", "invoice"))
                        .andExpect(status().isBadRequest());
                fixture.web().perform(multipart("/uploads").param("title", "invoice")
                                .part(new MockPart("file", "invoice.pdf", new byte[4])))
                        .andExpect(status().isPayloadTooLarge());
                assertEquals(0, fixture.count("reservations"));
                byte[] bytes = {1, 2, 3};
                fixture.web().perform(multipart("/uploads").param("title", "invoice")
                                .part(new MockPart("file", "invoice.pdf", bytes)))
                        .andExpect(status().isSeeOther());
                assertEquals(1, fixture.count("reservations"));
                assertEquals(1, fixture.count("registrations"));
                UUID version = (UUID) fixture.probe().getField("reserved").get(null);
                var storage = new FileUploadStorage(temporary.resolve("attachments"));
                try (var content = storage.openForReview(tenant.value(), version)) {
                    assertArrayEquals(bytes, content.readAllBytes());
                }
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void rendersTemplateWithoutCallingAUsecase() throws Exception {
        try (var fixture = fixture()) {
            fixture.web().perform(get("/info/about"))
                    .andExpect(status().isOk())
                    .andExpect(view().name("about"));
            assertEquals(0, fixture.count("loads"));
        }
    }

    @Test
    @Timeout(60)
    void mvcArgumentMappingsHaveExecutableBreakpointsAndTheirActualWireLocals() throws Exception {
        try (var fixture = fixture()) {
            var compiler = new VernacCompiler();
        var project = compiler.analyzeProject(temporary.resolve("src/main/vernac"));
        var result = compiler.compileProject(temporary.resolve("src/main/vernac"));
            var target =
                    result.debugMap().entries().stream()
                            .filter(
                                    e ->
                                            e.javaClass().equals("mvc.adapter.inbound.http.Page")
                                                    && e.method().equals("__submit"))
                            .findFirst()
                            .orElseThrow();
            var connector = Bootstrap.virtualMachineManager().defaultConnector();
            var options = connector.defaultArguments();
            options.get("main").setValue("fixture.Probe");
            options.get("options")
                    .setValue(
                            "-classpath \""
                                    + temporary.resolve("classes")
                                    + java.io.File.pathSeparator
                                    + System.getProperty("java.class.path")
                                    + "\"");
            var vm = connector.launch(options);
            int stops = 0;
            boolean finished = false;
            try {
                var prepare = vm.eventRequestManager().createClassPrepareRequest();
                prepare.addClassFilter(target.javaClass());
                prepare.setSuspendPolicy(EventRequest.SUSPEND_ALL);
                prepare.enable();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
                while (!finished && System.nanoTime() < deadline) {
                    var events = vm.eventQueue().remove(1000);
                    if (events == null) continue;
                    for (var event : events) {
                        if (event instanceof ClassPrepareEvent ready) {
                            var location =
                                    ready
                                            .referenceType()
                                            .locationsOfLine(target.javaLine())
                                            .stream()
                                            .filter(l -> l.method().name().equals("__submit"))
                                            .findFirst()
                                            .orElseThrow();
                            var breakpoint =
                                    vm.eventRequestManager().createBreakpointRequest(location);
                            breakpoint.setSuspendPolicy(EventRequest.SUSPEND_ALL);
                            breakpoint.enable();
                        } else if (event instanceof BreakpointEvent stopped) {
                            stops++;
                            var frame = stopped.thread().frame(0);
                            assertEquals("__submit", stopped.location().method().name());
                            var wire = frame.visibleVariableByName("__wire0");
                            assertNotNull(wire);
                            assertEquals(
                                    "parcel", ((StringReference) frame.getValue(wire)).value());
                        } else if (event instanceof VMDeathEvent
                                || event instanceof VMDisconnectEvent) finished = true;
                    }
                    if (!finished) events.resume();
                }
                assertTrue(finished);
                assertEquals(1, stops);
                assertTrue(vm.process().waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, vm.process().exitValue());
            } finally {
                try {
                    vm.dispose();
                } catch (VMDisconnectedException ignored) {
                }
                if (!vm.process().waitFor(10, TimeUnit.SECONDS)) vm.process().destroyForcibly();
            }
        }
    }

    @Test
    void renderRedirectAbsentAndExactWireDefaultsWork() throws Exception {
        try (var f = fixture()) {
            var board =
                    f.web.perform(get("/"))
                            .andExpect(status().isOk())
                            .andExpect(view().name("board"))
                            .andReturn();
            assertTrue(
                    board.getModelAndView()
                            .getModel()
                            .get("page")
                            .toString()
                            .contains("Fresh page 1"));
            f.web.perform(submit("valid"))
                    .andExpect(status().isSeeOther())
                    .andExpect(redirectedUrl("/"))
                    .andExpect(flash().attribute("notice", "Saved."));
            f.web.perform(get("/maybe"))
                    .andExpect(status().isNotFound())
                    .andExpect(view().name("missing"));
            f.web.perform(get("/").param("page", "abc")).andExpect(status().isBadRequest());
            f.web.perform(get("/").param("page", "0")).andExpect(status().isConflict());
            assertEquals(1, f.count("submits"));
        }
    }

    @Test
    void fragmentResponsesRenderOnlyThePanelAndPreserveSafeFeedback() throws Exception {
        try (var f = fixture()) {
            for (String title : List.of("valid", "budget")) {
                var response = f.web.perform(post("/submit-fragment")
                                .contentType("application/x-www-form-urlencoded")
                                .header("HX-Request", "true")
                                .param("title", title).param("password", "private"))
                        .andExpect(status().is(title.equals("budget") ? 409 : 200))
                        .andExpect(view().name("planning :: panel"))
                        .andReturn();
                String html = response.getResponse().getContentAsString();
                assertTrue(html.contains("<section"), html);
                assertFalse(html.contains("Full layout"), html);
                assertFalse(html.contains("private"), html);
                if (title.equals("budget")) {
                    assertTrue(html.contains("No planning budget remains."), html);
                    assertTrue(html.contains("budget"), html);
                }
            }
            var localized = f.web.perform(post("/submit-fragment")
                            .contentType("application/x-www-form-urlencoded")
                            .locale(Locale.GERMAN).param("title", "budget"))
                    .andExpect(status().isConflict()).andReturn();
            assertEquals("Kein Planungsbudget verfügbar.", error(localized).message());
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "vernac.htmx.script", matches = ".+")
    void browserSwapsGeneratedMvcSuccessAndConflictFragments() throws Exception {
        byte[] htmx = Files.readAllBytes(Path.of(System.getProperty("vernac.htmx.script")));
        try (var f = fixture()) {
            var server = com.sun.net.httpserver.HttpServer.create(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/htmx.js", exchange -> browserResponse(exchange, 200, "text/javascript", htmx));
            server.createContext("/submit-fragment", exchange -> {
                try {
                    var request = post("/submit-fragment")
                            .header("HX-Request", exchange.getRequestHeaders().getFirst("HX-Request"))
                            .contentType(exchange.getRequestHeaders().getFirst("Content-Type"))
                            .content(exchange.getRequestBody().readAllBytes());
                    var response = f.web.perform(request).andReturn().getResponse();
                    browserResponse(exchange, response.getStatus(), "text/html; charset=UTF-8",
                            response.getContentAsByteArray());
                } catch (Exception failure) {
                    browserResponse(exchange, 500, "text/plain", failure.toString().getBytes(StandardCharsets.UTF_8));
                }
            });
            server.createContext("/", exchange -> browserResponse(exchange, 200, "text/html; charset=UTF-8", """
                    <!doctype html>
                    <meta name="htmx-config" content='{"responseHandling":[{"code":"409","swap":true},{"code":"[23]..","swap":true}]}'>
                    <script src="/htmx.js"></script>
                    <form hx-post="/submit-fragment" hx-target="#result">
                      <input name="title">
                      <input name="password" type="hidden" value="private-input">
                      <button>Save</button>
                    </form>
                    <div id="result"></div>
                    """.getBytes(StandardCharsets.UTF_8)));
            server.start();
            try {
                var log = temporary.resolve("htmx-browser.log");
                var browser = new ProcessBuilder("python3", "src/test/browser/mvc-fragment.py",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/")
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                try {
                    assertTrue(browser.waitFor(45, TimeUnit.SECONDS), "The htmx browser test timed out.");
                    assertEquals(0, browser.exitValue(), Files.readString(log));
                } finally {
                    if (browser.isAlive()) browser.destroyForcibly();
                }
            } finally {
                server.stop(0);
            }
        }
    }

    private static void browserResponse(com.sun.net.httpserver.HttpExchange exchange, int status,
            String type, byte[] body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Test
    void exactErrorCodeSelectsPublicFeedbackBeforeGenericValidation() throws Exception {
        try (var f = fixture()) {
            for (String input : List.of("budget", "native-budget")) {
                var result = f.web.perform(submit(input))
                        .andExpect(status().isConflict())
                        .andExpect(view().name("board"))
                        .andReturn();
                assertEquals("BUDGET_EXHAUSTED", error(result).code());
                assertEquals("No planning budget remains.", error(result).message());
                assertEquals(Map.of("form.title", input), result.getModelAndView().getModel().get("inputs"));
            }
            var unknown = f.web.perform(submit("budget-detail"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(view().name("problem"))
                    .andReturn();
            assertFalse(error(unknown).message().contains("PRIVATE_DETAIL"));
        }
    }

    @Test
    void missingFormContentTypeUsesTheDeclaredRequestPolicy() throws Exception {
        try (var f = fixture()) {
            var missing = f.web.perform(post("/submit").content("title=ignored").param("title", "ignored"))
                    .andExpect(status().isBadRequest())
                    .andExpect(view().name("board"))
                    .andReturn();
            assertEquals("FORM_INPUT", error(missing).code());
            assertEquals(Map.of(), missing.getModelAndView().getModel().get("inputs"));
            for (String mediaType : List.of("application/octet-stream", "application/json")) {
                f.web.perform(post("/submit").contentType(mediaType).content("title=invalid"))
                        .andExpect(status().isUnsupportedMediaType());
            }
            f.web.perform(post("/custom").content("title=ignored"))
                    .andExpect(status().isUnsupportedMediaType());
            assertEquals(0, f.count("submits"));
            assertEquals(0, f.count("policies"));
            assertEquals(1, f.count("loads"));
        }
    }

    @Test
    void redisplayPreservesOnlyDeclaredNonSensitiveInputsAndDoesNotRepeatThePost()
            throws Exception {
        try (var f = fixture()) {
            var result =
                    f.web.perform(
                                    submit("invalid")
                                            .param("password", "PRIVATE_PASSWORD")
                                            .param("note", "keep this")
                                            .param("undeclared", "PRIVATE_EXTRA")
                                            .header("Authorization", "PRIVATE_AUTH"))
                            .andExpect(status().isUnprocessableContent())
                            .andExpect(view().name("board"))
                            .andReturn();
            assertEquals("FORM_VALIDATION", error(result).code());
            assertEquals(
                    Map.of("form.title", "invalid", "form.note", "keep this"),
                    result.getModelAndView().getModel().get("inputs"));
            assertFalse(error(result).message().contains("PRIVATE"));
            assertEquals(1, f.count("submits"));
            assertEquals(1, f.count("loads"));
            f.web.perform(submit("one").param("title", "two"))
                    .andExpect(status().isBadRequest())
                    .andExpect(view().name("board"));
            assertEquals(1, f.count("submits"));
            assertEquals(2, f.count("loads"));
            f.web.perform(post("/submit").contentType("application/x-www-form-urlencoded"))
                    .andExpect(status().isBadRequest())
                    .andExpect(view().name("board"));
        }
    }

    @Test
    void sharedTypedErrorPoliciesChooseSafeHtmlResponsesAndTechnicalFailuresAreLogged()
            throws Exception {
        Logger logger = Logger.getLogger("org.vernac.runtime.http.inbound.MvcResponses");
        List<LogRecord> records = new ArrayList<>();
        boolean parents = logger.getUseParentHandlers();
        var handler =
                new Handler() {
                    public void publish(LogRecord record) {
                        records.add(record);
                    }

                    public void flush() {}

                    public void close() {}
                };
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        try (var f = fixture()) {
            for (var entry :
                    Map.of(
                                    "reject",
                                    409,
                                    "other-reject",
                                    422,
                                    "missing",
                                    404,
                                    "conflict",
                                    409,
                                    "stale",
                                    409,
                                    "timeout",
                                    503,
                                    "bug",
                                    500)
                            .entrySet()) {
                var response =
                        f.web.perform(submit(entry.getKey()))
                                .andExpect(status().is(entry.getValue()))
                                .andReturn();
                assertFalse(error(response).message().contains("PRIVATE"));
            }
            var custom =
                    f.web.perform(
                                    post("/custom")
                                            .contentType("application/x-www-form-urlencoded")
                                            .param("title", "invalid"))
                            .andExpect(status().isConflict())
                            .andReturn();
            assertEquals("CUSTOM_CONFLICT", error(custom).code());
            f.flag("failPolicy");
            var fallback =
                    f.web.perform(
                                    post("/custom")
                                            .contentType("application/x-www-form-urlencoded")
                                            .param("title", "invalid"))
                            .andExpect(status().isInternalServerError())
                            .andReturn();
            assertEquals("INTERNAL_ERROR", error(fallback).code());
            assertTrue(
                    records.stream()
                                    .filter(r -> r.getLevel().intValue() >= Level.SEVERE.intValue())
                                    .count()
                            >= 3);
        } finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(parents);
        }
    }

    @Test
    void authorizationBypassesCustomPoliciesAndRedisplayBeforeAnyLoaderRuns() throws Exception {
        try (var f = fixture()) {
            f.flag("failPolicy");
            for (var route : List.of("/submit", "/custom")) {
                for (var scenario : List.of(new String[]{"auth-denied", "403", "ACCESS_DENIED"},
                        new String[]{"auth-unavailable", "503", "AUTHORIZATION_UNAVAILABLE"})) {
                    var result = f.web.perform(post(route).contentType("application/x-www-form-urlencoded")
                            .param("title", scenario[0]).param("password", "PRIVATE_PASSWORD"))
                            .andExpect(status().is(Integer.parseInt(scenario[1])))
                            .andExpect(view().name("problem")).andReturn();
                    assertEquals(scenario[2], error(result).code());
                    assertFalse(result.getModelAndView().getModel().containsKey("inputs"));
                }
            }
            assertEquals(0, f.count("loads")); assertEquals(0, f.count("policies"));
        }
    }

    @Test
    void failedRedisplayStopsAtTheFallbackWithoutRecursionOrRetry() throws Exception {
        Logger logger = Logger.getLogger("org.vernac.runtime.http.inbound.MvcResponses");
        boolean parents = logger.getUseParentHandlers();
        logger.setUseParentHandlers(false);
        try (var f = fixture()) {
            f.flag("failLoad");
            var result =
                    f.web.perform(submit("invalid"))
                            .andExpect(status().isInternalServerError())
                            .andExpect(view().name("problem"))
                            .andReturn();
            assertEquals("INTERNAL_ERROR", error(result).code());
            assertEquals(1, f.count("submits"));
            assertEquals(1, f.count("loads"));
            assertEquals(
                    Map.of("form.title", "invalid"),
                    result.getModelAndView().getModel().get("inputs"));
        } finally {
            logger.setUseParentHandlers(parents);
        }
    }
}
