package org.abitware.docfinder.index;

import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexNotFoundException;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.Bits;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 正文提取失败登记表：记录“只有文件名可搜、正文缺失”的文件及其有界重试状态。
 *
 * <p>同一文件版本（size + mtime 相同）最多自动重试 {@link #MAX_AUTO_RETRIES} 次，
 * 文件内容变化或用户手动重试时重新计数。登记表只在内存中，失败标记同时写入索引
 * 文档的 {@link #FIELD} 字段，重启后由 {@link #seedFromIndex} 恢复。</p>
 */
public final class ExtractionFailures {
    /** 索引字段：正文缺失的原因（{@link Reason#name()}）；正文完整的文档没有该字段。 */
    static final String FIELD = "content_status";
    /** 登记上限；超出后不再登记新路径，索引标记仍在，重启后可继续恢复。 */
    public static final int MAX_ENTRIES = 10_000;
    /** 第 n 次自动重试前的等待时间，数组长度就是自动重试次数上限。 */
    private static final long[] BACKOFF_MS = { 30_000L, 2 * 60_000L, 10 * 60_000L };
    public static final int MAX_AUTO_RETRIES = BACKOFF_MS.length;
    private static final long NEVER = Long.MAX_VALUE;

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();

    public enum Reason {
        /** 在时限内没有解析完。 */
        TIMEOUT,
        /** 解析器读到了文件，但报告失败（损坏、加密等）。 */
        PARSE_ERROR,
        /** 读取文件或解析进程出错。 */
        READ_ERROR,
        /** 没有真正尝试：连续超时触发熔断，或解析队列已满。 */
        NOT_ATTEMPTED
    }

    /** 不可变快照；path 为索引中的规范化路径，failedAt 为 0 表示本次启动后尚未尝试。 */
    public record Entry(String path, long size, long mtime, Reason reason, int retries,
                        long failedAt, long nextRetryAt) {
        /** 自动重试次数已用完，只能等文件变化、后续索引轮次或手动重试。 */
        public boolean exhausted() { return nextRetryAt == NEVER; }
        boolean sameVersion(long otherSize, long otherMtime) { return size == otherSize && mtime == otherMtime; }
    }

    private ExtractionFailures() { }

    /** 所有当前失败项，按路径排序。 */
    public static List<Entry> snapshot() {
        List<Entry> entries = new ArrayList<>(ENTRIES.values());
        entries.sort(Comparator.comparing(Entry::path));
        return entries;
    }

    public static int count() { return ENTRIES.size(); }

    static Entry get(String path) { return ENTRIES.get(path); }

    /** 索引轮次中的一次失败；同一版本保留已用的重试次数。 */
    static void record(String path, long size, long mtime, Reason reason) {
        if (ENTRIES.size() >= MAX_ENTRIES && !ENTRIES.containsKey(path)) return;
        long now = System.currentTimeMillis();
        ENTRIES.compute(path, (key, old) -> {
            boolean same = old != null && old.sameVersion(size, mtime);
            // “未尝试”不能覆盖同一版本已知的真实失败原因和时间。
            if (same && reason == Reason.NOT_ATTEMPTED) return old;
            int retries = same ? old.retries : 0;
            return new Entry(key, size, mtime, reason, retries, now, nextRetry(now, retries));
        });
    }

    /**
     * 后台重试中的一次失败，消耗一次重试机会。只替换重试开始时的那次登记：其间文件已被
     * 删除或重新索引时，过期的失败不得重新出现在列表中。
     */
    static void recordRetry(Entry attempted, long size, long mtime, Reason reason) {
        long now = System.currentTimeMillis();
        int retries = attempted.sameVersion(size, mtime) ? Math.min(MAX_AUTO_RETRIES, attempted.retries + 1) : 0;
        ENTRIES.replace(attempted.path, attempted, new Entry(attempted.path, size, mtime, reason, retries, now,
                nextRetry(now, retries)));
    }

    private static long nextRetry(long now, int retries) {
        return retries >= MAX_AUTO_RETRIES ? NEVER : now + BACKOFF_MS[retries];
    }

    static void clear(String path) { ENTRIES.remove(path); }

    /** 只清除仍是同一次失败的登记，不影响其间新写入的失败。 */
    static void clear(Entry entry) { ENTRIES.remove(entry.path, entry); }

    static void clearAll() { ENTRIES.clear(); }

    /** 推迟但不消耗重试次数：来源离线、解析队列繁忙、文档尚未提交等。 */
    static void postpone(Entry entry, long delayMs) {
        ENTRIES.replace(entry.path, entry, new Entry(entry.path, entry.size, entry.mtime, entry.reason,
                entry.retries, entry.failedAt, System.currentTimeMillis() + delayMs));
    }

    /** 手动重试：重置次数并立即到期；{@code paths} 为 null 表示全部。 */
    static void requestRetry(Collection<String> paths) {
        for (String path : paths == null ? new ArrayList<>(ENTRIES.keySet()) : paths) {
            ENTRIES.computeIfPresent(path, (key, old) ->
                    new Entry(key, old.size, old.mtime, old.reason, 0, old.failedAt, 0L));
        }
    }

    /** 已到期的失败项，最早到期的在前。 */
    static List<Entry> due(long now) {
        List<Entry> due = new ArrayList<>();
        for (Entry entry : ENTRIES.values()) if (entry.nextRetryAt <= now) due.add(entry);
        due.sort(Comparator.comparingLong(Entry::nextRetryAt).thenComparing(Entry::path));
        return due;
    }

    /** 从已提交索引中的失败标记恢复登记，重试次数重新计算。 */
    static void seedFromIndex(Path indexDir) throws IOException {
        if (!Files.isDirectory(indexDir)) return;
        try (FSDirectory directory = FSDirectory.open(indexDir);
             DirectoryReader reader = DirectoryReader.open(directory)) {
            StoredFields stored = reader.storedFields();
            Set<String> fields = Set.of("path", "size", "mtime");
            long now = System.currentTimeMillis();
            for (LeafReaderContext leaf : reader.leaves()) {
                Bits live = leaf.reader().getLiveDocs();
                for (Reason reason : Reason.values()) {
                    PostingsEnum postings = leaf.reader().postings(new Term(FIELD, reason.name()), PostingsEnum.NONE);
                    if (postings == null) continue;
                    int id;
                    while ((id = postings.nextDoc()) != DocIdSetIterator.NO_MORE_DOCS) {
                        if (ENTRIES.size() >= MAX_ENTRIES) return;
                        if (live != null && !live.get(id)) continue;
                        var doc = stored.document(leaf.docBase + id, fields);
                        String path = doc.get("path");
                        ENTRIES.putIfAbsent(path, new Entry(path,
                                doc.getField("size").numericValue().longValue(),
                                doc.getField("mtime").numericValue().longValue(),
                                reason, 0, 0L, nextRetry(now, 0)));
                    }
                }
            }
        } catch (IndexNotFoundException e) {
            // 尚未建立索引，没有可恢复的标记。
        }
    }

    /** 全量重建提交后，丢弃已不在索引中的失败项（例如来源已移除）。 */
    static void retainIndexed(Path indexDir) throws IOException {
        if (ENTRIES.isEmpty()) return;
        try (FSDirectory directory = FSDirectory.open(indexDir);
             DirectoryReader reader = DirectoryReader.open(directory)) {
            for (Entry entry : new ArrayList<>(ENTRIES.values())) {
                if (reader.docFreq(new Term("path", entry.path)) == 0) clear(entry);
            }
        }
    }

    /** 已提交索引中是否存在该路径。 */
    static boolean isIndexed(Path indexDir, String path) throws IOException {
        if (!Files.isDirectory(indexDir)) return false;
        try (FSDirectory directory = FSDirectory.open(indexDir);
             DirectoryReader reader = DirectoryReader.open(directory)) {
            Term term = new Term("path", path);
            for (LeafReaderContext leaf : reader.leaves()) {
                PostingsEnum postings = leaf.reader().postings(term, PostingsEnum.NONE);
                if (postings == null) continue;
                Bits live = leaf.reader().getLiveDocs();
                int id;
                while ((id = postings.nextDoc()) != DocIdSetIterator.NO_MORE_DOCS) {
                    if (live == null || live.get(id)) return true;
                }
            }
            return false;
        } catch (IndexNotFoundException e) {
            return false;
        }
    }
}
