# Redis 故障恢复与两组模型评测

## 2026-12-16 实测

含独立 Redis 5.0.14.1 的 Maven 回归共 165 项，162 通过，0 失败，跳过隔离 MySQL 和两项在线模型测试。之后单独运行 MySQL 8.0.46 与 Redis 联测通过，剩余两项在线测试未完成。Redis 5 仅用于本机隔离验证，未验证 Compose 的 Redis 7 镜像。

- [Redis 测试摘要](redis-tests-20261216.txt)。真实进程写入旧缓存、保存 RDB、停服，断连期间登记待办并关闭缓存组件。重建组件并恢复 Redis 后，先验证旧值确实存在，再验证后台任务换代成功、旧请求晚到回填也不会污染新版本。这里保留 H2 实例，模拟的是缓存组件内存状态丢失，没有重启整个 JVM。
- [MySQL 与 Redis 联测](mysql-redis-20261216.txt)。隔离库含 10 万行。两个商户各 100 次并发请求，分别创建 12 单和 1 单。两个商户的失效任务均已确认，待办归零。

## 订单写入的恢复机制

开启 Redis 时，在下单事务内向 stats_invalidation 登记待办，每个商户仅保留最新票据。订单回滚时待办也会回滚。提交后立即失效，后台每 2 秒最多处理 100 个商户，再次失效后只确认对应票据。允许重复失效，代价是健康时可能多一次缓存回源。数据库持久化只覆盖订单链路。恢复期间其他实例仍可能短暂读取未过期旧值，不保证强一致。

已有 MySQL 库在开启 Redis 前执行 [增量迁移](../src/main/resources/sql/migrate-stats-invalidation.sql)。H2 演示库初始化时会重建，跨进程持久化需使用 MySQL。Redis 关闭时下单不写待办。

## 复测命令

在项目根目录用独立 PowerShell 进程运行。将 RedisExe 参数指向本机可信的 redis-server 程序。当前测试程序在 target 下，Maven clean 后需重新提供。

```powershell
pwsh -NoProfile -File scripts/check-redis.ps1 -RedisExe target/redis-server-5.0.14.1-windows-amd64.exe -Full
pwsh -NoProfile -File scripts/check-redis.ps1 -RedisExe target/redis-server-5.0.14.1-windows-amd64.exe -WithMySql
```

## 在线模型

2026-12-16 已通过 DeepSeek 官方接口完成在线评测，模型为 deepseek-flash，业务数据来自 H2 模拟库。此前 rawchat.cn 的连接故障不影响这次官方接口结果。

| 测试 | 结果 | 记录 |
|---|---|---|
| 订单问数首轮 | 8 道模型业务题通过 7 道，另 2 道本地决策正确 | [首轮明细](deepseek-initial-20261216.txt) |
| 订单问数复测 | 原 8 题的工具、参数及结构化数据均通过，另 2 道本地决策正确 | [复测明细](deepseek-retest-20261216.txt) |
| 月度对比与商品归因 | 20 道对比、20 道归因首次工具与参数正确，40 道均完成，另 10 道本地澄清正确 | [逐题记录](deepseek-sales-20261216.jsonl) |

首轮 B01 将“还没发出去”扩大到待付款和待发货，模型选择了通用 SQL。服务端返回 UNVERIFIED，未发布错误数字。补充发货队列和优惠后应付金额的定义后，相同问题调用 countAndSumOrders，返回 3 笔、877 元。评分标准与样本未修改。该复测用于验证修复，不能当作独立泛化测试。50 道规划题没有重复运行。

40 道实际模型规划题共计 25,586 token，端到端延迟按最近秩法计算 P50 为 818 ms，P95 为 1,731 ms，未计入本地澄清。初次问数和复测分开统计，不能合并成一次 60/60。模型负责选择工具与参数，服务端提供月份范围、执行多步查询、校验和生成结果。

以下命令会消耗模型额度，预检通过才继续。请在本机掩码提示中输入密钥，不要写进脚本或提交到 Git。

```powershell
pwsh -NoProfile -File scripts/check-live.ps1 -DeepSeek
# 仅复测 10 道问数
pwsh -NoProfile -File scripts/check-live.ps1 -DeepSeek -QuestionsOnly
```

其他网关的可选运行方式如下。

```powershell
pwsh -NoProfile -File scripts/check-live.ps1 -UseRawchat
```

上述开关仅用于 OPENAI_BASE_URL 的主机为 rawchat.cn 且 OPENAI_API_KEY 已配置的场景，调用 https://rawchat.cn/v1/chat/completions 。如有项目专用兼容接口，在本机设置 AI_LLM_BASE_URL（例如服务商提供的 HTTPS 地址含 /v1）、AI_LLM_API_KEY、AI_LLM_MODEL_NAME 后运行不带 -UseRawchat 的脚本。

10 题含 8 道业务题和 2 道本地预检题，见 target/surefire-reports。50 题含 40 道对比或归因和 10 道澄清，见 target/sales-live.txt 和 target/sales-live.jsonl。只采信本次执行生成的报告。规划由模型选择工具、服务端校验，最多纠正一次，后续步骤由服务端执行。
