// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.pack;

import com.sun.net.httpserver.HttpServer;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for authenticated Agent Pack Registry ({@code DMTOOLS_PACK_REGISTRY_TOKEN},
 * {@code DMTOOLS_PACK_REGISTRY_AUTH_SCHEME}, {@code DMTOOLS_PACK_REGISTRY_HEADERS}),
 * private GitHub Releases REST API resolution, and cross-origin S3 redirect header
 * stripping.
 */
class PackRegistryAuthTest {

    @TempDir
    Path tempDir;

    private Path packsRoot;
    private HttpServer registryServer;
    private HttpServer blobServer;
    private String registryUrl;
    private String blobUrl;

    private final Map<String, List<Map<String, String>>> registryRecordedHeaders = new ConcurrentHashMap<>();
    private final Map<String, List<Map<String, String>>> blobRecordedHeaders = new ConcurrentHashMap<>();
    private final Map<String, Handler> registryHandlers = new ConcurrentHashMap<>();
    private final Map<String, Handler> blobHandlers = new ConcurrentHashMap<>();

    @FunctionalInterface
    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        packsRoot = tempDir.resolve("packs");
        registryServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        registryServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            recordHeaders(registryRecordedHeaders, path, exchange);
            Handler h = registryHandlers.get(path);
            if (h == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            } else {
                h.handle(exchange);
            }
        });
        registryServer.start();
        registryUrl = "http://127.0.0.1:" + registryServer.getAddress().getPort();

        blobServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        blobServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            recordHeaders(blobRecordedHeaders, path, exchange);
            Handler h = blobHandlers.get(path);
            if (h == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            } else {
                h.handle(exchange);
            }
        });
        blobServer.start();
        blobUrl = "http://127.0.0.1:" + blobServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (registryServer != null) {
            registryServer.stop(0);
        }
        if (blobServer != null) {
            blobServer.stop(0);
        }
    }

    private static void recordHeaders(Map<String, List<Map<String, String>>> store,
                                      String path,
                                      com.sun.net.httpserver.HttpExchange exchange) {
        Map<String, String> flat = new HashMap<>();
        exchange.getRequestHeaders().forEach((k, vals) -> {
            if (!vals.isEmpty()) {
                flat.put(k.toLowerCase(), vals.get(0));
            }
        });
        store.computeIfAbsent(path, k -> new CopyOnWriteArrayList<>()).add(flat);
    }

    private static void respondBytes(com.sun.net.httpserver.HttpExchange ex, int status, byte[] body)
            throws IOException {
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
        ex.close();
    }

    private static byte[] buildPack(String agent, String version) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        entries.put("entry.json", "{\"name\":\"DemoJob\",\"params\":{}}".getBytes(StandardCharsets.UTF_8));
        JSONObject manifest = new JSONObject();
        manifest.put("agent", agent);
        manifest.put("version", version);
        manifest.put("sourceCommit", "abc1234");
        manifest.put("defaultEntry", "entry.json");
        List<JSONObject> files = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            files.add(new JSONObject()
                    .put("path", e.getKey())
                    .put("sha256", AgentPackResolver.sha256Hex(e.getValue()))
                    .put("mode", "0644"));
        }
        manifest.put("files", files);
        entries.put("manifest.json", manifest.toString(2).getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zos = new ZipArchiveOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                ZipArchiveEntry ze = new ZipArchiveEntry(e.getKey());
                ze.setUnixMode(0644);
                zos.putArchiveEntry(ze);
                zos.write(e.getValue());
                zos.closeArchiveEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void bearerTokenAndCustomSchemeAndJsonHeadersSentToPrivateRegistry() throws IOException {
        byte[] zip = buildPack("pr_review", "1.4.0");
        String sha = AgentPackResolver.sha256Hex(zip) + "  pr_review-1.4.0.zip\n";

        registryHandlers.put("/catalog.json", ex -> {
            if (!"Token reg-secret-123".equals(ex.getRequestHeaders().getFirst("Authorization"))
                    || !"artifactory-key-999".equals(ex.getRequestHeaders().getFirst("X-JFrog-Art-Api"))) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, "{\"pr_review\":\"1.4.0\"}".getBytes(StandardCharsets.UTF_8));
        });
        registryHandlers.put("/pr_review-1.4.0.zip", ex -> {
            if (!"Token reg-secret-123".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, zip);
        });
        registryHandlers.put("/pr_review-1.4.0.zip.sha256", ex ->
                respondBytes(ex, 200, sha.getBytes(StandardCharsets.UTF_8)));

        Map<String, String> props = Map.of(
                "DMTOOLS_PACK_REGISTRY", registryUrl,
                "DMTOOLS_PACK_REGISTRY_TOKEN", "reg-secret-123",
                "DMTOOLS_PACK_REGISTRY_AUTH_SCHEME", "Token",
                "DMTOOLS_PACK_REGISTRY_HEADERS", "{\"X-JFrog-Art-Api\":\"artifactory-key-999\",\"X-Tenant\":\"postnl\"}"
        );

        AgentPackResolver resolver = new AgentPackResolver(packsRoot, null, props::get);
        ResolvedPack pack = resolver.resolve("pr_review@latest", null);

        assertEquals("pr_review", pack.getAgent());
        assertEquals("1.4.0", pack.getVersion());
        assertTrue(Files.exists(pack.getEntryFile()));
        assertEquals("Token reg-secret-123",
                registryRecordedHeaders.get("/catalog.json").get(0).get("authorization"));
        assertEquals("artifactory-key-999",
                registryRecordedHeaders.get("/pr_review-1.4.0.zip").get(0).get("x-jfrog-art-api"));
        assertEquals("postnl",
                registryRecordedHeaders.get("/pr_review-1.4.0.zip.sha256").get(0).get("x-tenant"));
    }

    @Test
    void privateGitHubReleasesResolvedViaAssetApiAndStripsAuthOnS3Redirect() throws IOException {
        byte[] zip = buildPack("pr_review", "2.1.0");
        byte[] sha = (AgentPackResolver.sha256Hex(zip) + "  pr_review-2.1.0.zip\n").getBytes(StandardCharsets.UTF_8);

        // Browser download URLs return 404 on private GitHub repositories even with a Bearer token!
        registryHandlers.put("/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/latest/download/catalog.json",
                ex -> { ex.sendResponseHeaders(404, -1); ex.close(); });
        registryHandlers.put("/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/latest/download/pr_review-2.1.0.zip",
                ex -> { ex.sendResponseHeaders(404, -1); ex.close(); });

        // GitHub REST API /repos/<o>/<r>/releases/latest returns asset metadata with API `url`.
        String releaseJson = new JSONObject()
                .put("tag_name", "v2.1.0")
                .put("assets", List.of(
                        new JSONObject().put("name", "catalog.json")
                                .put("url", registryUrl + "/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/assets/101"),
                        new JSONObject().put("name", "pr_review-2.1.0.zip")
                                .put("url", registryUrl + "/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/assets/102"),
                        new JSONObject().put("name", "pr_review-2.1.0.zip.sha256")
                                .put("url", registryUrl + "/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/assets/103")
                )).toString();

        registryHandlers.put("/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/latest", ex -> {
            if (!"Bearer ghp-private-secret".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, releaseJson.getBytes(StandardCharsets.UTF_8));
        });

        // Asset API endpoints require Authorization + Accept: application/octet-stream, then 302 to S3 (blobServer).
        registryHandlers.put("/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/assets/101", ex -> {
            if (!"Bearer ghp-private-secret".equals(ex.getRequestHeaders().getFirst("Authorization"))
                    || !"application/octet-stream".equals(ex.getRequestHeaders().getFirst("Accept"))) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            ex.getResponseHeaders().set("Location", blobUrl + "/s3/catalog.json?X-Amz-Signature=presigned-secret");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        registryHandlers.put("/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/assets/102", ex -> {
            if (!"Bearer ghp-private-secret".equals(ex.getRequestHeaders().getFirst("Authorization"))
                    || !"application/octet-stream".equals(ex.getRequestHeaders().getFirst("Accept"))) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            ex.getResponseHeaders().set("Location", blobUrl + "/s3/pr_review-2.1.0.zip?X-Amz-Signature=presigned-secret");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        registryHandlers.put("/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/assets/103", ex -> {
            ex.getResponseHeaders().set("Location", blobUrl + "/s3/pr_review-2.1.0.zip.sha256?X-Amz-Signature=presigned-secret");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        // S3 / objects.githubusercontent.com REJECTS requests with 400 Bad Request if Authorization or custom headers leak!
        blobHandlers.put("/s3/catalog.json", ex -> {
            if (ex.getRequestHeaders().getFirst("Authorization") != null
                    || ex.getRequestHeaders().getFirst("X-Custom-Secret") != null) {
                ex.sendResponseHeaders(400, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, "{\"pr_review\":\"2.1.0\"}".getBytes(StandardCharsets.UTF_8));
        });
        blobHandlers.put("/s3/pr_review-2.1.0.zip", ex -> {
            if (ex.getRequestHeaders().getFirst("Authorization") != null
                    || ex.getRequestHeaders().getFirst("X-Custom-Secret") != null) {
                ex.sendResponseHeaders(400, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, zip);
        });
        blobHandlers.put("/s3/pr_review-2.1.0.zip.sha256", ex -> {
            if (ex.getRequestHeaders().getFirst("Authorization") != null) {
                ex.sendResponseHeaders(400, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, sha);
        });

        Map<String, String> props = Map.of(
                "DMTOOLS_PACK_REGISTRY", registryUrl + "/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/latest/download",
                "DMTOOLS_PACK_REGISTRY_TOKEN", "ghp-private-secret",
                "DMTOOLS_PACK_REGISTRY_HEADERS", "X-Custom-Secret: top-secret-header"
        );

        AgentPackResolver resolver = new AgentPackResolver(packsRoot, null, props::get);
        ResolvedPack pack = resolver.resolve("pr_review@latest", null);

        assertEquals("pr_review", pack.getAgent());
        assertEquals("2.1.0", pack.getVersion());
        // Release metadata endpoint cached across catalog + zip + sha256 (only 1 call).
        assertEquals(1, registryRecordedHeaders
                .get("/repos/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/latest").size());
        // S3 received zero Authorization / X-Custom-Secret headers.
        assertNull(blobRecordedHeaders.get("/s3/pr_review-2.1.0.zip").get(0).get("authorization"));
        assertNull(blobRecordedHeaders.get("/s3/pr_review-2.1.0.zip").get(0).get("x-custom-secret"));
    }

    @Test
    void githubSchemeAndGhTokenFallbackResolveCorrectly() {
        assertEquals("https://github.com/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/latest/download",
                PackRegistryHttp.normalizeRegistryBase("github://PostNL-BitDigital/PostNL-commercial-ai-agents"));
        assertEquals("https://github.com/PostNL-BitDigital/PostNL-commercial-ai-agents/releases/download/v1.2.3",
                PackRegistryHttp.normalizeRegistryBase("github://PostNL-BitDigital/PostNL-commercial-ai-agents@v1.2.3"));
        assertEquals("https://github.com/org/repo/releases/latest/download",
                PackRegistryHttp.normalizeRegistryBase("https://github.com/org/repo/releases/latest/"));
        assertEquals("https://github.com/org/repo/releases/download/v2.0",
                PackRegistryHttp.normalizeRegistryBase("https://github.com/org/repo/releases/tag/v2.0"));

        Map<String, String> ghFallbackProps = Map.of(
                "GH_TOKEN", "gho-fallback-token"
        );
        PackRegistryHttp http = new PackRegistryHttp(ghFallbackProps::get);
        String reg = "github://PostNL-BitDigital/PostNL-commercial-ai-agents";
        String norm = PackRegistryHttp.normalizeRegistryBase(reg);
        Map<String, String> headers = http.buildHeaders(norm + "/catalog.json", "application/octet-stream", reg, null);
        assertEquals("Bearer gho-fallback-token", headers.get("Authorization"));

        // Non-GitHub registry does NOT receive GH_TOKEN automatically unless DMTOOLS_PACK_REGISTRY_TOKEN is set.
        Map<String, String> artifactoryHeaders = http.buildHeaders(
                "https://artifactory.corp.internal/packs/catalog.json",
                "application/octet-stream",
                "https://artifactory.corp.internal/packs",
                null);
        assertNull(artifactoryHeaders.get("Authorization"));
    }

    @Test
    void headerListParsingAndRedactionNeverLeakSecrets() {
        Map<String, String> parsed = PackRegistryHttp.parseCustomHeaders(
                "PRIVATE-TOKEN: glpat-secret\nX-Extra: val:with:colons");
        assertEquals("glpat-secret", parsed.get("PRIVATE-TOKEN"));
        assertEquals("val:with:colons", parsed.get("X-Extra"));

        AgentPackException err = assertThrows(AgentPackException.class,
                () -> PackRegistryHttp.parseCustomHeaders("not-a-valid-header-without-colon-secret-xyz"));
        assertFalse(err.getMessage().contains("secret-xyz"));

        assertEquals("https://objects.githubusercontent.com/github-production-release-asset/123",
                PackRegistryHttp.safeUrlForLog(
                        "https://objects.githubusercontent.com/github-production-release-asset/123?X-Amz-Signature=supersecret"));
    }

    @Test
    void jobAgentPackResolverSharesIdenticalAuthSupport() throws IOException {
        byte[] zip = buildPack("parent_agent", "3.0.0");
        registryHandlers.put("/catalog.json", ex -> {
            if (!"Bearer job-reg-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, "{\"parent_agent\":\"3.0.0\"}".getBytes(StandardCharsets.UTF_8));
        });
        registryHandlers.put("/parent_agent-3.0.0.zip", ex -> {
            if (!"Bearer job-reg-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            respondBytes(ex, 200, zip);
        });
        registryHandlers.put("/parent_agent-3.0.0.zip.sha256", ex ->
                respondBytes(ex, 200, (AgentPackResolver.sha256Hex(zip) + "\n").getBytes(StandardCharsets.UTF_8)));

        Map<String, String> props = Map.of(
                "DMTOOLS_PACK_REGISTRY", registryUrl,
                "DMTOOLS_PACK_REGISTRY_TOKEN", "job-reg-token"
        );

        com.github.istin.dmtools.job.AgentPackResolver jobResolver =
                new com.github.istin.dmtools.job.AgentPackResolver(packsRoot, null, props::get);
        jobResolver.setRegistryBaseUrl(registryUrl);
        com.github.istin.dmtools.job.AgentPackResolver.ResolvedPack resolved =
                jobResolver.resolve("parent_agent@latest");
        assertEquals("parent_agent", resolved.agent);
        assertEquals("3.0.0", resolved.version);
    }
}
