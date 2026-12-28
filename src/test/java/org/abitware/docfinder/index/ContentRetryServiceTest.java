package org.abitware.docfinder.index;

import org.abitware.docfinder.util.IsolatedFileAccess;
import org.abitware.docfinder.util.Utils;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.abitware.docfinder.index.ExtractionFailures.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class ContentRetryServiceTest {
    @TempDir Path temporary;
    private String originalDirectory;
    private Path source;
    private Path index;
    private final IndexSettings settings = new IndexSettings();
    private final AtomicInteger commits = new AtomicInteger();

    @BeforeEach
    void isolate() throws IOException {
        originalDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", temporary.toString());
        LuceneIndexer.resetExtractionStateForTests();
        source = Files.createDirectory(temporary.resolve("source"));
        index = temporary.resolve("index");
    }

    @AfterEach
    void restore() {
        try {
            Tombstones.close();
            LuceneIndexer.resetExtractionStateForTests();
        } finally {
            System.setProperty("user.dir", originalDirectory);
        }
    }

    private static IOException timeout() {
        return new IOException("Source I/O deadline exceeded", new TimeoutException());
    }

    private static IsolatedFileAccess.Extraction text(String text) {
        return IsolatedFileAccess.Extraction.of(text, "text/plain", false, true);
    }

    private static final LuceneIndexer.ExtractFn TIMES_OUT = (path, maxChars, timeoutMs) -> { throw timeout(); };

    private Path file(String name) throws IOException {
        return Files.writeString(source.resolve(name), "on disk");
    }

    private void indexSource(LuceneIndexer.ExtractFn extractor, boolean full) throws IOException {
        LuceneIndexer.BatchOptions options = new LuceneIndexer.BatchOptions();
        options.scheduling = LuceneIndexer.Scheduling.SERIAL;
        options.extractor = extractor;
        try (LuceneIndexer indexer = new LuceneIndexer(index, settings, options)) {
            indexer.indexFolders(List.of(source), full);
        }
    }

    private ContentRetryService service(LuceneIndexer.ExtractFn extractor) {
        return new ContentRetryService(() -> index, () -> settings, commits::incrementAndGet, extractor,
                IsolatedFileAccess::isTextLike);
    }

    /** 足够晚的时刻：除已用完次数的项外全部到期。 */
    private static long later() { return System.currentTimeMillis() + 3_600_000L; }

    private int hits(String field, String term) throws IOException {
        try (FSDirectory directory = FSDirectory.open(index); DirectoryReader reader = DirectoryReader.open(directory)) {
            return new IndexSearcher(reader).count(new TermQuery(new Term(field, term)));
        }
    }

    private static ExtractionFailures.Entry entry(Path path) {
        return ExtractionFailures.get(Utils.normalizeForIndex(path));
    }

    @Test
    void shouldMakeContentSearchableWhenRetrySucceeds() throws Exception {
        Path slow = file("slow.txt");
        indexSource(TIMES_OUT, false);
        assertEquals(TIMEOUT, entry(slow).reason());
        assertEquals(1, hits("name", "slow.txt"));
        assertEquals(0, hits("content", "recovered"));
        assertEquals(1, hits(ExtractionFailures.FIELD, "TIMEOUT"));

        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> text("recovered body"))) {
            retry.runDue(System.currentTimeMillis());
            assertEquals(0, hits("content", "recovered"), "must wait for the backoff");
            retry.runDue(later());
        }
        assertEquals(1, hits("content", "recovered"));
        assertEquals(1, hits("name", "slow.txt"), "the name-only document must be replaced, not duplicated");
        assertEquals(0, hits(ExtractionFailures.FIELD, "TIMEOUT"));
        assertNull(entry(slow));
        assertEquals(1, commits.get());
    }

    @Test
    void shouldStopAfterBoundedRetriesWithGrowingTimeout() throws Exception {
        Path slow = file("slow.txt");
        settings.parseTimeoutSec = 15;
        indexSource(TIMES_OUT, false);
        List<Integer> timeouts = new ArrayList<>();
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            timeouts.add(timeoutMs);
            throw timeout();
        })) {
            for (int i = 0; i < 6; i++) {
                retry.runDue(later());
                if (i == 2) retry.runDue(later()); // 第 3 次超时后处于暂停期
            }
            assertEquals(List.of(30_000, 45_000, 60_000), timeouts);
            assertTrue(entry(slow).exhausted());
            // 暂停结束后也不会再试。
            assertTrue(ExtractionFailures.due(Long.MAX_VALUE - 1).isEmpty());

            // 手动重试重新获得次数。
            ExtractionFailures.requestRetry(List.of(entry(slow).path()));
            assertEquals(1, ExtractionFailures.due(System.currentTimeMillis()).size());
        }
        assertEquals(0, commits.get());
        assertEquals(1, hits("name", "slow.txt"));
    }

    @Test
    void shouldGiveChangedFileAFreshRetryBudget() throws Exception {
        String key = Utils.normalizeForIndex(file("a.txt"));
        ExtractionFailures.record(key, 1, 1, TIMEOUT);
        for (int i = 0; i < ExtractionFailures.MAX_AUTO_RETRIES; i++) {
            ExtractionFailures.recordRetry(ExtractionFailures.get(key), 1, 1, TIMEOUT);
        }
        assertTrue(ExtractionFailures.get(key).exhausted());
        ExtractionFailures.record(key, 1, 1, TIMEOUT);
        assertTrue(ExtractionFailures.get(key).exhausted(), "same version keeps its spent budget");
        ExtractionFailures.record(key, 2, 1, TIMEOUT);
        assertEquals(0, ExtractionFailures.get(key).retries());
        assertFalse(ExtractionFailures.get(key).exhausted());
    }

    @Test
    void shouldPauseWhenTheWholeSourceTimesOut() throws Exception {
        for (int i = 0; i < 6; i++) file("f" + i + ".txt");
        indexSource(TIMES_OUT, false);
        AtomicInteger calls = new AtomicInteger();
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            calls.incrementAndGet();
            throw timeout();
        })) {
            retry.runDue(later());
        }
        assertEquals(ContentRetryService.STALL_LIMIT, calls.get());
    }

    @Test
    void shouldRetryFilesTheOpenBreakerNeverAttempted() throws Exception {
        for (int i = 0; i < 15; i++) file(String.format("f%02d.txt", i));
        AtomicInteger attempted = new AtomicInteger();
        indexSource((path, maxChars, timeoutMs) -> {
            attempted.incrementAndGet();
            throw timeout();
        }, false);
        assertEquals(12, attempted.get());
        assertEquals(15, ExtractionFailures.count());
        assertEquals(3, ExtractionFailures.snapshot().stream().filter(e -> e.reason() == NOT_ATTEMPTED).count());
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> text("recovered"))) {
            retry.runDue(later());
        }
        assertEquals(15, hits("content", "recovered"));
        assertEquals(0, ExtractionFailures.count());
    }

    @Test
    void shouldNotResurrectFileDeletedDuringRetry() throws Exception {
        Path slow = file("slow.txt");
        indexSource(TIMES_OUT, false);
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            try (LuceneIndexer indexer = new LuceneIndexer(index, settings)) {
                assertTrue(indexer.tryDeletePath(slow));
            }
            return text("stale");
        })) {
            retry.runDue(later());
        }
        assertEquals(0, hits("name", "slow.txt"));
        assertNull(entry(slow));
    }

    @Test
    void shouldNotRelistFileDeletedOrReindexedWhileRetryFails() throws Exception {
        Path deleted = file("a-deleted.txt");
        Path fixed = file("b-fixed.txt");
        indexSource(TIMES_OUT, false);
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            try (LuceneIndexer indexer = new LuceneIndexer(index, settings)) {
                if (path.equals(deleted)) assertTrue(indexer.tryDeletePath(path));
                else ExtractionFailures.clear(Utils.normalizeForIndex(path)); // 索引轮次提取成功
            }
            throw timeout();
        })) {
            retry.runDue(later());
        }
        assertNull(entry(deleted));
        assertNull(entry(fixed));
    }

    @Test
    void shouldKeepFailureWhenTypeProbeFails() throws Exception {
        Path unknown = file("notes.unknownext"); // 未知扩展名依赖文件头探测
        indexSource(TIMES_OUT, false);
        assertEquals(TIMEOUT, entry(unknown).reason());
        try (ContentRetryService retry = new ContentRetryService(() -> index, () -> settings, commits::incrementAndGet,
                (path, maxChars, timeoutMs) -> fail("must not parse"),
                (path, timeoutMs) -> { throw timeout(); })) {
            retry.runDue(later());
        }
        assertEquals(0, entry(unknown).retries());
        assertTrue(ExtractionFailures.due(System.currentTimeMillis()).isEmpty());
    }

    @Test
    void shouldNotResurrectFileDroppedByFullRebuildDuringRetry() throws Exception {
        Path slow = file("slow.txt");
        indexSource(TIMES_OUT, false);
        Path other = Files.createDirectory(temporary.resolve("other"));
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            try (LuceneIndexer indexer = new LuceneIndexer(index, settings)) {
                indexer.indexFolders(List.of(other), true);
            }
            return text("stale");
        })) {
            retry.runDue(later());
        }
        assertEquals(0, hits("name", "slow.txt"));
        assertNull(entry(slow), "a rebuild drops failures of files that left the index");
    }

    @Test
    void shouldNotOverwriteNewerContentWithStaleRetry() throws Exception {
        file("slow.txt");
        indexSource(TIMES_OUT, false);
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            LuceneIndexer.resetExtractionStateForTests();
            indexSource((p, max, ms) -> text("newer"), false);
            return text("stale");
        })) {
            retry.runDue(later());
        }
        assertEquals(1, hits("content", "newer"));
        assertEquals(0, hits("content", "stale"));
        assertEquals(0, commits.get());
    }

    @Test
    void shouldKeepBudgetWhenSourceIsMissingOrExtractorIsBusy() throws Exception {
        Path gone = file("gone.txt");
        Path busy = file("busy.txt");
        indexSource(TIMES_OUT, false);
        Files.delete(gone);
        AtomicInteger calls = new AtomicInteger();
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            calls.incrementAndGet();
            throw new IOException("queue full", new RejectedExecutionException());
        })) {
            retry.runDue(later());
        }
        assertEquals(1, calls.get(), "a missing file must not reach the parser");
        for (Path path : List.of(gone, busy)) {
            assertEquals(0, entry(path).retries());
            assertEquals(TIMEOUT, entry(path).reason());
            assertTrue(ExtractionFailures.due(System.currentTimeMillis()).isEmpty());
        }
    }

    @Test
    void shouldPostponeInsteadOfReparsingWhenIndexCannotBeWritten() throws Exception {
        Path slow = file("slow.txt");
        indexSource(TIMES_OUT, false);
        AtomicInteger calls = new AtomicInteger();
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> {
            calls.incrementAndGet();
            return text("recovered");
        }); LuceneIndexer blocker = new LuceneIndexer(index, settings)) {
            ExtractionFailures.requestRetry(null);
            assertThrows(IOException.class, () -> retry.runDue(System.currentTimeMillis()));
            retry.runDue(System.currentTimeMillis());
        }
        assertEquals(1, calls.get());
        assertNotNull(entry(slow));
    }

    @Test
    void shouldRestoreFailuresFromIndexAfterRestart() throws Exception {
        Path slow = file("slow.txt");
        Path broken = file("broken.txt");
        file("fine.txt");
        indexSource((path, maxChars, timeoutMs) -> {
            if (path.equals(slow)) throw timeout();
            if (path.equals(broken)) return IsolatedFileAccess.Extraction.of("partial", "text/plain", false, false);
            return text("fine");
        }, false);
        LuceneIndexer.resetExtractionStateForTests(); // 模拟重启：内存登记丢失

        ExtractionFailures.seedFromIndex(index);

        assertEquals(2, ExtractionFailures.count());
        assertEquals(TIMEOUT, entry(slow).reason());
        assertEquals(PARSE_ERROR, entry(broken).reason());
        assertEquals(1, hits("content", "partial"), "partial text stays searchable");
        long mtime = Files.getLastModifiedTime(slow).toMillis();
        assertTrue(entry(slow).sameVersion(Files.size(slow), mtime));
        assertFalse(LuceneIndexer.contentRetryDue(slow, Files.size(slow), mtime),
                "startup reconciliation must leave restored failures to the retry service");

        ExtractionFailures.clearAll();
        ExtractionFailures.seedFromIndex(temporary.resolve("no-such-index"));
        assertEquals(0, ExtractionFailures.count());
    }

    @Test
    void shouldForgetFileThatIsNoLongerParsed() throws Exception {
        Path slow = file("slow.txt");
        indexSource(TIMES_OUT, false);
        settings.includeExt = List.of();
        settings.parseTextLike = false;
        try (ContentRetryService retry = service((path, maxChars, timeoutMs) -> fail("must not parse"))) {
            retry.runDue(later());
        }
        assertNull(entry(slow));
    }

    @Test
    void shouldRetryInBackgroundOnRequest() throws Exception {
        file("slow.txt");
        indexSource(TIMES_OUT, false);
        // 真实解析进程，验证默认提取路径。
        try (ContentRetryService retry = new ContentRetryService(() -> index, () -> settings, commits::incrementAndGet)) {
            retry.start();
            retry.retryNow(null);
            long end = System.nanoTime() + 30_000_000_000L;
            while (commits.get() == 0 && System.nanoTime() < end) Thread.sleep(50);
        }
        assertEquals(1, hits("content", "disk"));
        assertEquals(0, ExtractionFailures.count());
    }
}
