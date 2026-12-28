# Design: fix-full-index-hang

- **执行器**：每次全量索引创建一个缓存线程池，使用名为 `docfinder-index-*` 的守护平台线程，结束时关闭。线程数由既有上限约束：8 个在途任务加 2 个遍历任务，约 10 个，因此虚拟线程在此没有可见收益。
- **卡死位置**：`DocumentsWriterPerThreadPool.marksAsFreeAndUnlock` 在 monitor 内调用 `ConcurrentApproximatePriorityQueue.add`，后者等待 `ReentrantLock`。

## 考虑过的其他做法

- **只把 Lucene 写入转交平台线程**：保留虚拟线程，速度相当；但需要额外的转交、异常与中断处理，遍历和恢复登记中若再遇到同类锁仍要逐处防范。未采用。
- **调大虚拟线程调度并行度**：只能降低概率，而且是 JVM 全局启动参数。未采用。
- **升级到 JDK 24 以上**：JEP 491 消除了 `synchronized` 造成的固定，但会改变用户的运行环境要求。未采用。
