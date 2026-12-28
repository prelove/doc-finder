package org.abitware.docfinder.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WebFileAccessTest {
    @TempDir Path temp;
    private Path docs;
    private Path secret;
    private WebFileAccess access;

    @BeforeEach
    void setUp() throws Exception {
        docs = Files.createDirectories(temp.resolve("docs"));
        secret = write(temp.resolve("private/secret.txt"));
        access = forRoots(docs);
    }

    @Test
    void shouldAllowFilesInsideSource() throws Exception {
        Path file = write(docs.resolve("子目录/报告..最终版.txt"));
        WebFileAccess.Resolved resolved = access.resolveFile(file.toString());
        assertEquals(file, resolved.requested());
        assertEquals(file.toRealPath(), resolved.real());
        assertEquals("报告..最终版.txt", resolved.name());
    }

    @Test
    void shouldDenyFilesOutsideSourceWithoutRevealingExistence() {
        assertDenied(403, secret.toString());
        assertDenied(403, temp.resolve("private/missing.txt").toString());
        assertDenied(404, docs.resolve("missing.txt").toString());
    }

    @Test
    void shouldDenySiblingSharingNamePrefix() throws Exception {
        assertDenied(403, write(temp.resolve("docs-private/a.txt")).toString());
    }

    @Test
    void shouldRejectTraversalRelativeAndMalformedPaths() {
        String sep = docs.getFileSystem().getSeparator();
        assertDenied(400, docs + sep + ".." + sep + "private" + sep + "secret.txt");
        assertDenied(400, docs + sep + "..");
        assertDenied(400, "docs/a.txt");
        assertDenied(400, docs + sep + "a\0.txt");
        assertDenied(400, " ");
        assertDenied(400, null);
    }

    @Test
    void shouldDenyLinksLeavingSource() throws Exception {
        link(docs.resolve("file-link.txt"), secret);
        link(docs.resolve("dir-link"), secret.getParent());
        link(docs.resolve("chain.txt"), docs.resolve("file-link.txt"));
        assertDenied(403, docs.resolve("file-link.txt").toString());
        assertDenied(403, docs.resolve("dir-link/secret.txt").toString());
        assertDenied(403, docs.resolve("chain.txt").toString());
    }

    @Test
    void shouldAllowLinksStayingInsideConfiguredSources() throws Exception {
        Path target = write(docs.resolve("blob"));
        link(docs.resolve("report.pdf"), target);
        WebFileAccess.Resolved resolved = access.resolveFile(docs.resolve("report.pdf").toString());
        assertEquals("report.pdf", resolved.name());
        assertEquals(target.toRealPath(), resolved.real());

        link(docs.resolve("other"), secret.getParent());
        Path viaLink = docs.resolve("other/secret.txt");
        assertDenied(403, viaLink.toString());
        assertEquals(secret.toRealPath(),
                forRoots(docs, secret.getParent()).resolveFile(viaLink.toString()).real());
    }

    @Test
    void shouldAllowSourceThatIsItselfALink() throws Exception {
        write(docs.resolve("a.txt"));
        Path alias = temp.resolve("alias");
        link(alias, docs);
        assertNotNull(forRoots(alias).resolveFile(alias.resolve("a.txt").toString()));
    }

    @Test
    void shouldTreatDirectoriesAsMissingFiles() throws Exception {
        assertTrue(access.resolve(docs.toString()).isDirectory());
        assertDenied(404, docs.toString());
    }

    @Test
    void shouldFailClosedWithoutUsableSources() throws Exception {
        Path file = write(docs.resolve("a.txt"));
        access = forRoots();
        assertDenied(403, file.toString());
        access = new WebFileAccess(() -> { throw new IOException("unreadable"); });
        assertDenied(503, file.toString());
    }

    @Test
    void shouldIgnoreOfflineSourceWhenAnotherMatches() throws Exception {
        Path file = write(docs.resolve("a.txt"));
        assertNotNull(forRoots(temp.resolve("offline"), docs).resolveFile(file.toString()));
        assertDenied(404, temp.resolve("offline/a.txt").toString(), forRoots(temp.resolve("offline")));
    }

    @Test
    void shouldMatchNetworkAliasByDirectoryIdentity() throws Exception {
        // 模拟映射盘：来源为 mapped，链接解析后的真实路径却以 unc 开头。
        Path mapped = temp.resolve("mapped/docs");
        Path unc = temp.resolve("unc/docs");
        WebFileAccess.SameFile sameDirectory = (a, b) -> a.equals(unc) && b.equals(mapped);
        assertTrue(WebFileAccess.isInside(unc.resolve("sub/a.txt"), mapped, sameDirectory));
        assertFalse(WebFileAccess.isInside(temp.resolve("unc/other/a.txt"), mapped, sameDirectory));
    }

    @Test
    void shouldNotTrustFileSystemsReportingEverythingAsSameFile() throws Exception {
        assertFalse(WebFileAccess.isInside(secret, docs, (a, b) -> true));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void shouldHandleWindowsPathForms() throws Exception {
        Path file = write(docs.resolve("a.txt"));
        assertNotNull(access.resolveFile(file.toString().toUpperCase(java.util.Locale.ROOT)));
        assertNotNull(access.resolveFile(file.toString().replace('\\', '/')));
        // 未配置的 UNC 主机在词法阶段就被拒，不会发起连接。
        assertDenied(403, "\\\\unconfigured-host\\share\\a.txt");
        access = forRoots(Paths.get("\\\\server\\share"));
        assertDenied(403, "\\\\server\\share2\\a.txt");
    }

    private static WebFileAccess forRoots(Path... roots) {
        return new WebFileAccess(() -> List.of(roots));
    }

    private void assertDenied(int status, String path) {
        assertDenied(status, path, access);
    }

    private static void assertDenied(int status, String path, WebFileAccess access) {
        assertEquals(status, assertThrows(WebFileAccess.DeniedException.class,
                () -> access.resolveFile(path), path).status, path);
    }

    private static Path write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "content");
    }

    private static void link(Path link, Path target) {
        boolean created;
        try {
            Files.createSymbolicLink(link, target);
            created = true;
        } catch (IOException | UnsupportedOperationException e) {
            created = false; // Windows 未授予创建符号链接的权限
        }
        assumeTrue(created, "symbolic links are not available");
    }
}
