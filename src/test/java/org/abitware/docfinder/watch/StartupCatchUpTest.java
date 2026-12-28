package org.abitware.docfinder.watch;

import org.abitware.docfinder.index.IndexSettings;
import org.abitware.docfinder.index.LuceneIndexer;
import org.abitware.docfinder.util.Utils;
import org.abitware.docfinder.watch.NetPollerService.ReconcileResult;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 软件关闭期间的变化：个别读不到的路径不得让整个来源补不上。 */
class StartupCatchUpTest {
    @TempDir Path temp;
    private final IndexSettings settings = new IndexSettings();
    private Path source;
    private Path index;
    private Path locked;

    @BeforeEach
    void setUp() throws Exception {
        source = Files.createDirectory(temp.resolve("source"));
        index = temp.resolve("index");
        settings.includeExt = Collections.emptyList();
        settings.parseTextLike = false;
    }

    @AfterEach
    void unlock() throws Exception {
        if (locked != null) Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
    }

    @Test
    void shouldIndexOtherChangesAndKeepDocumentsUnderUnreadableFolder() throws Exception {
        Path hidden = write(Files.createDirectory(source.resolve("m-locked")).resolve("hidden.dat"));
        Path gone = write(source.resolve("gone.dat"));
        buildIndex();
        Files.delete(gone);
        Path before = write(source.resolve("a-new.dat"));
        Path after = write(source.resolve("z-new.dat"));
        lock(hidden.getParent());

        assertEquals(ReconcileResult.PARTIAL, reconcile());

        assertTrue(hasPath(before));
        assertTrue(hasPath(after));
        assertFalse(hasPath(gone));
        assertTrue(hasPath(hidden), "an unreadable folder is no evidence that its files were deleted");
    }

    @Test
    void shouldCompleteWhenOnlyExcludedFolderIsUnreadable() throws Exception {
        Path excluded = Files.createDirectory(source.resolve("System Volume Information"));
        buildIndex();
        Path added = write(source.resolve("added.dat"));
        lock(excluded);

        assertEquals(ReconcileResult.COMPLETE, reconcile());
        assertTrue(hasPath(added));
    }

    @Test
    void shouldIgnoreBrokenLinksWithoutDeletingWhatTheyHeld() throws Exception {
        assumeTrue(posix());
        Path target = Files.createDirectory(temp.resolve("external"));
        write(target.resolve("linked.dat"));
        Path link = Files.createSymbolicLink(source.resolve("link"), target);
        buildIndex();
        assertTrue(hasPath(link.resolve("linked.dat")));
        Files.move(target, temp.resolve("external-offline"));
        Path added = write(source.resolve("z-added.dat"));

        assertEquals(ReconcileResult.COMPLETE, reconcile());
        assertTrue(hasPath(added));
        assertTrue(hasPath(link.resolve("linked.dat")), "a link target may only be offline");
    }

    @Test
    void shouldFailWithoutDeletingWhenSourceIsMissing() throws Exception {
        Path file = write(source.resolve("kept.dat"));
        buildIndex();
        Files.move(source, temp.resolve("offline"));

        assertEquals(ReconcileResult.FAILED, reconcile());
        assertTrue(hasPath(file));
    }

    @Test
    void shouldFailWithoutDeletingWhenSourceLinkTargetIsOffline() throws Exception {
        assumeTrue(posix());
        Path target = Files.createDirectory(temp.resolve("target"));
        source = Files.createSymbolicLink(temp.resolve("linked-source"), target);
        Path file = write(source.resolve("kept.dat"));
        buildIndex();
        Files.move(target, temp.resolve("target-offline"));

        assertEquals(ReconcileResult.FAILED, reconcile());
        assertTrue(hasPath(file));
    }

    @Test
    void shouldNotRescanContinuouslyAfterPartialCatchUp() throws Exception {
        Path folder = Files.createDirectory(source.resolve("locked"));
        buildIndex();
        Path added = write(source.resolve("z-added.dat"));
        lock(folder);
        AtomicInteger rounds = new AtomicInteger();
        try (LiveIndexService live = new LiveIndexService(index, settings,
                Collections.singletonList(source), rounds::incrementAndGet)) {
            live.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (rounds.get() == 0 && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(hasPath(added));
            Thread.sleep(2500);
            assertEquals(1, rounds.get(), "an unreadable folder must not trigger a rescan on every flush");
            assertTrue(live.pendingReconcileRoots().contains(source), "a later retry stays scheduled");

            Files.delete(added);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (hasPath(added) && System.nanoTime() < deadline) Thread.sleep(50);
            assertFalse(hasPath(added), "live events must still be applied while the retry is waiting");
        }
    }

    @Test
    void shouldBackOffRetries() {
        assertEquals(10_000L, LiveIndexService.reconcileRetryDelayMs(false, 1));
        assertEquals(20_000L, LiveIndexService.reconcileRetryDelayMs(false, 2));
        assertEquals(600_000L, LiveIndexService.reconcileRetryDelayMs(false, 100));
        assertEquals(300_000L, LiveIndexService.reconcileRetryDelayMs(true, 1));
        assertEquals(3_600_000L, LiveIndexService.reconcileRetryDelayMs(true, 100));
    }

    private ReconcileResult reconcile() {
        try (NetPollerService service = new NetPollerService(index, settings, Collections.singletonList(source))) {
            return service.reconcile(source);
        }
    }

    private void buildIndex() throws Exception {
        try (LuceneIndexer indexer = new LuceneIndexer(index, settings)) {
            indexer.indexFolder(source);
        }
    }

    private void lock(Path folder) throws Exception {
        assumeTrue(posix());
        locked = folder;
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(folder), "root ignores directory permissions");
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static Path write(Path file) throws Exception {
        return Files.write(file, new byte[] { 1 });
    }

    private boolean hasPath(Path path) throws Exception {
        try (FSDirectory directory = FSDirectory.open(index); DirectoryReader reader = DirectoryReader.open(directory)) {
            return new IndexSearcher(reader).count(new TermQuery(new Term("path", Utils.normalizeForIndex(path)))) != 0;
        }
    }
}
