package org.abitware.docfinder.watch;

import org.abitware.docfinder.index.IndexSettings;
import org.abitware.docfinder.index.IndexWriteCoordinator;
import org.abitware.docfinder.index.LuceneIndexer;
import org.abitware.docfinder.util.Utils;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexNotFoundException;
import org.apache.lucene.index.MultiBits;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.Bits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

public class NetPollerService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(NetPollerService.class);
    private static final int MAX_SCAN_THREADS = 4;
    private static final int WRITE_BATCH_SIZE = 16;
    /** 对账可跳过的读取失败上限；超过说明来源整体异常，放弃本轮。 */
    static final int MAX_SKIPPED_PATHS = 1000;
    /** 连续这么多个文件都无法准备时，视为来源或辅助进程整体不可用。 */
    static final int MAX_CONSECUTIVE_PREPARE_FAILURES = 50;
    private final Path indexDir;
    private final IndexSettings settings;
    private final List<Path> roots;
    private final SnapshotStore store;
    private final Runnable onAfterCommit;
    // lifecycle 域的临界区覆盖快照发布（磁盘 I/O）、writer 打开/commit/close
    // 及 done() 回调链路；虚拟线程在这些 monitor 内阻塞会固定载体线程，
    // 故整个状态域统一迁移到可重入锁，不能保留任何旧 monitor 入口。
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final AtomicBoolean pollInFlight = new AtomicBoolean();
    private final AtomicInteger pendingRoots = new AtomicInteger();
    private volatile boolean running;
    private volatile boolean closed;
    private long generation;
    private Round activeRound;
    private ScheduledExecutorService scheduler;
    private ExecutorService onDemand;
    private ThreadPoolExecutor scanPool;

    public NetPollerService(Path indexDir, IndexSettings settings, List<Path> roots) {
        this(indexDir, settings, roots, null);
    }
    public NetPollerService(Path indexDir, IndexSettings settings, List<Path> roots, Runnable onAfterCommit) {
        this(indexDir, settings, roots, onAfterCommit, new SnapshotStore());
    }
    NetPollerService(Path indexDir, IndexSettings settings, List<Path> roots, Runnable onAfterCommit, SnapshotStore store) {
        this.indexDir = indexDir;
        this.settings = settings;
        this.roots = new ArrayList<>(roots);
        this.onAfterCommit = onAfterCommit;
        this.store = store;
        this.onDemand = newOnDemand();
        this.scanPool = newScanPool();
    }

    private static ThreadFactory threads(String name) {
        return runnable -> { Thread thread = new Thread(runnable, name); thread.setDaemon(true); return thread; };
    }
    private static ThreadPoolExecutor newScanPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(MAX_SCAN_THREADS, MAX_SCAN_THREADS, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(64), threads("docfinder-netpoll-scan"));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static ExecutorService newOnDemand() {
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(1), threads("docfinder-netpoll-once"));
    }

    public static class PollStats {
        public boolean accepted = true;
        public boolean successful;
        public boolean cancelled;
        public long failedRoots;
        /** 对账中因读取失败而跳过的路径数；其余变化已写入。 */
        public long skippedPaths;
        public long scannedFiles;
        public long created;
        public long modified;
        public long deleted;
        public long durationMs;
    }
    static class RootStats {
        long scannedFiles, created, modified, deleted;
        boolean complete;
        /** 对账时读不到的路径：不更新，也不推断其自身或子项已删除。 */
        final Set<Path> unreadable = new HashSet<>();
        /** 目标不存在的链接：与全量索引一样跳过，不算失败，但目标可能只是离线，不推断删除。 */
        final Set<Path> brokenLinks = new HashSet<>();
        int consecutivePrepareFailures;
        /** 仅在其余变化全部写入后才赋值，区别于整轮失败。 */
        long skippedPaths;
    }

    public void start(int minutes) {
        stop();
        lifecycleLock.lock();
        try {
            closed = false;
            running = true;
            scanPool = newScanPool();
            onDemand = newOnDemand();
            scheduler = Executors.newSingleThreadScheduledExecutor(threads("docfinder-netpoller"));
            scheduler.scheduleWithFixedDelay(this::pollOnceSafe, 3, Math.max(1, minutes) * 60L, TimeUnit.SECONDS);
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** Reservation happens at the entry point, so queued manual requests cannot impersonate completed polls. */
    public Future<PollStats> pollNowAsync() {
        lifecycleLock.lock();
        try {
            Round round = reserve(roots, false);
            if (round == null) return CompletableFuture.completedFuture(rejected());
            RoundFuture task = new RoundFuture(round);
            round.future = task;
            try { onDemand.execute(task); }
            catch (RejectedExecutionException e) { task.cancel(false); }
            return task;
        } finally {
            lifecycleLock.unlock();
        }
    }
    public void pollNow() { pollBlocking(roots, false); }

    enum ReconcileResult { COMPLETE, PARTIAL, FAILED }

    /** Live reconciliation compares the source with the actual indexed root; PARTIAL means some paths were unreadable. */
    ReconcileResult reconcile(Path root) {
        PollStats stats = pollBlocking(Collections.singletonList(root), true);
        if (stats.successful) return ReconcileResult.COMPLETE;
        return !stats.cancelled && stats.skippedPaths > 0 ? ReconcileResult.PARTIAL : ReconcileResult.FAILED;
    }

    private PollStats pollBlocking(List<Path> selectedRoots, boolean indexedBaseline) {
        Round round;
        lifecycleLock.lock();
        try {
            round = reserve(selectedRoots, indexedBaseline);
        } finally {
            lifecycleLock.unlock();
        }
        if (round == null) return rejected();
        try { return runRound(round); }
        finally { bodyFinished(round); }
    }
    private void pollOnceSafe() {
        if (!running || closed) return;
        try { pollBlocking(roots, false); }
        catch (RuntimeException e) { log.warn("Scheduled poll failed", e); }
    }
    private static PollStats rejected() {
        PollStats stats = new PollStats(); stats.accepted = false; return stats;
    }
    private Round reserve(List<Path> selectedRoots, boolean indexedBaseline) {
        if (closed || activeRound != null) return null;
        Round round = new Round(generation, selectedRoots, indexedBaseline, scanPool);
        activeRound = round;
        pollInFlight.set(true);
        return round;
    }
    private boolean valid(Round round) {
        lifecycleLock.lock();
        try {
            return !closed && !round.cancelled && round.generation == generation && !Thread.currentThread().isInterrupted();
        } finally {
            lifecycleLock.unlock();
        }
    }
    private void requireValid(Round round) throws IOException {
        if (!valid(round)) throw new InterruptedIOException("Poll round cancelled");
    }

    private PollStats runRound(Round round) {
        long start = System.currentTimeMillis();
        PollStats stats = new PollStats();
        List<RootTask> tasks = new ArrayList<>();
        try {
            for (Path root : round.roots) {
                if (!valid(round)) break;
                if (root == null) { stats.failedRoots++; continue; }
                RootTask task = new RootTask(round, root);
                lifecycleLock.lock();
                try {
                    if (!valid(round)) break;
                    pendingRoots.incrementAndGet();
                    round.tasks.add(task);
                    tasks.add(task);
                    try { round.pool.execute(task); }
                    catch (RejectedExecutionException e) { task.cancel(false); }
                } finally {
                    lifecycleLock.unlock();
                }
            }
            for (RootTask task : tasks) {
                try {
                    RootStats result = task.get();
                    stats.scannedFiles += result.scannedFiles;
                    stats.created += result.created;
                    stats.modified += result.modified;
                    stats.deleted += result.deleted;
                    stats.skippedPaths += result.skippedPaths;
                    if (!result.complete) stats.failedRoots++;
                } catch (InterruptedException e) {
                    cancelRound(round);
                    Thread.currentThread().interrupt();
                    break;
                } catch (CancellationException | ExecutionException e) { stats.failedRoots++; }
            }
            stats.cancelled = !valid(round);
            stats.successful = !stats.cancelled && stats.failedRoots == 0 && tasks.size() == round.roots.size();
            if (onAfterCommit != null && valid(round)) onAfterCommit.run();
        } finally { stats.durationMs = System.currentTimeMillis() - start; }
        return stats;
    }

    private RootStats processRoot(Path root, Round round) {
        RootStats stats = new RootStats();
        long scanStartedAt = System.nanoTime();
        try (SnapshotStore.Cursor old = round.indexedBaseline ? indexedSnapshot(root) : store.open(root);
             SnapshotStore.Builder builder = store.newBuilder()) {
            requireValid(round);
            // FOLLOW_LINKS: a symlinked root (e.g. ~/OneDrive on macOS) must be
            // walked, not recorded as a lone file — otherwise the snapshot diff
            // deletes every doc under that root.
            Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE,
                    new SimpleFileVisitor<Path>() {
                private void record(Path path, BasicFileAttributes attrs) throws IOException {
                    requireValid(round);
                    builder.add(Utils.normalizeForIndex(path), new SnapshotStore.Entry(attrs.isDirectory() ? 0 : attrs.size(),
                            attrs.lastModifiedTime().toMillis(), attrs.isDirectory()));
                    if (!attrs.isDirectory()) stats.scannedFiles++;
                }
                @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                    if (!LuceneIndexer.shouldIndexPath(path, indexDir, settings)) return FileVisitResult.SKIP_SUBTREE;
                    record(path, attrs); return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    if (!LuceneIndexer.shouldIndexPath(path, indexDir, settings)) return FileVisitResult.CONTINUE;
                    // FOLLOW_LINKS 下仍得到链接自身的属性，说明目标无法访问。
                    if (path.equals(root) && attrs.isSymbolicLink()) throw new NoSuchFileException(path.toString(), null, "source link target is unavailable");
                    if (round.indexedBaseline && attrs.isSymbolicLink()) stats.brokenLinks.add(Paths.get(Utils.normalizeForIndex(path)));
                    else record(path, attrs);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                    // Following links can hit a link cycle — skip it instead of
                    // failing the whole root scan.
                    if (failure instanceof FileSystemLoopException) return FileVisitResult.CONTINUE;
                    // 遍历器先打开目录再回调 preVisitDirectory，无权限的排除目录
                    // （如 System Volume Information）会直接到这里，仍应按排除处理。
                    if (!path.equals(root) && !LuceneIndexer.shouldIndexPath(path, indexDir, settings)) return FileVisitResult.CONTINUE;
                    IOException cause = failure == null ? new IOException("Cannot read " + path) : failure;
                    if (path.equals(root)) throw cause;
                    skipUnreadable(path, cause, round, stats);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                    if (failure != null) {
                        if (path.equals(root)) throw failure;
                        skipUnreadable(path, failure, round, stats);
                    }
                    requireValid(round); return FileVisitResult.CONTINUE;
                }
            });
            try (SnapshotStore.Staged snapshot = builder.finish()) {
                try (SnapshotStore.Cursor current = snapshot.cursor()) { mergeAndApply(old, current, round, stats, scanStartedAt); }
                old.close();
                if (!stats.unreadable.isEmpty()) {
                    // 不发布不完整的快照；对账基线来自索引，下次仍会比较这些路径。
                    stats.skippedPaths = stats.unreadable.size();
                    log.warn("Reconciled {} except {} unreadable path(s), e.g. {}", root, stats.unreadable.size(),
                            stats.unreadable.iterator().next());
                    return stats;
                }
                // stop/cancel and publication share this lock; no skipped apply can publish a baseline.
                // 快照 publish 是原子移动文件的磁盘 I/O，不能移到锁外，也正是
                // 本域必须换 ReentrantLock 而非保留 monitor 的原因。
                lifecycleLock.lock();
                try {
                    requireValid(round);
                    snapshot.publish(root);
                    stats.complete = true;
                } finally {
                    lifecycleLock.unlock();
                }
            }
        } catch (Exception e) {
            log.warn("Poll root {} incomplete; previous baseline retained: {}", root, e.toString());
        }
        return stats;
    }

    /** 网络轮询保持严格语义：任何读取失败都使整轮失败并保留旧基线。 */
    private void skipUnreadable(Path path, IOException failure, Round round, RootStats stats) throws IOException {
        if (!round.indexedBaseline || failure instanceof InterruptedIOException) throw failure;
        requireValid(round);
        if (stats.unreadable.size() >= MAX_SKIPPED_PATHS) {
            throw new IOException("Too many unreadable paths, last: " + path, failure);
        }
        stats.unreadable.add(Paths.get(Utils.normalizeForIndex(path)));
        log.debug("Reconcile skipped unreadable path {}: {}", path, failure.toString());
    }

    private static boolean underUnreadable(Path path, RootStats stats) {
        if (stats.unreadable.isEmpty() && stats.brokenLinks.isEmpty()) return false;
        for (Path current = path; current != null; current = current.getParent()) {
            if (stats.unreadable.contains(current) || stats.brokenLinks.contains(current)) return true;
        }
        return false;
    }

    /** 返回 null 表示该文件暂时无法准备，已登记跳过。 */
    private Change prepareChange(Path path, int kind, Round round, RootStats stats, long scanStartedAt) throws IOException {
        try {
            Change change = new Change(path, LuceneIndexer.prepareUpsert(path, indexDir, settings), kind, scanStartedAt);
            stats.consecutivePrepareFailures = 0;
            return change;
        } catch (IOException e) {
            if (++stats.consecutivePrepareFailures >= MAX_CONSECUTIVE_PREPARE_FAILURES) throw e;
            skipUnreadable(path, e, round, stats);
            return null;
        }
    }

    private SnapshotStore.Cursor indexedSnapshot(Path root) throws IOException {
        try (SnapshotStore.Builder builder = store.newBuilder()) {
            try (FSDirectory directory = FSDirectory.open(indexDir); DirectoryReader reader = DirectoryReader.open(directory)) {
                Bits live = MultiBits.getLiveDocs(reader);
                StoredFields storedFields = reader.storedFields();
                Set<String> fields = new HashSet<>(Arrays.asList("path", "size", "mtime", "kind"));
                for (int id = 0; id < reader.maxDoc(); id++) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Reconcile cancelled");
                    if (live != null && !live.get(id)) continue;
                    Document doc = storedFields.document(id, fields);
                    String path = doc.get("path");
                    if (path == null || !Paths.get(path).toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) continue;
                    long size = doc.getField("size") == null ? 0 : doc.getField("size").numericValue().longValue();
                    long mtime = doc.getField("mtime") == null ? 0 : doc.getField("mtime").numericValue().longValue();
                    builder.add(path, new SnapshotStore.Entry(size, mtime, "folder".equals(doc.get("kind"))));
                }
            } catch (IndexNotFoundException e) { /* A new index has no prior documents. */ }
            SnapshotStore.Staged snapshot = builder.finish();
            return snapshot.ownedCursor();
        }
    }

    private void mergeAndApply(SnapshotStore.Cursor old, SnapshotStore.Cursor current, Round round, RootStats stats,
                               long scanStartedAt) throws Exception {
        SnapshotStore.Record before = old.next(), after = current.next();
        List<Change> changes = new ArrayList<>(WRITE_BATCH_SIZE);
        while (before != null || after != null) {
            requireValid(round);
            int order = before == null ? 1 : after == null ? -1 : before.path.compareTo(after.path);
            if (order < 0) {
                Path path = Paths.get(before.path);
                if (!underUnreadable(path, stats)) changes.add(new Change(path, null, -1, scanStartedAt));
                before = old.next();
            } else if (order > 0) {
                Path path = Paths.get(after.path);
                Change change = prepareChange(path, 1, round, stats, scanStartedAt);
                // 基线就是索引本身时，不入索引的类型（.exe/.dll）没有可删除的文档。
                if (change != null && (change.prepared != null || !round.indexedBaseline)) changes.add(change);
                after = current.next();
            } else {
                Path path = Paths.get(after.path);
                SnapshotStore.Entry a = before.entry, b = after.entry;
                if (a.size != b.size || a.mtime != b.mtime || a.directory != b.directory
                        || !b.directory && LuceneIndexer.contentRetryDue(path, b.size, b.mtime)) {
                    Change change = prepareChange(path, 0, round, stats, scanStartedAt);
                    if (change != null) changes.add(change);
                }
                before = old.next(); after = current.next();
            }
            if (changes.size() == WRITE_BATCH_SIZE) { apply(changes, round, stats); changes.clear(); }
        }
        if (!changes.isEmpty()) apply(changes, round, stats);
        requireValid(round);
    }

    private void apply(List<Change> changes, Round round, RootStats stats) throws Exception {
        IndexWriteCoordinator.call(() -> {
            // 锁序 WRITE_LOCK → lifecycleLock：本锁只在 coordinator 内获取，
            // 持锁完成 writer 打开、批量写入与 commit/close 的磁盘 I/O。
            lifecycleLock.lock();
            try {
                requireValid(round);
                try (LuceneIndexer indexer = new LuceneIndexer(indexDir, settings)) {
                    for (Change change : changes) {
                        requireValid(round);
                        // A scan can wait behind a newer watch/manual upsert. Its old
                        // absence is no longer evidence for deleting that document.
                        // Abort publication as well: the next scan must compare the
                        // retained baseline, rather than certify the missing entry.
                        if (change.prepared == null && LuceneIndexer.hasNewerUpsert(
                                Utils.normalizeForIndex(change.path), change.scanStartedAt)) {
                            throw new IOException("Concurrent update superseded scanned deletion: " + change.path);
                        }
                        boolean applied = change.prepared == null ? indexer.tryDeletePath(change.path) : indexer.applyPrepared(change.prepared);
                        if (!applied) throw new IOException("Concurrent update superseded prepared change: " + change.path);
                    }
                    indexer.commit();
                }
                for (Change change : changes) {
                    if (change.kind < 0) stats.deleted++;
                    else if (change.kind > 0) stats.created++;
                    else stats.modified++;
                }
            } finally {
                lifecycleLock.unlock();
            }
            return null;
        });
    }
    private static final class Change {
        final Path path;
        final LuceneIndexer.PreparedUpsert prepared;
        final int kind;
        final long scanStartedAt;
        Change(Path path, LuceneIndexer.PreparedUpsert prepared, int kind, long scanStartedAt) {
            this.path = path; this.prepared = prepared; this.kind = kind; this.scanStartedAt = scanStartedAt;
        }
    }

    /** Compatibility helper for existing map-based callers; production always uses the streaming merge. */
    void applySnapshotDiff(LuceneIndexer indexer, Map<String, SnapshotStore.Entry> old, Map<String, SnapshotStore.Entry> current,
                           boolean completeScan, RootStats stats) {
        for (Map.Entry<String, SnapshotStore.Entry> entry : old.entrySet()) {
            SnapshotStore.Entry next = current.get(entry.getKey());
            try {
                Path path = Paths.get(entry.getKey());
                if (next == null && completeScan) { if (indexer.tryDeletePath(path)) stats.deleted++; }
                else if (next != null && (entry.getValue().size != next.size || entry.getValue().mtime != next.mtime)) {
                    if (indexer.applyPrepared(LuceneIndexer.prepareUpsert(path, indexDir, settings))) stats.modified++;
                }
            } catch (IOException e) { throw new IllegalStateException(e); }
        }
        for (String path : current.keySet()) if (!old.containsKey(path)) {
            try { if (indexer.applyPrepared(LuceneIndexer.prepareUpsert(Paths.get(path), indexDir, settings))) stats.created++; }
            catch (IOException e) { throw new IllegalStateException(e); }
        }
    }

    private final class Round {
        final long generation;
        final List<Path> roots;
        final boolean indexedBaseline;
        final ThreadPoolExecutor pool;
        final List<RootTask> tasks = new ArrayList<>();
        volatile boolean cancelled;
        boolean bodyDone;
        RoundFuture future;
        Round(long generation, List<Path> roots, boolean indexedBaseline, ThreadPoolExecutor pool) {
            this.generation = generation; this.roots = new ArrayList<>(roots); this.indexedBaseline = indexedBaseline; this.pool = pool;
        }
    }
    private final class RoundFuture extends FutureTask<PollStats> {
        final Round round;
        private boolean started;
        // done() 回调会经 bodyFinished 进入 lifecycleLock（可能等 I/O），
        // started 记账不能留在 this monitor 里，否则 monitor 会包住锁等待。
        private final ReentrantLock taskLock = new ReentrantLock();
        RoundFuture(Round round) {
            super(() -> { try { return runRound(round); } finally { bodyFinished(round); } });
            this.round = round;
        }
        @Override public void run() {
            taskLock.lock();
            try {
                if (isCancelled()) return;
                started = true;
            } finally {
                taskLock.unlock();
            }
            try { super.run(); } finally { bodyFinished(round); }
        }
        @Override protected void done() {
            taskLock.lock();
            try {
                if (!started) bodyFinished(round);
            } finally {
                taskLock.unlock();
            }
        }
        @Override public boolean cancel(boolean interrupt) {
            // Publish this Future's cancellation first. Cancelling its child
            // tasks can let runRound finish immediately; doing that first
            // raced a real cancellation into a false "already completed".
            boolean cancelled = super.cancel(interrupt);
            if (cancelled) cancelRound(round);
            return cancelled;
        }
    }
    private final class RootTask extends FutureTask<RootStats> {
        final Round round;
        private boolean started;
        private final AtomicBoolean counted;
        // done()→finished() 会取 lifecycleLock，started 用可重入锁保护以免
        // monitor 包住锁等待；counted 的 CAS 让取消与执行完成只结算一次。
        private final ReentrantLock taskLock = new ReentrantLock();
        RootTask(Round round, Path root) {
            this(round, root, new AtomicBoolean());
        }
        private RootTask(Round round, Path root, AtomicBoolean counted) {
            super(() -> {
                try { return processRoot(root, round); }
                // FutureTask 先 set 结果再唤醒 get 等待者；记账必须在 callable
                // 退出前完成，不能依赖 set 之后的 done()/run() finally。
                finally { rootFinished(round, counted); }
            });
            this.round = round;
            this.counted = counted;
        }
        @Override public void run() {
            taskLock.lock();
            try {
                if (isCancelled()) return;
                started = true;
            } finally {
                taskLock.unlock();
            }
            // started=true 后、callable 入场前仍可能被取消；此时 callable
            // finally 不会执行，必须由 run finally 补账，CAS 会过滤正常路径的重复调用。
            try { super.run(); } finally { finished(); }
        }
        @Override protected void done() {
            taskLock.lock();
            try {
                if (!started) finished();
            } finally {
                taskLock.unlock();
            }
        }
        private void finished() {
            rootFinished(round, counted);
        }
    }
    private void rootFinished(Round round, AtomicBoolean counted) {
        if (!counted.compareAndSet(false, true)) return;
        lifecycleLock.lock();
        try {
            pendingRoots.decrementAndGet(); releaseIfDrained(round);
        } finally {
            lifecycleLock.unlock();
        }
    }
    private void bodyFinished(Round round) {
        lifecycleLock.lock();
        try {
            round.bodyDone = true; releaseIfDrained(round);
        } finally {
            lifecycleLock.unlock();
        }
    }
    private void releaseIfDrained(Round round) {
        if (activeRound == round && round.bodyDone && pendingRoots.get() == 0) {
            activeRound = null; pollInFlight.set(false);
        }
    }
    private void cancelRound(Round round) {
        List<RootTask> tasks;
        lifecycleLock.lock();
        try {
            round.cancelled = true; tasks = new ArrayList<>(round.tasks);
        } finally {
            lifecycleLock.unlock();
        }
        for (RootTask task : tasks) task.cancel(true);
    }
    public void stop() {
        Round round;
        ExecutorService scheduled, manual, scans;
        lifecycleLock.lock();
        try {
            running = false; closed = true; generation++;
            round = activeRound;
            if (round != null) round.cancelled = true;
            scheduled = scheduler; manual = onDemand; scans = scanPool;
            scheduler = null; onDemand = null; scanPool = null;
        } finally {
            lifecycleLock.unlock();
        }
        if (round != null) {
            cancelRound(round);
            if (round.future != null) round.future.cancel(true);
        }
        if (scheduled != null) scheduled.shutdownNow();
        if (manual != null) manual.shutdownNow();
        if (scans != null) scans.shutdownNow();
    }
    @Override public void close() { stop(); }
}

