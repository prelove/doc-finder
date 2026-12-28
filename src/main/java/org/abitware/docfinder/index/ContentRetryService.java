package org.abitware.docfinder.index;

import org.abitware.docfinder.util.IsolatedFileAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 后台重试 {@link ExtractionFailures} 中到期的文件，成功后用带正文的文档替换只有文件名的文档。
 *
 * <p>单线程逐个处理，最多占用一个解析进程；提取在写锁外进行，写入前重新核对代次与
 * 文档存在性，因此过期结果不会覆盖更新，也不会让已删除的文档复活。</p>
 */
public final class ContentRetryService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ContentRetryService.class);
    private static final long TICK_MS = 5_000L;
    /** 来源离线、解析队列繁忙等未真正尝试的情形，过一段时间再看。 */
    private static final long POSTPONE_MS = 5 * 60_000L;
    /** 连续这么多次超时就认为来源整体无响应，暂停一段时间，避免长期占用解析进程。 */
    static final int STALL_LIMIT = 3;
    private static final long STALL_PAUSE_MS = 2 * 60_000L;
    /** 重试时限逐次放宽为基础时限的 2、3、4 倍，但不超过该值（基础时限更大时以其为准）。 */
    private static final int MAX_RETRY_TIMEOUT_SEC = 120;
    private static final int WRITE_BATCH_SIZE = 16;
    private static final long WRITE_BATCH_AGE_MS = 5_000L;

    private final Supplier<Path> indexDirectory;
    private final Supplier<IndexSettings> settingsSource;
    private final Runnable onAfterCommit;
    private final LuceneIndexer.ExtractFn extractor;
    private final LuceneIndexer.TextProbe probe;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "docfinder-content-retry");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;
    private volatile String currentPath;
    private volatile long pausedUntil;
    private int consecutiveTimeouts;

    public ContentRetryService(Supplier<Path> indexDirectory, Supplier<IndexSettings> settingsSource,
                               Runnable onAfterCommit) {
        this(indexDirectory, settingsSource, onAfterCommit, IsolatedFileAccess::extract, IsolatedFileAccess::isTextLike);
    }

    /** 测试接缝：注入可控的提取与类型探测函数。 */
    ContentRetryService(Supplier<Path> indexDirectory, Supplier<IndexSettings> settingsSource,
                        Runnable onAfterCommit, LuceneIndexer.ExtractFn extractor,
                        LuceneIndexer.TextProbe probe) {
        this.indexDirectory = indexDirectory;
        this.settingsSource = settingsSource;
        this.onAfterCommit = onAfterCommit;
        this.extractor = extractor;
        this.probe = probe;
    }

    public void start() {
        worker.execute(() -> {
            try {
                ExtractionFailures.seedFromIndex(indexDirectory.get());
            } catch (IOException | RuntimeException e) {
                log.warn("Could not restore extraction failures from the index: {}", e.toString());
            }
        });
        worker.scheduleWithFixedDelay(this::runDueSafe, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    /** 立即重试指定文件（null 为全部），并重新获得完整的自动重试次数。 */
    public void retryNow(Collection<String> paths) {
        ExtractionFailures.requestRetry(paths);
        pausedUntil = 0L;
        try {
            worker.execute(this::runDueSafe);
        } catch (RejectedExecutionException e) {
            log.debug("Content retry requested after shutdown");
        }
    }

    /** 正在重试的文件；空闲时为 null。 */
    public String currentPath() { return currentPath; }

    private void runDueSafe() {
        try {
            runDue(System.currentTimeMillis());
        } catch (Exception e) {
            // 调度任务抛出异常会终止后续调度；失败项仍在登记表中，下一轮再试。
            if (!closed) log.warn("Content retry round failed", e);
        } finally {
            currentPath = null;
        }
    }

    /** 处理一轮到期项；索引写入繁忙时让路，留待下一轮。 */
    void runDue(long now) throws Exception {
        if (now < pausedUntil) return;
        List<ExtractionFailures.Entry> due = ExtractionFailures.due(now);
        if (due.isEmpty()) return;
        Path indexDir = indexDirectory.get();
        IndexSettings settings = settingsSource.get();
        List<Ready> ready = new ArrayList<>();
        long batchStarted = 0L;
        for (ExtractionFailures.Entry entry : due) {
            if (stopping() || System.currentTimeMillis() < pausedUntil || IndexWriteCoordinator.isBusy()) break;
            // 排队期间可能已被索引轮次更新或清除。
            if (ExtractionFailures.get(entry.path()) != entry) continue;
            currentPath = entry.path();
            LuceneIndexer.PreparedUpsert prepared = attempt(entry, indexDir, settings);
            if (prepared != null) {
                if (ready.isEmpty()) batchStarted = System.nanoTime();
                ready.add(new Ready(entry, prepared));
            }
            if (!ready.isEmpty() && (ready.size() >= WRITE_BATCH_SIZE
                    || System.nanoTime() - batchStarted > TimeUnit.MILLISECONDS.toNanos(WRITE_BATCH_AGE_MS))) {
                write(ready, indexDir, settings);
                ready.clear();
            }
        }
        currentPath = null;
        if (!ready.isEmpty()) write(ready, indexDir, settings);
    }

    private boolean stopping() { return closed || Thread.currentThread().isInterrupted(); }

    private record Ready(ExtractionFailures.Entry entry, LuceneIndexer.PreparedUpsert document) { }

    /** 返回待写入文档；null 表示本次没有可写结果，登记表已相应更新。 */
    private LuceneIndexer.PreparedUpsert attempt(ExtractionFailures.Entry entry, Path indexDir,
                                                 IndexSettings settings) throws IOException {
        Path path = Paths.get(entry.path());
        LuceneIndexer.ContentRetry retry;
        try {
            if (!ExtractionFailures.isIndexed(indexDir, entry.path())) {
                ExtractionFailures.postpone(entry, POSTPONE_MS);
                return null;
            }
            retry = LuceneIndexer.beginContentRetry(path, indexDir, settings, probe);
        } catch (IOException e) {
            // 连属性或文件头都读不到：来源离线或文件暂时不可见，不消耗解析重试次数。
            if (stopping()) return null;
            ExtractionFailures.postpone(entry, POSTPONE_MS);
            noteTimeout(e.getCause() instanceof TimeoutException);
            return null;
        }
        if (retry == null) { // 设置已变，不再解析该文件
            ExtractionFailures.clear(entry);
            return null;
        }
        int used = retry.matches(entry) ? entry.retries() : 0;
        int timeoutSec = Math.max(1, settings.parseTimeoutSec);
        timeoutSec = (int) Math.max(timeoutSec, Math.min(MAX_RETRY_TIMEOUT_SEC, timeoutSec * (used + 2L)));
        try {
            LuceneIndexer.PreparedUpsert prepared = retry.extract(settings,
                    (int) Math.min(Integer.MAX_VALUE, timeoutSec * 1000L), extractor);
            noteTimeout(false);
            if (prepared == null) retry.recordFailure(entry, ExtractionFailures.Reason.PARSE_ERROR);
            return prepared;
        } catch (IOException | RuntimeException e) {
            if (stopping()) return null;
            ExtractionFailures.Reason reason = LuceneIndexer.failureReason(e);
            if (reason == ExtractionFailures.Reason.NOT_ATTEMPTED) {
                ExtractionFailures.postpone(entry, STALL_PAUSE_MS);
                return null;
            }
            retry.recordFailure(entry, reason);
            noteTimeout(reason == ExtractionFailures.Reason.TIMEOUT);
            log.info("Content retry failed for {}: {}", path, e.getMessage());
            return null;
        }
    }

    private void noteTimeout(boolean timedOut) {
        if (!timedOut) {
            consecutiveTimeouts = 0;
        } else if (++consecutiveTimeouts >= STALL_LIMIT) {
            consecutiveTimeouts = 0;
            pausedUntil = System.currentTimeMillis() + STALL_PAUSE_MS;
            log.info("Content retries paused: {} consecutive timeouts", STALL_LIMIT);
        }
    }

    private void write(List<Ready> ready, Path indexDir, IndexSettings settings) throws Exception {
        try {
            writeUnderLock(ready, indexDir, settings);
        } catch (Exception e) {
            // 索引写不进去时推迟，避免每轮都重新解析同一批文件。
            for (Ready item : ready) ExtractionFailures.postpone(item.entry, POSTPONE_MS);
            throw e;
        }
    }

    private void writeUnderLock(List<Ready> ready, Path indexDir, IndexSettings settings) throws Exception {
        List<ExtractionFailures.Entry> written = new ArrayList<>();
        IndexWriteCoordinator.call(() -> {
            if (stopping()) return null;
            // 持有写锁时已提交状态就是最新状态。全量重建的 deleteAll 不登记逐条代次，
            // 所以除代次外还必须确认文档仍在索引中，避免已移除的来源复活。
            List<Ready> valid = new ArrayList<>();
            for (Ready item : ready) {
                if (ExtractionFailures.isIndexed(indexDir, item.entry.path())) valid.add(item);
                else ExtractionFailures.postpone(item.entry, POSTPONE_MS);
            }
            if (valid.isEmpty()) return null;
            try (LuceneIndexer indexer = new LuceneIndexer(indexDir, settings)) {
                for (Ready item : valid) {
                    if (indexer.applyPrepared(item.document)) written.add(item.entry);
                    // 更新的写入已落盘；若它仍缺正文，登记还在，稍后再试。
                    else ExtractionFailures.postpone(item.entry, STALL_PAUSE_MS);
                }
                indexer.commit();
            }
            return null;
        });
        if (written.isEmpty()) return;
        for (ExtractionFailures.Entry entry : written) ExtractionFailures.clear(entry);
        log.info("Recovered content for {} file(s) after extraction retry", written.size());
        if (onAfterCommit != null && !closed) onAfterCommit.run();
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
    }
}
