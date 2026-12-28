package org.abitware.docfinder.web;

import org.abitware.docfinder.util.AppPaths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 通过真实 HTTP 与 sources.txt 验证每个读取文件的接口都受来源限制。 */
class WebFileAccessHttpTest {
    @TempDir Path temp;
    private final Path sources = AppPaths.getBaseDir().resolve("sources.txt");
    private final HttpClient client = HttpClient.newHttpClient();
    private byte[] savedSources;
    private WebServer server;
    private Path inside;
    private Path outside;

    @BeforeEach
    void setUp() throws Exception {
        inside = Files.createDirectories(temp.resolve("docs")).resolve("说明 1.txt");
        outside = Files.createDirectories(temp.resolve("private")).resolve("secret.txt");
        Files.writeString(inside, "public text");
        Files.writeString(outside, "secret text");
        savedSources = Files.exists(sources) ? Files.readAllBytes(sources) : null;
        Files.createDirectories(sources.getParent());
        configure(inside.getParent());
        server = new WebServer(0, "127.0.0.1");
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) server.stop();
        if (savedSources == null) Files.deleteIfExists(sources);
        else Files.write(sources, savedSources);
    }

    @Test
    void shouldLimitEveryReadEndpointToSources() throws Exception {
        for (String endpoint : new String[]{"/api/file", "/api/text", "/api/preview"}) {
            HttpResponse<String> allowed = get(endpoint + "?path=" + encode(inside));
            assertEquals(200, allowed.statusCode(), endpoint);
            assertTrue(allowed.body().contains("public text"), endpoint);
            HttpResponse<String> denied = get(endpoint + "?path=" + encode(outside));
            assertEquals(403, denied.statusCode(), endpoint);
            assertFalse(denied.body().contains("secret"), endpoint);
        }
        assertEquals(403, get("/api/preview?path=" + encode(outside.getParent())).statusCode());
    }

    @Test
    void shouldServeSharesOnlyWhileFileIsInsideSources() throws Exception {
        assertEquals(403, createShare(outside).statusCode());

        HttpResponse<String> created = createShare(inside);
        assertEquals(200, created.statusCode());
        String token = created.body().replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
        String share = "/api/share/" + token;
        assertTrue(get(share + "/info").body().contains("说明 1.txt"));
        HttpResponse<String> file = get(share + "/file");
        assertEquals("public text", file.body());
        assertEquals("inline; filename=\"__ 1.txt\"; filename*=UTF-8''%E8%AF%B4%E6%98%8E%201.txt",
                file.headers().firstValue("Content-Disposition").orElse(null));

        configure(outside.getParent());
        assertEquals(404, get(share + "/info").statusCode());
        assertEquals(404, get(share + "/file").statusCode());
        assertEquals(200, get("/api/file?path=" + encode(outside)).statusCode());

        configure(inside.getParent());
        assertEquals("public text", get(share + "/file").body());
    }

    @Test
    void shouldRefuseLegacyShareOutsideSources() throws Exception {
        server.stop();
        ShareManager legacy = new ShareManager();
        String token = legacy.createShare(outside.toString(), 1, null, 0).token;
        server = new WebServer(0, "127.0.0.1");
        server.start();
        assertEquals(404, get("/api/share/" + token + "/info").statusCode());
        HttpResponse<String> file = get("/api/share/" + token + "/file");
        assertEquals(404, file.statusCode());
        assertFalse(file.body().contains("secret"));
    }

    private void configure(Path root) throws Exception {
        Files.writeString(sources, root.toAbsolutePath() + "|0\n");
    }

    private HttpResponse<String> createShare(Path file) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/api/share/create"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("path=" + encode(file))).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String encode(Path path) {
        return URLEncoder.encode(path.toString(), StandardCharsets.UTF_8);
    }
}
