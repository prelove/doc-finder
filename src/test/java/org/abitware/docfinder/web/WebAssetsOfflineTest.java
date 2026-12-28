package org.abitware.docfinder.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WebAssetsOfflineTest {

    private static final List<String> WEB_PAGES = Arrays.asList(
        "/web/index.html",
        "/web/preview.html",
        "/web/share.html"
    );

    private static final List<String> REQUIRED_LOCAL_ASSETS = Arrays.asList(
        "/web/vendor/js-preview/docx/lib/index.css",
        "/web/vendor/js-preview/docx/lib/index.umd.js",
        "/web/vendor/js-preview/excel/lib/index.css",
        "/web/vendor/js-preview/excel/lib/index.umd.js",
        "/web/vendor/jschardet/dist/jschardet.min.js",
        "/web/markdown-preview.css",
        "/web/markdown-preview.js",
        "/web/vendor/marked/marked.umd.js",
        "/web/vendor/dompurify/purify.min.js",
        "/web/vendor/mermaid/mermaid.min.js"
    );

    @Test
    void shouldNotUseExternalHttpResourcesInBundledWebPages() throws IOException {
        for (String page : WEB_PAGES) {
            String html = readResource(page);
            assertFalse(
                html.contains("http://") || html.contains("https://"),
                "External URL found in " + page
            );
        }
    }

    @Test
    void shouldBundleRequiredVendorAssetsForOfflinePreview() {
        for (String resource : REQUIRED_LOCAL_ASSETS) {
            assertNotNull(getClass().getResourceAsStream(resource), "Missing bundled asset: " + resource);
        }
    }

    /** Static presence check only; rendering is verified in a real browser. */
    @Test
    void shouldRenderMarkdownInEveryPreviewPage() throws IOException {
        for (String page : WEB_PAGES) {
            String html = readResource(page);
            assertTrue(html.contains("src=\"/web/markdown-preview.js\""), "renderer not loaded in " + page);
            assertTrue(html.contains("href=\"/web/markdown-preview.css\""), "styles not loaded in " + page);
            assertTrue(html.contains("DocFinderMarkdown.render("), "Markdown not rendered in " + page);
        }
        String renderer = readResource("/web/markdown-preview.js");
        assertFalse(renderer.contains("http://") || renderer.contains("https://"), "renderer must work offline");
        assertTrue(renderer.contains("DOMPurify.sanitize("), "untrusted Markdown must be sanitized");
        assertTrue(renderer.contains("securityLevel: 'strict'"), "Mermaid must stay in strict mode");
    }

    /**
     * Directory-scope UI surface — a select populated from /api/sources
     * (All sources + configured roots), per-row scope quick actions that may
     * inject an arbitrary subfolder option, copy path. Static presence check
     * only; interactive behavior is verified on a real host.
     */
    @Test
    void shouldExposeDirectoryScopeControlsInIndexPage() throws IOException {
        String html = readResource("/web/index.html");
        assertTrue(html.contains("id=\"dirSelect\""), "missing directory-scope select");
        assertTrue(html.contains("All sources"), "select must offer the all-sources option");
        assertTrue(html.contains("directory="), "search must send directory param");
        assertTrue(html.contains("dirscope-btn"), "missing row-level scope quick action");
        assertTrue(html.contains("copypath-btn"), "missing copy-path action");
        assertTrue(html.contains("parentDirectory"), "must consume server-provided parentDirectory");
        assertTrue(html.contains("/api/sources"), "the scope select must be populated from /api/sources");
        assertFalse(html.contains("/api/browse"), "no server browse API may be added");
        int fn = html.indexOf("function search()");
        String body = html.substring(fn, html.indexOf("function clearCurrentResults()"));
        assertTrue(body.indexOf("++searchToken") < body.indexOf("if (!q)"),
                "token must be invalidated before the empty-query return");
        assertTrue(body.indexOf("data.error") < body.indexOf("addToHistory(q)"),
                "history must only be written after a successful response");
        assertEquals(1, body.split("addToHistory\\(", -1).length - 1, "single history write");
    }

    private String readResource(String path) throws IOException {
        InputStream in = getClass().getResourceAsStream(path);
        assertNotNull(in, "Missing resource: " + path);
        try (InputStream stream = in) {
            byte[] bytes = StaticHandler.readAll(stream);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
}

