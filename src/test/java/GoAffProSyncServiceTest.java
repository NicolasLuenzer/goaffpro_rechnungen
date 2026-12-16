import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GoAffProSyncServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static void initDatabase(Path db) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("initDatabase", Path.class);
        method.setAccessible(true);
        method.invoke(null, db);
    }

    private static GoAffProSyncService.UpsertResult upsert(Connection connection, String entityType, String externalId, JsonNode raw) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("upsertEntity", Connection.class, String.class, String.class, String.class, JsonNode.class);
        method.setAccessible(true);
        return (GoAffProSyncService.UpsertResult) method.invoke(null, connection, entityType, externalId, "/test", raw);
    }

    private static void markRemoteMissing(Connection connection, String entityType, String runStartedAt) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("markRemoteMissing", Connection.class, String.class, String.class);
        method.setAccessible(true);
        method.invoke(null, connection, entityType, runStartedAt);
    }

    private static void markInvalidEmptyEntities(Connection connection) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("markInvalidEmptyEntities", Connection.class);
        method.setAccessible(true);
        method.invoke(null, connection);
    }

    private static String withPagination(String path, int page, int limit) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("withPagination", String.class, int.class, int.class);
        method.setAccessible(true);
        return (String) method.invoke(null, path, page, limit);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String withPaginationMode(String path, int page, int limit, String modeName) throws Exception {
        Class<?> modeClass = Class.forName("GoAffProSyncService$PaginationMode");
        Object mode = Enum.valueOf((Class<Enum>) modeClass, modeName);
        Method method = GoAffProSyncService.class.getDeclaredMethod("withPagination", String.class, int.class, int.class, modeClass);
        method.setAccessible(true);
        return (String) method.invoke(null, path, page, limit, mode);
    }

    private static HttpServer fakeServer(FakeHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                FakeResponse response = handler.handle(exchange);
                byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(response.code(), bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception e) {
                byte[] bytes = ("{\"error\":\"" + e.getMessage() + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static String fakeBase(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private record FakeResponse(int code, String body) {
    }

    @FunctionalInterface
    private interface FakeHandler {
        FakeResponse handle(HttpExchange exchange) throws Exception;
    }

    @Test
    void syncStoreUpsertDetectsInsertedUnchangedAndUpdated(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("sync.sqlite");
        initDatabase(db);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            GoAffProSyncService.UpsertResult inserted = upsert(connection, "orders", "o1", MAPPER.readTree("""
                    {"id":"o1","total":"10.00","created_at":"2026-01-01T10:00:00Z"}
                    """));
            GoAffProSyncService.UpsertResult unchanged = upsert(connection, "orders", "o1", MAPPER.readTree("""
                    {"id":"o1","total":"10.00","created_at":"2026-01-01T10:00:00Z"}
                    """));
            GoAffProSyncService.UpsertResult updated = upsert(connection, "orders", "o1", MAPPER.readTree("""
                    {"id":"o1","total":"11.00","created_at":"2026-01-01T10:00:00Z"}
                    """));

            assertEquals(1, inserted.inserted);
            assertEquals(1, unchanged.unchanged);
            assertEquals(1, updated.updated);

            try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*), raw_json FROM sync_entities WHERE entity_type='orders'")) {
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                    assertTrue(rs.getString(2).contains("\"11.00\""));
                }
            }
        }
    }

    @Test
    void syncStoreKeepsRemoteMissingRowsAsBackup(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("sync.sqlite");
        initDatabase(db);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            upsert(connection, "affiliates", "a1", MAPPER.readTree("{\"id\":\"a1\",\"name\":\"Alt\"}"));
            markRemoteMissing(connection, "affiliates", Instant.now().plusSeconds(60).toString());
            try (PreparedStatement ps = connection.prepareStatement("SELECT state FROM sync_entities WHERE entity_type='affiliates' AND external_id='a1'")) {
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("remote_missing", rs.getString(1));
                }
            }
        }
    }

    @Test
    void syncStatusOnEmptyStoreExplainsMissingInitialSync(@TempDir Path tempDir) throws Exception {
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        GoAffProSyncService service = new GoAffProSyncService();
        var status = service.status(config);
        assertEquals("Noch nicht synchronisiert", status.get("state"));
        assertEquals(0, status.get("entityCount"));
        assertTrue(status.get("dbPath").toString().endsWith("goaffpro_sync.sqlite"));
    }

    @Test
    void stableIdsUseDocumentIdentifiersBeforeHashFallback() throws Exception {
        assertEquals("affiliate-1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"id\":\"affiliate-1\",\"email\":\"x@example.com\"}"), "affiliates"));
        assertEquals("payment-1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"id\":\"payment-1\",\"affiliate_id\":\"a1\"}"), "payments"));
        assertEquals("tx-1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"tx_id\":\"tx-1\",\"id\":\"wrong\"}"), "transactions"));
        assertEquals("order-1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"order_id\":\"order-1\",\"number\":\"100\"}"), "orders"));
        assertEquals("party-1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"sub_id\":\"party-1\",\"title\":\"Backtreff\"}"), "showcases"));
        assertEquals("asset-1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"_id\":\"asset-1\"}"), "asset_contents"));
        assertEquals("CODE1", GoAffProSyncService.extractStableId(MAPPER.readTree("{\"code\":\"CODE1\"}"), "coupons"));
    }

    @Test
    void paginationUsesLimitAsPageSizeAndKeepsPaging() throws Exception {
        assertEquals("/v1/admin/payments?limit=500", withPagination("/v1/admin/payments?limit=500", 1, 500));
        assertEquals("/v1/admin/payments?limit=500&page=2&offset=500", withPagination("/v1/admin/payments?limit=500", 2, 500));
        assertEquals("/v1/admin/payments?limit=250&page=3&offset=500", withPagination("/v1/admin/payments", 3, 250));
        assertEquals("/v1/admin/payments?limit=500&offset=500", withPaginationMode("/v1/admin/payments?limit=500", 2, 500, "OFFSET_ONLY"));
        assertEquals("/v1/admin/payments?limit=500&page=2&offset=500", withPaginationMode("/v1/admin/payments?limit=500", 2, 500, "PAGE_AND_OFFSET"));
    }

    @Test
    void emptyRawObjectsAreMarkedInvalidAndExcludedFromReports(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("goaffpro_sync.sqlite");
        initDatabase(db);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            upsert(connection, "affiliates", "empty", MAPPER.readTree("{}"));
            upsert(connection, "affiliates", "valid", MAPPER.readTree("{\"id\":\"valid\",\"name\":\"Valid\"}"));
            markInvalidEmptyEntities(connection);

            try (PreparedStatement ps = connection.prepareStatement("SELECT state FROM sync_entities WHERE entity_type='affiliates' AND external_id='empty'")) {
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("invalid_empty", rs.getString(1));
                }
            }
        }

        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        GoAffProSyncService service = new GoAffProSyncService();
        var entities = service.entities(config, "affiliates");
        assertEquals(1, entities.size());
        assertEquals("valid", entities.get(0).get("id").asText());
    }

    @Test
    void diagnosticsDoNotWriteSyncEntitiesAndDetectRepeatedPagination(@TempDir Path tempDir) throws Exception {
        HttpServer server = fakeServer(exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            String id = (query != null && (query.contains("offset=100") || query.contains("offset=200"))) ? "a2" : "a1";
            return new FakeResponse(200, "{\"affiliates\":[{\"id\":\"" + id + "\",\"name\":\"Advisor " + id + "\"}]}");
        });
        try {
            Properties config = new Properties();
            config.setProperty("goaffproSyncDataPath", tempDir.toString());
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService service = new GoAffProSyncService();
            service.runDiagnostics(config, "test-key", java.util.List.of("affiliates"));

            Path db = GoAffProSyncService.resolveDbPath(config);
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
                try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM sync_entities")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(0, rs.getInt(1));
                    }
                }
                try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*), MAX(recommendation) FROM sync_diagnostic_results")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertTrue(rs.getInt(1) >= 8);
                        assertEquals("Pagination anpassen", rs.getString(2));
                    }
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void diagnosticsRetrySmallLimitAfterGatewayTimeout(@TempDir Path tempDir) throws Exception {
        HttpServer server = fakeServer(exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            if (query != null && query.contains("limit=25")) {
                return new FakeResponse(200, "{\"traffic\":[{\"id\":\"t1\",\"created_at\":\"2026-01-01T00:00:00Z\"}]}");
            }
            return new FakeResponse(504, "{\"error\":\"timeout\"}");
        });
        try {
            Properties config = new Properties();
            config.setProperty("goaffproSyncDataPath", tempDir.toString());
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService service = new GoAffProSyncService();
            service.runDiagnostics(config, "test-key", java.util.List.of("traffic"));

            Path db = GoAffProSyncService.resolveDbPath(config);
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                 PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM sync_diagnostic_results WHERE variant='retry-limit-25-after-504' AND http_code=200")) {
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertTrue(rs.getInt(1) >= 1);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void syncUsesOffsetForPaymentsAndSkipsBrokenEndpoints(@TempDir Path tempDir) throws Exception {
        List<String> requestedPaths = Collections.synchronizedList(new java.util.ArrayList<>());
        AtomicInteger brokenEndpointCalls = new AtomicInteger();
        HttpServer server = fakeServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            String full = path + (query == null ? "" : "?" + query);
            requestedPaths.add(full);
            if (path.contains("/groups") || path.contains("/store/logs") || path.contains("/creatives")) {
                brokenEndpointCalls.incrementAndGet();
                return new FakeResponse(500, "{\"error\":\"should not be called\"}");
            }
            if (path.equals("/v1/admin/payments")) {
                int offset = query != null && query.contains("offset=1000") ? 1000 : (query != null && query.contains("offset=500") ? 500 : 0);
                int count = offset == 1000 ? 25 : 500;
                return new FakeResponse(200, "{\"payments\":" + jsonItems("id", "p", offset, count) + "}");
            }
            if (path.equals("/v1/admin/connections")) {
                return new FakeResponse(200, "{\"connections\":" + jsonItems("id", "c", 0, 500) + "}");
            }
            if (path.equals("/v1/admin/traffic")) {
                return new FakeResponse(200, "{\"traffic\":" + jsonItems("id", "t", 0, 500) + "}");
            }
            if (path.equals("/v1/admin/store/config")) {
                return new FakeResponse(200, "{\"id\":\"store\"}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = new Properties();
            config.setProperty("goaffproSyncDataPath", tempDir.toString());
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService service = new GoAffProSyncService();
            service.runSync(config, "test-key", "initial");

            assertEquals(0, brokenEndpointCalls.get());
            assertTrue(requestedPaths.stream().anyMatch(path -> path.startsWith("/v1/admin/payments?") && path.contains("offset=500") && !path.contains("page=")));
            assertTrue(requestedPaths.stream().anyMatch(path -> path.startsWith("/v1/admin/payments?") && path.contains("offset=1000") && !path.contains("page=")));

            Path db = GoAffProSyncService.resolveDbPath(config);
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
                assertEntityCount(connection, "payments", 1025);
                assertEndpointWarning(connection, "connections", "Nur erste Seite synchronisiert");
                assertEndpointWarning(connection, "traffic", "Nur erste Seite synchronisiert");
                assertEndpointWarning(connection, "groups", "HTTP 504");
                assertEndpointWarning(connection, "store_logs", "HTTP 504");
                // Deprecated ist eine Zustandsbeschreibung, kein Stoerungsfall.
                assertEndpointNote(connection, "creatives", "deprecated");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extractTotalCountReadsKnownFieldsAndIgnoresAmbiguousCount() throws Exception {
        assertEquals(1250, GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"total\":1250,\"affiliates\":[{\"id\":\"a1\"}]}"), 1));
        assertEquals(42, GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"meta\":{\"total_results\":42},\"data\":[]}"), 0));
        assertEquals(7, GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"total_count\":7}"), 0));
        assertNull(GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"affiliates\":[{\"id\":\"a1\"}]}"), 1));
        assertNull(GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"total\":\"viele\"}"), 0));
        assertNull(GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"total\":3.5}"), 0));
        assertNull(GoAffProSyncService.extractTotalCount(MAPPER.readTree("[{\"id\":\"a1\"}]"), 1));
        // total kleiner als Items der Seite ist kein plausibles Gesamtergebnis
        assertNull(GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"total\":3}"), 5));
        // "count" == Items der Seite ist mehrdeutig (oft Seitengröße) und wird verworfen
        assertNull(GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"count\":500,\"orders\":[]}"), 500));
        assertEquals(9000, GoAffProSyncService.extractTotalCount(MAPPER.readTree("{\"count\":9000,\"orders\":[]}"), 500));
    }

    @Test
    void estimateEndpointCallsCoversPaginationModes() {
        GoAffProSyncService.EndpointSpec paginated =
                new GoAffProSyncService.EndpointSpec("orders", "Orders", "orders", "/v1/admin/orders?limit=500", "orders", true, true);
        assertEquals(3, GoAffProSyncService.estimateEndpointCalls(paginated, 1250));
        assertEquals(1, GoAffProSyncService.estimateEndpointCalls(paginated, 500));
        assertEquals(1, GoAffProSyncService.estimateEndpointCalls(paginated, 0));
        assertEquals(1, GoAffProSyncService.estimateEndpointCalls(paginated, null));

        GoAffProSyncService.EndpointSpec smallLimit =
                new GoAffProSyncService.EndpointSpec("products", "Products", "products", "/v1/admin/products?limit=250", "products", true, false, 250);
        assertEquals(2, GoAffProSyncService.estimateEndpointCalls(smallLimit, 500));

        GoAffProSyncService.EndpointSpec singleton =
                new GoAffProSyncService.EndpointSpec("store_config", "Store Config", "store_config", "/v1/admin/store/config", "config", false, false).singleton();
        assertEquals(1, GoAffProSyncService.estimateEndpointCalls(singleton, null));

        GoAffProSyncService.EndpointSpec partial =
                new GoAffProSyncService.EndpointSpec("traffic", "Traffic", "traffic", "/v1/admin/traffic?limit=500", "traffic", true, true)
                        .singlePagePartial("nur erste Seite");
        assertEquals(1, GoAffProSyncService.estimateEndpointCalls(partial, 5000));

        GoAffProSyncService.EndpointSpec skipped =
                new GoAffProSyncService.EndpointSpec("creatives", "Creatives", "creatives", "/v1/admin/creatives?limit=500", "creatives", true, false)
                        .skip("deprecated");
        assertEquals(0, GoAffProSyncService.estimateEndpointCalls(skipped, 5000));
    }

    @Test
    @SuppressWarnings("unchecked")
    void runSyncReportsProgressPlanAndEta(@TempDir Path tempDir) throws Exception {
        HttpServer server = fakeServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/v1/admin/affiliates")) {
                return new FakeResponse(200, "{\"total\":2,\"affiliates\":[{\"id\":\"a1\"},{\"id\":\"a2\"}]}");
            }
            if (path.equals("/v1/admin/store/config")) {
                return new FakeResponse(200, "{\"id\":\"store\"}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = new Properties();
            config.setProperty("goaffproSyncDataPath", tempDir.toString());
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService service = new GoAffProSyncService();
            GoAffProSyncService.SyncRunResult run = service.runSync(config, "test-key", "initial");
            var statusMap = run.toStatusMap();

            assertEquals("finished", statusMap.get("phase"));
            assertEquals(100, statusMap.get("progressPercent"));
            assertTrue(((Number) statusMap.get("endpointCount")).intValue() > 0);
            assertEquals(statusMap.get("endpointCount"), statusMap.get("endpointIndex"));

            List<java.util.Map<String, Object>> planned = (List<java.util.Map<String, Object>>) statusMap.get("plannedEndpoints");
            assertNotNull(planned);
            assertFalse(planned.isEmpty());
            var affiliates = planned.stream().filter(r -> "affiliates".equals(r.get("endpointKey"))).findFirst().orElseThrow();
            assertEquals("api", affiliates.get("estimateSource"));
            assertEquals("done", affiliates.get("state"));
            assertTrue(((Number) affiliates.get("expectedTotal")).intValue() >= 2);
            var creatives = planned.stream().filter(r -> "creatives".equals(r.get("endpointKey"))).findFirst().orElseThrow();
            assertEquals("skipped", creatives.get("state"));

            // Das Affiliate-Detail-Schutzlimit greift hier (zwei Affiliates, Modus initial) und
            // gehört als bewusste Drosselung in die Hinweise, nicht in die Warnungen.
            List<String> warnungen = (List<String>) statusMap.get("warnings");
            List<String> hinweise = (List<String>) statusMap.get("notes");
            assertTrue(hinweise.stream().anyMatch(h -> h.contains("Schutzlimit")),
                    "Drosselung gehört in die Hinweise: " + hinweise);
            assertFalse(warnungen.stream().anyMatch(w -> w.contains("Schutzlimit")),
                    "Drosselung darf keine Warnung sein: " + warnungen);

            assertNull(service.status(config).get("retryWait"), "Ohne Ablehnung durch GoAffPro wird nicht gewartet");
        } finally {
            server.stop(0);
        }
    }

    // ── Tempo ───────────────────────────────────────────────────────────────────

    /**
     * Auf bestehenden Installationen stehen die alten Drosselwerte noch in den Einstellungen.
     * Sie dürfen nichts mehr bremsen: Mit 10 Calls je Stunde hinge dieser Lauf stundenlang.
     */
    @Test
    void gespeicherteDrosselwerteBremsenDenSyncNichtMehr(@TempDir Path tempDir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = fakeServer(exchange -> {
            calls.incrementAndGet();
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = configFor(tempDir);
            config.setProperty("goaffproSyncApiBase", fakeBase(server));
            config.setProperty("goaffproSyncMaxCallsPerHour", "10");
            config.setProperty("goaffproSyncMinCallSpacingMs", "60000");
            config.setProperty("goaffproSyncSlidingWindowEnabled", "false");

            assertTimeoutPreemptively(Duration.ofSeconds(20),
                    () -> new GoAffProSyncService().runSync(config, "test-key", "initial"));
            assertTrue(calls.get() > 10, "Der Test braucht mehr Calls als das alte Limit, waren aber " + calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void abgelehnteAnfrageWirdWiederholtUndDieWartezeitAngezeigt(@TempDir Path tempDir) throws Exception {
        AtomicInteger orderCalls = new AtomicInteger();
        HttpServer server = fakeServer(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/v1/admin/orders")) {
                if (orderCalls.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().set("Retry-After", "2");
                    return new FakeResponse(429, "{\"error\":\"Too many requests\"}");
                }
                return new FakeResponse(200, "{\"orders\":[{\"id\":\"o1\"}]}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = configFor(tempDir);
            config.setProperty("goaffproSyncApiBase", fakeBase(server));
            GoAffProSyncService service = new GoAffProSyncService();
            service.startAsync(config, "test-key", "delta");

            Map<String, Object> wartezeit = null;
            Map<String, Object> status;
            long ende = System.currentTimeMillis() + 30_000;
            do {
                Thread.sleep(20);
                status = service.status(config);
                if (wartezeit == null) wartezeit = (Map<String, Object>) status.get("retryWait");
            } while (Boolean.TRUE.equals(status.get("running")) && System.currentTimeMillis() < ende);

            assertEquals(Boolean.FALSE, status.get("running"), "Der Lauf muss nach der Wartezeit weitergehen");
            assertNotNull(wartezeit, "Während GoAffPro ablehnt, muss die Oberfläche das anzeigen können");
            assertEquals(429, wartezeit.get("httpCode"));
            assertNull(status.get("retryWait"), "Nach dem Lauf steht keine Wartezeit mehr an");
            assertEquals(2, orderCalls.get());
            assertEquals(1, service.entities(config, "orders").size(), "Die Daten kommen mit dem zweiten Versuch");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void abgelehnterDownloadWirdWiederholt(@TempDir Path tempDir) throws Exception {
        // Downloads zählen ins selbe Minutenkontingent; ohne Wiederholung fehlte die Datei
        AtomicInteger downloads = new AtomicInteger();
        HttpServer[] serverRef = new HttpServer[1];
        serverRef[0] = fakeServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/download/f1.pdf")) {
                if (downloads.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    return new FakeResponse(429, "{\"error\":\"Too many requests\"}");
                }
                return new FakeResponse(200, "PDF-BYTES");
            }
            if (path.equals("/v1/admin/files")) {
                return new FakeResponse(200, "{\"files\":[{\"id\":\"f1\",\"url\":\"" + fakeBase(serverRef[0]) + "/download/f1.pdf\"}]}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = configFor(tempDir);
            config.setProperty("goaffproSyncApiBase", fakeBase(serverRef[0]));

            GoAffProSyncService.SyncRunResult run = new GoAffProSyncService().runSync(config, "test-key", "initial");

            assertEquals(2, downloads.get());
            assertEquals(1, run.downloaded);
            assertFalse(run.warnings.stream().anyMatch(w -> w.contains("konnte nicht geladen werden")), run.warnings.toString());
        } finally {
            serverRef[0].stop(0);
        }
    }

    @Test
    void langeSperreWirdGemeldetStattAbgesessen(@TempDir Path tempDir) throws Exception {
        AtomicInteger orderCalls = new AtomicInteger();
        HttpServer server = fakeServer(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/v1/admin/orders")) {
                orderCalls.incrementAndGet();
                exchange.getResponseHeaders().set("Retry-After", "3600");
                return new FakeResponse(429, "{\"error\":\"Too many requests\"}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = configFor(tempDir);
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService.SyncRunResult run = assertTimeoutPreemptively(Duration.ofSeconds(20),
                    () -> new GoAffProSyncService().runSync(config, "test-key", "delta"));

            assertEquals(1, orderCalls.get(), "Eine Stunde Wartezeit wird nicht abgesessen");
            assertEquals("warning", run.status);
            assertTrue(run.warnings.stream().anyMatch(w -> w.contains("Orders") && w.contains("429")), run.warnings.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wiederholungenNachAblehnungReichenBisInsNaechsteMinutenfenster() {
        // GoAffPro zählt je Minute; kürzer gewartet schlügen alle Versuche fehl und Daten fehlten
        long summe = 0;
        for (int versuch = 1; versuch <= 3; versuch++) summe += GoAffProSyncService.retryWaitMillis(429, null, versuch);
        assertTrue(summe >= 60_000, "Nur " + summe + " ms bis zum letzten Versuch");

        assertEquals(5_000L, GoAffProSyncService.retryWaitMillis(429, "5", 1), "Die Vorgabe von GoAffPro gilt");
        assertEquals(2_000L, GoAffProSyncService.retryWaitMillis(504, null, 1), "Serverfehler: kurz warten");
        assertEquals(8_000L, GoAffProSyncService.retryWaitMillis(504, "morgen", 3), "Unlesbare Vorgabe zählt nicht");
    }

    @Test
    void restzeitFolgtDemTatsaechlichenTempo() {
        assertEquals(5L, GoAffProSyncService.SyncRunResult.etaSeconds(10, 20, 10.0), "20 Calls in 10 s: 10 weitere dauern 5 s");
        assertEquals(10L, GoAffProSyncService.SyncRunResult.etaSeconds(10, 0, 3.0), "Ohne eigenes Tempo zählt der Erfahrungswert");

        GoAffProSyncService.SyncRunResult run = new GoAffProSyncService.SyncRunResult("initial");
        run.estimatedTotalCalls = 10;
        run.apiCalls = 3;
        run.currentEndpointApiCalls = 2;
        assertEquals(5, run.toStatusMap().get("estimatedRemainingCalls"), "Calls des laufenden Endpoints zählen mit");
    }

    @Test
    void downloadSkipAvoidsRedownloadAndDeltaSkipsDownloadPhase(@TempDir Path tempDir) throws Exception {
        AtomicInteger downloadHits = new AtomicInteger();
        HttpServer[] serverRef = new HttpServer[1];
        serverRef[0] = fakeServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/download/f1.pdf")) {
                downloadHits.incrementAndGet();
                return new FakeResponse(200, "PDF-BYTES");
            }
            if (path.equals("/v1/admin/files")) {
                return new FakeResponse(200, "{\"files\":[{\"id\":\"f1\",\"url\":\"" + fakeBase(serverRef[0]) + "/download/f1.pdf\"}]}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = new Properties();
            config.setProperty("goaffproSyncDataPath", tempDir.toString());
            config.setProperty("goaffproSyncApiBase", fakeBase(serverRef[0]));

            GoAffProSyncService service = new GoAffProSyncService();
            service.runSync(config, "test-key", "initial");
            assertEquals(1, downloadHits.get(), "Initialsync lädt die Datei");

            GoAffProSyncService.SyncRunResult delta = service.runSync(config, "test-key", "delta");
            assertEquals(1, downloadHits.get(), "Delta überspringt die Download-Phase (Default)");
            assertEquals(0, delta.downloadsSkipped);

            config.setProperty("goaffproSyncDeltaDownloadsEnabled", "true");
            GoAffProSyncService.SyncRunResult deltaWithDownloads = service.runSync(config, "test-key", "delta");
            assertEquals(1, downloadHits.get(), "Vorhandene Datei wird nicht erneut geladen");
            assertEquals(1, deltaWithDownloads.downloadsSkipped);

            service.runSync(config, "test-key", "deep");
            assertEquals(2, downloadHits.get(), "Deep-Check lädt die Datei erneut (Re-Verify)");
        } finally {
            serverRef[0].stop(0);
        }
    }

    // ── Pausieren ───────────────────────────────────────────────────────────────

    private static Properties pauseTestConfig(Path tempDir, HttpServer server) {
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        config.setProperty("goaffproSyncApiBase", fakeBase(server));
        config.setProperty("goaffproSyncPreflightProbe", "false");
        return config;
    }

    /**
     * Regression: Ein Lauf arbeitet mit einer Kopie der Einstellungen vom Start. "Sync pausieren"
     * schrieb nur die gespeicherten Einstellungen, die Prüfung im Lauf sah die Pause deshalb nie -
     * der Sync lief bis zum Ende weiter, und eine Sicherung blieb so lange gesperrt.
     */
    @Test
    void pausierenHaeltLaufendenSyncNachDerAktuellenSeiteAn(@TempDir Path tempDir) throws Exception {
        Properties live = new Properties();
        AtomicBoolean pausiert = new AtomicBoolean(false);
        List<String> nachPause = Collections.synchronizedList(new java.util.ArrayList<>());
        HttpServer server = fakeServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (pausiert.get()) nachPause.add(path);
            if (path.equals("/v1/admin/orders")) {
                // Wie ein Klick auf "Sync pausieren", während die erste volle Seite geladen wird
                live.setProperty("goaffproSyncEnabled", "false");
                pausiert.set(true);
                return new FakeResponse(200, "{\"orders\":" + jsonItems("id", "o", 0, 500) + "}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = pauseTestConfig(tempDir, server);
            Path db = GoAffProSyncService.resolveDbPath(config);
            initDatabase(db);
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
                // Bestand aus einem früheren Lauf, der auf einer nicht mehr gelesenen Seite stünde
                upsert(connection, "orders", "o999", MAPPER.readTree("{\"id\":\"o999\"}"));
            }

            GoAffProSyncService service = new GoAffProSyncService();
            service.setLiveSettingsSource(() -> live);
            GoAffProSyncService.SyncRunResult run = service.runSync(config, "test-key", "initial");

            assertEquals(List.of(), nachPause, "Nach der Pause geht keine Anfrage mehr an GoAffPro");
            assertEquals("warning", run.status);
            assertTrue(run.warnings.contains("Sync wurde pausiert."), run.warnings.toString());
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
                // Seite 1 ist gespeichert; o999 gilt nicht als gelöscht, nur weil Seite 2 fehlt
                assertEntityCount(connection, "orders", 501);
                assertEndpointNote(connection, "orders", "Nach Seite 1 pausiert");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pausierenStopptAuchDieDownloadPhase(@TempDir Path tempDir) throws Exception {
        Properties live = new Properties();
        AtomicInteger downloads = new AtomicInteger();
        HttpServer[] serverRef = new HttpServer[1];
        serverRef[0] = fakeServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/download/")) {
                downloads.incrementAndGet();
                live.setProperty("goaffproSyncEnabled", "false");
                return new FakeResponse(200, "PDF-BYTES");
            }
            if (path.equals("/v1/admin/files")) {
                String base = fakeBase(serverRef[0]);
                return new FakeResponse(200, "{\"files\":[{\"id\":\"f1\",\"url\":\"" + base + "/download/f1.pdf\"},"
                        + "{\"id\":\"f2\",\"url\":\"" + base + "/download/f2.pdf\"}]}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            GoAffProSyncService service = new GoAffProSyncService();
            service.setLiveSettingsSource(() -> live);
            GoAffProSyncService.SyncRunResult run = service.runSync(pauseTestConfig(tempDir, serverRef[0]), "test-key", "initial");

            assertEquals(1, downloads.get(), "Nach der Pause wird keine weitere Datei geladen");
            assertTrue(run.warnings.contains("Sync wurde pausiert."), run.warnings.toString());
        } finally {
            serverRef[0].stop(0);
        }
    }

    @Test
    void ohneLiveQuelleLaeuftDerSyncDurch(@TempDir Path tempDir) throws Exception {
        // Unlesbare Einstellungen sind kein Grund, einen Lauf abzubrechen
        HttpServer server = fakeServer(exchange -> new FakeResponse(200, "[]"));
        try {
            GoAffProSyncService service = new GoAffProSyncService();
            service.setLiveSettingsSource(() -> { throw new java.io.IOException("Datei gesperrt"); });
            GoAffProSyncService.SyncRunResult run = service.runSync(pauseTestConfig(tempDir, server), "test-key", "initial");

            assertFalse(run.warnings.contains("Sync wurde pausiert."), run.warnings.toString());
        } finally {
            server.stop(0);
        }
    }

    private static String jsonItems(String idKey, String prefix, int start, int count) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) json.append(',');
            json.append("{\"").append(idKey).append("\":\"").append(prefix).append(start + i).append("\"}");
        }
        json.append(']');
        return json.toString();
    }

    private static void assertEntityCount(Connection connection, String entityType, int expected) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM sync_entities WHERE entity_type=? AND state='active'")) {
            ps.setString(1, entityType);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(expected, rs.getInt(1));
            }
        }
    }

    @Test
    void statusabfrageScheitertNichtWaehrendGeschriebenWird(@TempDir Path tempDir) throws Exception {
        // Reproduziert den SQLITE_BUSY-Fehler: die Oberflaeche pollt den Status, waehrend der
        // Sync-Thread schreibt. Ohne WAL + busy_timeout warf das sofort "database is locked".
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        GoAffProSyncService service = new GoAffProSyncService();
        Path db = GoAffProSyncService.resolveDbPath(config);
        initDatabase(db);

        try (Connection writer = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            try (java.sql.Statement st = writer.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA busy_timeout=10000");
            }
            writer.setAutoCommit(false);
            upsert(writer, "affiliates", "a1", MAPPER.readTree("{\"id\":\"a1\",\"name\":\"Test\"}"));
            // Schreibtransaktion bleibt absichtlich offen, waehrend der Status gelesen wird
            var status = service.status(config);
            assertNotNull(status.get("state"), "Statusabfrage muss auch bei offener Schreibtransaktion liefern");
            assertNotNull(status.get("inventory"));
            writer.commit();
        }
    }

    @Test
    void leereObjekteErscheinenNichtInDenEntitaeten(@TempDir Path tempDir) throws Exception {
        // Der TRIM-Filter macht die Abfrage unabhaengig davon, ob die Bereinigung gelaufen ist.
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        Path db = GoAffProSyncService.resolveDbPath(config);
        initDatabase(db);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            upsert(connection, "affiliates", "leer", MAPPER.readTree("{}"));
            upsert(connection, "affiliates", "gut", MAPPER.readTree("{\"id\":\"gut\",\"name\":\"Valid\"}"));
        }
        GoAffProSyncService service = new GoAffProSyncService();
        var entities = service.entities(config, "affiliates");
        assertEquals(1, entities.size(), "Leere Objekte duerfen nicht ausgeliefert werden");
        assertEquals("gut", entities.get(0).get("id").asText());
    }

    @Test
    void describeThrowableBleibtAuchOhneMeldungAussagekraeftig() {
        assertEquals("IOException: Platte voll", GoAffProSyncService.describeThrowable(new java.io.IOException("Platte voll")));
        // getMessage() ist häufig null - dann sagt der Klassenname mehr als ein leerer Text
        assertEquals("NullPointerException", GoAffProSyncService.describeThrowable(new NullPointerException()));
        assertEquals("IllegalStateException", GoAffProSyncService.describeThrowable(new IllegalStateException("   ")));
        assertEquals("Unbekannter Fehler", GoAffProSyncService.describeThrowable(null));
    }

    @Test
    void verwaisteLaeufeWerdenNachProzessstartUnterschieden(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("goaffpro_sync.sqlite");
        initDatabase(db);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            // vor dem Prozessstart -> echter Neustart; nach dem Prozessstart -> Absturz im Prozess
            insertRunRow(connection, 1, "running", "2020-01-01T10:00:00Z");
            insertRunRow(connection, 2, "running", Instant.now().plusSeconds(60).toString());
            insertRunRow(connection, 3, "success", "2020-01-01T10:00:00Z");

            Method method = GoAffProSyncService.class.getDeclaredMethod("repairOrphanRuns", Connection.class);
            method.setAccessible(true);
            method.invoke(null, connection);

            assertEquals("error", runField(connection, 1, "status"));
            assertEquals(GoAffProSyncService.ORPHAN_RESTART_MESSAGE, runField(connection, 1, "error"));
            assertEquals("error", runField(connection, 2, "status"));
            assertEquals(GoAffProSyncService.ORPHAN_CRASH_MESSAGE, runField(connection, 2, "error"));
            assertFalse(runField(connection, 1, "finished_at").isBlank(), "Verwaiste Läufe brauchen ein Endedatum");

            // Abgeschlossene Läufe bleiben unangetastet
            assertEquals("success", runField(connection, 3, "status"));
            assertEquals("", runField(connection, 3, "error"));
        }
    }

    private static void insertRunRow(Connection connection, long id, String status, String startedAt) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO sync_runs(id, mode, status, started_at, error) VALUES(?,?,?,?,'')")) {
            ps.setLong(1, id);
            ps.setString(2, "delta");
            ps.setString(3, status);
            ps.setString(4, startedAt);
            ps.executeUpdate();
        }
    }

    private static String runField(Connection connection, long id, String column) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement("SELECT " + column + " FROM sync_runs WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "Lauf " + id + " fehlt");
                return Objects.toString(rs.getString(1), "");
            }
        }
    }

    // ── Hinweis oder Warnung ────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void drosselungWirdHinweisEchteStoerungBleibtWarnung(@TempDir Path tempDir) throws Exception {
        HttpServer server = fakeServer(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/v1/admin/affiliates")) {
                return new FakeResponse(200, "{\"total\":2,\"affiliates\":[{\"id\":\"a1\"},{\"id\":\"a2\"}]}");
            }
            return new FakeResponse(200, "[]");
        });
        try {
            Properties config = new Properties();
            config.setProperty("goaffproSyncDataPath", tempDir.toString());
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService service = new GoAffProSyncService();
            GoAffProSyncService.SyncRunResult run = service.runSync(config, "test-key", "initial");
            assertTrue(((List<String>) run.toStatusMap().get("notes")).stream().anyMatch(h -> h.contains("Schutzlimit")),
                    "Drosselung fehlt schon im Laufergebnis: " + run.toStatusMap().get("notes"));

            var status = service.status(config);
            List<String> warnungen = (List<String>) status.get("warnings");
            List<String> hinweise = (List<String>) status.get("notes");

            assertTrue(hinweise.stream().anyMatch(h -> h.contains("Schutzlimit")),
                    "Drosselung gehört in die Hinweise. Hinweise=" + hinweise + " Warnungen=" + warnungen);
            assertTrue(hinweise.stream().anyMatch(h -> h.contains("deprecated")),
                    "Deprecated-Endpoint gehört in die Hinweise: " + hinweise);
            assertFalse(warnungen.stream().anyMatch(w -> w.contains("Schutzlimit")),
                    "Drosselung darf keine Warnung sein: " + warnungen);
            // Der Affiliate-Detail-Sync schreibt seine Statistik zweimal (eigener Schlüssel und
            // gemergter Affiliates-Lauf) - in der Oberfläche darf der Satz nur einmal stehen.
            assertEquals(1, hinweise.stream().filter(h -> h.contains("Schutzlimit")).count(),
                    "Hinweis steht doppelt: " + hinweise);
            assertTrue(warnungen.stream().anyMatch(w -> w.contains("HTTP 504")),
                    "Echte Störungen müssen Warnung bleiben: " + warnungen);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void statusTrenntHinweiseUndWarnungenBeimLesen(@TempDir Path tempDir) throws Exception {
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        GoAffProSyncService service = new GoAffProSyncService();
        // status() kehrt ohne vorhandene Datei früh zurück; die leere Datei genügt SQLite
        // als Datenbank, danach legt initDatabase() das Schema an.
        java.nio.file.Files.createFile(tempDir.resolve("goaffpro_sync.sqlite"));
        service.status(config);

        String sql = "INSERT INTO sync_endpoint_stats (endpoint_key, entity_type, display_name, api_path, last_status, warning) VALUES (?,?,?,?,?,?)";
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("goaffpro_sync.sqlite"));
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (String[] row : new String[][]{
                    {"a", "a", "Alpha", "/a", "note", "Bewusst gedrosselt."},
                    {"b", "b", "Beta", "/b", "warning", "Echt kaputt."}}) {
                for (int i = 0; i < row.length; i++) ps.setString(i + 1, row[i]);
                ps.executeUpdate();
            }
        }

        var status = service.status(config);
        assertEquals(List.of("Beta: Echt kaputt."), status.get("warnings"));
        assertEquals(List.of("Alpha: Bewusst gedrosselt."), status.get("notes"));
    }

    // ── Statuswahrheit ──────────────────────────────────────────────────────────

    /**
     * Regression: computeState fragte frueher lastRun.get("running") ab - einen Schluessel, den
     * weder toStatusMap() noch runRow() je setzen. "Sync laeuft" war damit unerreichbar und die
     * Oberflaeche meldete waehrend eines Laufs "Aktuell".
     */
    @Test
    void laufenderSyncHeisstAuchLaufenderSync() throws Exception {
        Properties config = new Properties();
        Map<String, Object> lastSuccess = Map.of("finishedAt", Instant.now().toString());

        assertEquals("running_initial", computeStateKey(config, true, Map.of("mode", "initial"), lastSuccess));
        assertEquals("Initialsync läuft", stateLabel("running_initial"));
        assertEquals("running", computeStateKey(config, true, Map.of("mode", "delta"), lastSuccess));
        assertEquals("Sync läuft", stateLabel("running"));

        // Pausiert waehrend eines Laufs: er haelt erst an der naechsten Pruefstelle an.
        // Bis dahin "Wird angehalten" - "Pausiert" waehrend sichtbarer Arbeit waere gelogen.
        Properties paused = new Properties();
        paused.setProperty("goaffproSyncEnabled", "false");
        assertEquals("pausing", computeStateKey(paused, true, Map.of("mode", "delta"), lastSuccess));
        assertEquals("pausing", computeStateKey(paused, true, Map.of("mode", "initial"), lastSuccess));
        assertEquals("paused", computeStateKey(paused, false, Map.of(), lastSuccess));
    }

    @Test
    void stateKeyUndBezeichnungBleibenDeckungsgleich() throws Exception {
        Properties config = new Properties();
        String frisch = Instant.now().toString();
        String alt = Instant.now().minus(java.time.Duration.ofHours(40)).toString();

        assertEquals("error", computeStateKey(config, false, Map.of("status", "error"), Map.of("finishedAt", frisch)));
        assertEquals("never", computeStateKey(config, false, Map.of(), Map.of()));
        assertEquals("ok", computeStateKey(config, false, Map.of("status", "success"), Map.of("finishedAt", frisch)));
        assertEquals("ok_warning", computeStateKey(config, false, Map.of("status", "warning"), Map.of("finishedAt", frisch)));
        assertEquals("stale", computeStateKey(config, false, Map.of("status", "success"), Map.of("finishedAt", alt)));
        assertEquals("stale_warning", computeStateKey(config, false, Map.of("status", "warning"), Map.of("finishedAt", alt)));
        assertEquals("unknown", computeStateKey(config, false, Map.of(), Map.of("finishedAt", "kein Zeitstempel")));

        for (String[] pair : new String[][]{
                {"paused", "Pausiert"}, {"pausing", "Wird angehalten"},
                {"running_initial", "Initialsync läuft"}, {"running", "Sync läuft"},
                {"error", "Fehler"}, {"never", "Noch nicht synchronisiert"},
                {"stale_warning", "Veraltet mit Warnungen"}, {"stale", "Veraltet"},
                {"ok_warning", "Synchronisiert mit Warnungen"}, {"ok", "Aktuell"}, {"unknown", "Unklar"}}) {
            assertEquals(pair[1], stateLabel(pair[0]), "Bezeichnung für " + pair[0]);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void statusMeldetLaufendeDiagnoseAlsBeschaeftigt(@TempDir Path tempDir) throws Exception {
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        var status = new GoAffProSyncService().status(config);
        // Ohne diese Felder kann die Oberflaeche eine laufende Diagnose nicht von Ruhe
        // unterscheiden - sie blockiert aber jeden Sync-Start.
        assertEquals(Boolean.FALSE, status.get("busy"));
        assertEquals(Boolean.FALSE, status.get("diagnosticsRunning"));
        assertEquals("never", status.get("stateKey"));
        assertEquals("Noch nicht synchronisiert", status.get("state"));
    }

    // ── Meldungen je Stufe ──────────────────────────────────────────────────────

    /**
     * Regression zum gemeldeten Bild: Warnung und Hinweis desselben Endpoints standen gemeinsam
     * im roten Kasten, weil die Einstufung an sync_endpoint_stats.last_status hing - also an der
     * ganzen Zeile statt an der einzelnen Meldung.
     */
    @Test
    @SuppressWarnings("unchecked")
    void warnungUndHinweisDesselbenEndpointsLandenInGetrenntenListen(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        Properties config = configFor(tempDir);
        insertEndpointStats(tempDir, "gemischt", "Gemischt", "warning", "Echt kaputt.\nBewusst gedrosselt.");
        insertEndpointMessage(tempDir, "gemischt", 0, "warning", "Echt kaputt.");
        insertEndpointMessage(tempDir, "gemischt", 1, "info", "Bewusst gedrosselt.");

        var status = service.status(config);
        List<String> warnungen = (List<String>) status.get("warnings");
        List<String> hinweise = (List<String>) status.get("notes");

        assertEquals(List.of("Gemischt: Echt kaputt."), warnungen);
        assertEquals(List.of("Gemischt: Bewusst gedrosselt."), hinweise);
        assertFalse(warnungen.stream().anyMatch(w -> w.contains("gedrosselt")),
                "Der Hinweis darf nicht zusätzlich als Warnung erscheinen: " + warnungen);
    }

    /**
     * Traffic und Connections tragen denselben Pagination-Satz, Groups und Store Logs denselben
     * 504-Satz. Wuerden Warnungen nach Text gruppiert, verschwaende je einer der beiden spurlos.
     */
    @Test
    @SuppressWarnings("unchecked")
    void gleicherWarntextAnZweiEndpunktenBleibtZweimalSichtbar(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        insertEndpointStats(tempDir, "traffic", "Traffic", "warning", "Nur erste Seite synchronisiert.");
        insertEndpointStats(tempDir, "connections", "Connections", "warning", "Nur erste Seite synchronisiert.");
        insertEndpointMessage(tempDir, "traffic", 0, "warning", "Nur erste Seite synchronisiert.");
        insertEndpointMessage(tempDir, "connections", 0, "warning", "Nur erste Seite synchronisiert.");

        List<String> warnungen = (List<String>) service.status(configFor(tempDir)).get("warnings");
        assertEquals(2, warnungen.size(), "Beide Endpunkte müssen sichtbar bleiben: " + warnungen);
        assertTrue(warnungen.contains("Traffic: Nur erste Seite synchronisiert."), warnungen.toString());
        assertTrue(warnungen.contains("Connections: Nur erste Seite synchronisiert."), warnungen.toString());
    }

    /**
     * Altzeilen mit last_status IS NULL fielen wegen des SQL-NULL-Vergleichs aus beiden Listen -
     * sichtbar waren sie nur in der Endpoint-Tabelle. Der Backfill holt sie zurueck und zerlegt
     * die zusammengeklebte Sammelspalte in einzelne Meldungen.
     */
    @Test
    @SuppressWarnings("unchecked")
    void altbestandOhneStatusWirdBeimOeffnenUebernommen(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        insertEndpointStats(tempDir, "alt", "Altbestand", null, "Erste Meldung.\nZweite Meldung.");

        List<String> warnungen = (List<String>) service.status(configFor(tempDir)).get("warnings");
        assertEquals(List.of("Altbestand: Erste Meldung.", "Altbestand: Zweite Meldung."), warnungen);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sauberEndpointBelebtAlteMeldungNichtWiederAuf(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        Properties config = configFor(tempDir);
        insertEndpointStats(tempDir, "alt", "Altbestand", "warning", "Alte Meldung.");
        assertEquals(1, ((List<String>) service.status(config).get("warnings")).size());

        // Ein sauberer Lauf leert beide Quellen. Der Backfill darf jetzt nichts nachschieben.
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("goaffpro_sync.sqlite"));
             PreparedStatement ps = c.prepareStatement("UPDATE sync_endpoint_stats SET warning='', last_status='success'")) {
            ps.executeUpdate();
        }
        deleteEndpointMessages(tempDir);

        assertEquals(List.of(), service.status(config).get("warnings"),
                "Eine geleerte Sammelspalte darf nicht erneut als Altbestand gelten");
    }

    // ── Fehlerprotokoll ─────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void fehlerprotokollHaeltDenStacktraceFest(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        Properties config = configFor(tempDir);
        logSyncFailure(config, "sync", "Sync (delta)", new java.io.IOException("Platte voll"));

        var log = service.log(config, 50, "all");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) log.get("rows");
        assertEquals(1, rows.size(), "Der Abbruch muss im Protokoll stehen: " + rows);
        assertEquals("error", rows.get(0).get("severity"));
        assertTrue(String.valueOf(rows.get(0).get("message")).contains("Platte voll"), rows.toString());
        String detail = String.valueOf(rows.get(0).get("detail"));
        assertTrue(detail.contains("java.io.IOException"), "Stacktrace fehlt: " + detail);
        assertTrue(detail.contains("\tat "), "Stacktrace-Zeilen fehlen: " + detail);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fehlerprotokollFiltertAufFehlerUndWarnungen(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        insertLogRow(tempDir, "error", "Ein Fehler.");
        insertLogRow(tempDir, "warning", "Eine Warnung.");
        insertLogRow(tempDir, "info", "Ein Hinweis.");

        var problems = service.log(configFor(tempDir), 50, "problems");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) problems.get("rows");
        assertEquals(2, rows.size(), rows.toString());
        assertFalse(rows.stream().anyMatch(r -> "info".equals(r.get("severity"))), rows.toString());
        assertEquals(3, ((List<Map<String, Object>>) service.log(configFor(tempDir), 50, "all").get("rows")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fehlerprotokollLiefertNeuesteZuerstUndMeldetGekappteMenge(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        for (int i = 1; i <= 5; i++) insertLogRow(tempDir, "warning", "Meldung " + i);

        var log = service.log(configFor(tempDir), 2, "all");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) log.get("rows");
        assertEquals(2, rows.size());
        assertEquals("Meldung 5", rows.get(0).get("message"), "Neueste zuerst");
        assertEquals(5L, log.get("totalRows"));
        assertEquals(Boolean.TRUE, log.get("truncated"));
    }

    @Test
    void fehlerprotokollWirdAufMaximaleZeilenzahlGekappt(@TempDir Path tempDir) throws Exception {
        openEmptyDatabase(tempDir);
        Path db = tempDir.resolve("goaffpro_sync.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO sync_log(ts,severity,source,message) VALUES(?,?,?,?)")) {
                for (int i = 0; i < 5100; i++) {
                    ps.setString(1, Instant.now().toString());
                    ps.setString(2, "info");
                    ps.setString(3, "sync");
                    ps.setString(4, "Meldung " + i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            pruneSyncLog(c);
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*), MAX(message) FROM sync_log");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(5000, rs.getInt(1), "Auf 5000 Zeilen kappen");
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT message FROM sync_log ORDER BY id DESC LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("Meldung 5099", rs.getString(1), "Die jüngste Zeile muss überleben");
            }
        }
    }

    @Test
    void fehlerprotokollTextIstKopierfertig(@TempDir Path tempDir) throws Exception {
        GoAffProSyncService service = openEmptyDatabase(tempDir);
        Properties config = configFor(tempDir);
        logSyncFailure(config, "sync", "Sync (delta)", new java.io.IOException("Platte voll"));

        String text = String.valueOf(service.log(config, 50, "all").get("text"));
        assertTrue(text.startsWith("GoAffPro Sync – Fehlerprotokoll"), text);
        assertTrue(text.contains("Erzeugt:"), text);
        assertTrue(text.contains("(Europe/Berlin)"), text);
        assertTrue(text.contains("Datenbank:"), "Ohne Pfad ist ein hochgeladener Auszug nicht einzuordnen");
        assertTrue(text.contains("alle Meldungen"), text);
        assertTrue(text.matches("(?s).*\\[\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2}\\].*"), text);
        assertTrue(text.contains("FEHLER"), text);
        assertTrue(text.contains("    java.io.IOException"), "Stacktrace muss eingerückt sein: " + text);
        assertFalse(text.contains("<"), "Der Kopiertext darf kein Markup enthalten");
    }

    @Test
    @SuppressWarnings("unchecked")
    void einLaufSchreibtGenauEineAbschlusszeile(@TempDir Path tempDir) throws Exception {
        HttpServer server = fakeServer(exchange -> new FakeResponse(200, "[]"));
        try {
            Properties config = configFor(tempDir);
            config.setProperty("goaffproSyncApiBase", fakeBase(server));

            GoAffProSyncService service = new GoAffProSyncService();
            service.runSync(config, "test-key", "delta");

            List<Map<String, Object>> rows = (List<Map<String, Object>>) service.log(config, 500, "all").get("rows");
            assertEquals(1, rows.stream().filter(r -> String.valueOf(r.get("message")).startsWith("Lauf beendet")).count(),
                    "Genau eine Abschlusszeile je Lauf: " + rows);
            assertEquals(1, rows.stream().filter(r -> String.valueOf(r.get("message")).startsWith("Lauf gestartet")).count(),
                    "Genau eine Startzeile je Lauf: " + rows);
        } finally {
            server.stop(0);
        }
    }

    // ── Hilfsmethoden ───────────────────────────────────────────────────────────

    private static Properties configFor(Path tempDir) {
        Properties config = new Properties();
        config.setProperty("goaffproSyncDataPath", tempDir.toString());
        return config;
    }

    /** status() kehrt ohne Datei früh zurück; die leere Datei genügt SQLite, initDatabase legt an. */
    private static GoAffProSyncService openEmptyDatabase(Path tempDir) throws Exception {
        java.nio.file.Files.createFile(tempDir.resolve("goaffpro_sync.sqlite"));
        GoAffProSyncService service = new GoAffProSyncService();
        service.status(configFor(tempDir));
        return service;
    }

    private static void insertEndpointStats(Path tempDir, String key, String displayName,
                                            String lastStatus, String warning) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("goaffpro_sync.sqlite"));
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO sync_endpoint_stats (endpoint_key, entity_type, display_name, api_path, last_status, warning)"
                             + " VALUES (?,?,?,?,?,?)")) {
            ps.setString(1, key);
            ps.setString(2, key);
            ps.setString(3, displayName);
            ps.setString(4, "/" + key);
            ps.setString(5, lastStatus);
            ps.setString(6, warning);
            ps.executeUpdate();
        }
    }

    private static void insertEndpointMessage(Path tempDir, String key, int seq, String severity, String message) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("goaffpro_sync.sqlite"));
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO sync_endpoint_messages(endpoint_key, seq, severity, message, updated_at) VALUES(?,?,?,?,?)")) {
            ps.setString(1, key);
            ps.setInt(2, seq);
            ps.setString(3, severity);
            ps.setString(4, message);
            ps.setString(5, Instant.now().toString());
            ps.executeUpdate();
        }
    }

    private static void deleteEndpointMessages(Path tempDir) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("goaffpro_sync.sqlite"));
             PreparedStatement ps = c.prepareStatement("DELETE FROM sync_endpoint_messages")) {
            ps.executeUpdate();
        }
    }

    private static void insertLogRow(Path tempDir, String severity, String message) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("goaffpro_sync.sqlite"));
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO sync_log(ts,severity,source,message) VALUES(?,?,?,?)")) {
            ps.setString(1, Instant.now().toString());
            ps.setString(2, severity);
            ps.setString(3, "sync");
            ps.setString(4, message);
            ps.executeUpdate();
        }
    }

    private static String computeStateKey(Properties config, boolean running,
                                          Map<String, Object> lastRun, Map<String, Object> lastSuccess) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod(
                "computeStateKey", Properties.class, boolean.class, Map.class, Map.class);
        method.setAccessible(true);
        return (String) method.invoke(null, config, running, lastRun, lastSuccess);
    }

    private static String stateLabel(String stateKey) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("stateLabel", String.class);
        method.setAccessible(true);
        return (String) method.invoke(null, stateKey);
    }

    private static void logSyncFailure(Properties config, String source, String context, Throwable t) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod(
                "logSyncFailure", Properties.class, String.class, String.class, Throwable.class);
        method.setAccessible(true);
        method.invoke(null, config, source, context, t);
    }

    private static void pruneSyncLog(Connection connection) throws Exception {
        Method method = GoAffProSyncService.class.getDeclaredMethod("pruneSyncLog", Connection.class);
        method.setAccessible(true);
        method.invoke(null, connection);
    }


    private static void assertEndpointWarning(Connection connection, String endpointKey, String expectedPart) throws Exception {
        assertEndpointMessage(connection, endpointKey, expectedPart, "warning");
    }

    private static void assertEndpointNote(Connection connection, String endpointKey, String expectedPart) throws Exception {
        assertEndpointMessage(connection, endpointKey, expectedPart, "note");
    }

    /**
     * Prueft neben dem Text ausdruecklich die Einstufung in last_status. Ohne diese Prüfung
     * liefe der Test fuer einen zum Hinweis herabgestuften Endpoint still weiter durch.
     */
    private static void assertEndpointMessage(Connection connection, String endpointKey,
                                              String expectedPart, String expectedStatus) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT complete, warning, last_status FROM sync_endpoint_stats WHERE endpoint_key=?")) {
            ps.setString(1, endpointKey);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "missing endpoint stats for " + endpointKey);
                assertFalse(rs.getBoolean("complete"), endpointKey + " should be marked incomplete");
                assertTrue(rs.getString("warning").contains(expectedPart), rs.getString("warning"));
                assertEquals(expectedStatus, rs.getString("last_status"),
                        endpointKey + " ist als " + rs.getString("last_status") + " eingestuft");
            }
        }
    }
}
