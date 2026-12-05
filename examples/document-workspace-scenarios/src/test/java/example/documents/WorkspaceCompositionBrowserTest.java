package example.documents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceCompositionBrowserTest {
    private static final String ID = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Pattern DOCUMENT_GET = Pattern.compile("/workspace/" + ID + "/" + ID
            + "|/drafts/" + ID + "(?:/panel)?");
    private static final Pattern DOCUMENT_POST = Pattern.compile("/drafts/" + ID
            + "/(?:title(?:/autosave)?|notes(?:/autosave)?|advance|submit)");
    private static final Pattern CATALOG_GET = Pattern.compile("/catalog/cards/" + ID + "(?:/panel)?");

    @Test
    @EnabledIfSystemProperty(named = "vernac.browser.test", matches = "true")
    void composesIndependentProcessesAndKeepsTheDraftUsableDuringAnOutage(@TempDir Path temp) throws Exception {
        try (var documents = new Provider("documents", temp); var catalog = new Provider("catalog", temp);
             var client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(700)).build();
             var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            documents.start();
            catalog.start();
            var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            gateway.setExecutor(requests);
            gateway.createContext("/__fixture/catalog/stop", exchange -> control(exchange, catalog::stop));
            gateway.createContext("/__fixture/catalog/start", exchange -> control(exchange, catalog::start));
            gateway.createContext("/", exchange -> route(exchange, documents, catalog, client));
            gateway.start();
            try {
                String address = "http://127.0.0.1:" + gateway.getAddress().getPort();
                var log = temp.resolve("composition-browser.log");
                var browser = new ProcessBuilder("python3", "src/test/browser/workspace-composition.py",
                        address, WorkspaceFragmentProcess.DRAFT_ID.toString(), WorkspaceFragmentProcess.CARD_ID.toString())
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                try {
                    assertTrue(browser.waitFor(50, TimeUnit.SECONDS), "Composition browser test timed out");
                    assertEquals(0, browser.exitValue(), () -> readLog(log) + documents.diagnostics() + catalog.diagnostics());
                } finally {
                    if (browser.isAlive()) browser.destroyForcibly();
                }
            } finally {
                gateway.stop(0);
            }
        }
    }

    private static void route(HttpExchange exchange, Provider documents, Provider catalog, HttpClient client) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (method.equals("GET")) {
            String asset = switch (path) {
                case "/workspace-fragments.js", "/draft-autosave.js" -> "/static" + path;
                case "/webjars/htmx.org/2.0.8/dist/htmx.min.js" -> "/META-INF/resources" + path;
                default -> null;
            };
            if (asset != null) {
                try (var source = WorkspaceCompositionBrowserTest.class.getResourceAsStream(asset)) {
                    reply(exchange, 200, "text/javascript", java.util.Objects.requireNonNull(source, asset).readAllBytes());
                }
                return;
            }
        }
        Provider provider;
        if ((method.equals("GET") && DOCUMENT_GET.matcher(path).matches())
                || (method.equals("POST") && DOCUMENT_POST.matcher(path).matches())) {
            provider = documents;
        } else if (method.equals("GET") && CATALOG_GET.matcher(path).matches()) {
            provider = catalog;
        } else {
            reply(exchange, 404, "text/plain", new byte[0]);
            return;
        }
        URI backend = provider.endpoint();
        if (backend == null) {
            reply(exchange, 503, "text/plain", new byte[0]);
            return;
        }
        var request = HttpRequest.newBuilder(backend.resolve(path)).timeout(Duration.ofMillis(1800));
        for (String name : List.of("Cookie", "Content-Type", "Accept", "HX-Request")) {
            String value = exchange.getRequestHeaders().getFirst(name);
            if (value != null) request.header(name, value);
        }
        byte[] content = method.equals("POST") ? exchange.getRequestBody().readNBytes(16_385) : new byte[0];
        if (content.length > 16_384) {
            reply(exchange, 413, "text/plain", new byte[0]);
            return;
        }
        var body = method.equals("POST") ? HttpRequest.BodyPublishers.ofByteArray(content) : HttpRequest.BodyPublishers.noBody();
        try {
            var response = client.send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofByteArray());
            for (String name : List.of("Location", "Set-Cookie")) {
                for (String value : response.headers().allValues(name)) exchange.getResponseHeaders().add(name, value);
            }
            reply(exchange, response.statusCode(), response.headers().firstValue("Content-Type").orElse("text/html"), response.body());
        } catch (IOException unavailable) {
            reply(exchange, 503, "text/plain", new byte[0]);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reply(exchange, 503, "text/plain", new byte[0]);
        }
    }

    @FunctionalInterface
    private interface Control { void run() throws Exception; }

    private static void control(HttpExchange exchange, Control action) throws IOException {
        if (!exchange.getRequestMethod().equals("POST")) {
            reply(exchange, 405, "text/plain", new byte[0]);
            return;
        }
        try {
            action.run();
            reply(exchange, 204, "text/plain", new byte[0]);
        } catch (Exception failure) {
            reply(exchange, 500, "text/plain", failure.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void reply(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, status == 204 ? -1 : body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static String readLog(Path file) {
        try { return Files.readString(file); }
        catch (IOException unavailable) { return unavailable.toString(); }
    }

    private static final class Provider implements AutoCloseable {
        private final String kind;
        private final Path directory;
        private Process process;
        private volatile URI endpoint;
        private Path log;

        private Provider(String kind, Path directory) {
            this.kind = kind;
            this.directory = directory;
        }

        URI endpoint() { return endpoint; }

        synchronized void start() throws Exception {
            if (process != null) throw new IllegalStateException("Provider already started");
            var port = Files.createTempFile(directory, kind, ".port");
            log = Files.createTempFile(directory, kind, ".log");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    WorkspaceFragmentProcess.class.getName(), kind, port.toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            for (int attempt = 0; attempt < 160 && process.isAlive(); attempt++) {
                String published = Files.readString(port);
                if (published.matches("[0-9]+")) {
                    endpoint = URI.create("http://127.0.0.1:" + published);
                    return;
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException("Provider did not start: " + diagnostics());
        }

        synchronized void stop() throws InterruptedException {
            endpoint = null;
            if (process == null) return;
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(3, TimeUnit.SECONDS));
            }
            process = null;
        }

        String diagnostics() { return log == null ? "" : "\n" + kind + ":\n" + readLog(log); }

        @Override public void close() throws InterruptedException { stop(); }
    }
}
