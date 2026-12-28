# startup-catch-up Specification

## ADDED Requirements

### Requirement: SC-01 部分不可读时仍补齐其余变化

本地对账 SHALL 跳过来源内读不到的路径并写入其余变化，且 SHALL NOT 据此删除这些路径及其子项的索引。

#### Scenario: 来源中有无权限文件夹

- **WHEN** 软件关闭期间有文件新增和删除，且来源中有一个无权限的文件夹
- **THEN** 启动后新增文件可搜索、已删除文件被移除，该文件夹内原有的索引保留

#### Scenario: 来源整体不可用

- **WHEN** 来源根目录无法读取
- **THEN** 不删除该来源的任何索引，并在稍后重试

### Requirement: SC-02 重试不得持续重扫

未完成的对账 SHALL 按递增间隔重试，SHALL NOT 在没有新监控事件时连续重扫来源。

#### Scenario: 文件夹持续无权限

- **WHEN** 对账因无权限文件夹而部分完成
- **THEN** 5 分钟内不因此再次扫描，期间的实时变化仍正常写入
