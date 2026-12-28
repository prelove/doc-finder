## RENAMED Requirements

- FROM: `### Requirement: VT-01 全量索引虚拟线程并行`
- TO: `### Requirement: VT-01 全量索引并行`

## MODIFIED Requirements

### Requirement: VT-01 全量索引并行

全量索引（indexFolder/rebuild 路径）SHALL 使用平台线程并行执行文件遍历与内容提取分发，多线程并发写入 IndexWriter；在 Lucene 写入路径仍会于 monitor 内等待锁的 JDK 21 上，全量索引 MUST NOT 在虚拟线程上调用 IndexWriter。索引的最终内容 SHALL 与串行实现等价。

#### Scenario: 索引等价性

- **WHEN** 对同一固定语料分别以串行基线与并行实现各建一份索引
- **THEN** 两份索引的文档总数一致，抽样查询（文件名与内容关键词）的命中集合一致

#### Scenario: 失败语义保持

- **WHEN** 索引过程中单个文件提取超时或失败
- **THEN** 该文件按既有降级逻辑处理（name-only 等），整体索引不中断，超时统计口径与基线一致

#### Scenario: 大量小文件不卡死

- **WHEN** 对大量小文件反复执行全量索引
- **THEN** 每次索引都能完成，不因载体线程被占满而永久停住
