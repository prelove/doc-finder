# extraction-retry Specification

## ADDED Requirements

### Requirement: ER-01 有界自动重试

正文提取失败的文件 SHALL 在后台自动重试，同一文件版本的自动重试 SHALL NOT 超过 3 次；文件变化或用户手动重试时 SHALL 重新计数。来源离线等未真正解析的情形 SHALL NOT 消耗次数。

#### Scenario: 重试成功

- **WHEN** 文件首次提取超时，之后的重试成功
- **THEN** 其正文可被搜索，且索引中该路径仍只有一个文档

#### Scenario: 次数用完

- **WHEN** 同一版本的 3 次自动重试均失败
- **THEN** 后台重试服务不再自动解析该文件，文件仍可按名称搜索，并显示为已放弃

### Requirement: ER-02 过期结果不得写入

重试结果 SHALL NOT 覆盖其间写入的更新内容，也 SHALL NOT 使已删除或已随全量重建移除的文档重新出现。

#### Scenario: 重试期间文件被删除

- **WHEN** 重试提取尚未完成时该路径已从索引删除
- **THEN** 重试结果被丢弃

### Requirement: ER-03 失败可见

桌面端 SHALL 显示正文缺失的文件数量，并 SHALL 列出每个文件的路径、原因与重试状态；该列表 SHALL 在应用重启后保留。

#### Scenario: 重启后查看

- **WHEN** 存在提取失败的文件且应用重启
- **THEN** 列表仍包含这些文件及其失败原因
