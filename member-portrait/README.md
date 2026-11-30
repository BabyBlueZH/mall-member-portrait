# mall 会员行为画像

基于 [macrozheng/mall](https://github.com/macrozheng/mall/tree/dcaa93b3150352e5044708d7211b5bed0af4509f) 的固定提交 `dcaa93b3150352e5044708d7211b5bed0af4509f` 二次开发，沿用 [Apache 2.0 许可证](../LICENSE)。画像服务可独立运行，提供最近 30 天的浏览和支付统计、品类分布、可回溯事件证据与摘要。

![会员行为画像工作台](docs/portrait-desktop.png)

## 本地运行

在仓库根目录使用 Java 21 和 Maven。首次构建需要下载依赖，运行时由文件型 H2 保存数据。无需启动 mall 或配置模型即可打开网页体验。

```powershell
mvn -f member-portrait/pom.xml clean package
java -jar member-portrait/target/member-portrait-1.0.0.jar
```

打开 <http://127.0.0.1:8093>，导入演示数据或上传自定义 JSON 文件，选择一个会员分析，或展开「批量分析会员」填写多个会员 ID。任务完成后即可查看画像。默认 H2 文件位于启动目录下的 `data`。同一 H2 文件由单实例使用。

| 操作 | API |
| --- | --- |
| 写入演示事件 | `POST /api/portrait/demo` |
| 导入身份映射和事件 | `POST /api/portrait/import` |
| 查看可选会员 | `GET /api/portrait/members` |
| 提交单会员刷新 | `POST /api/portrait/jobs`，请求体为 `{"memberId":"member-1"}` |
| 批量提交 | `POST /api/portrait/jobs/batch`，请求体为 `{"memberIds":["member-1","member-2"]}` |
| 轮询进度 | `GET /api/portrait/jobs/{id}`，读取 `status` 和 `progress` |
| 读取最新快照 | `GET /api/portrait/members/{memberId}` |
| 追溯同一业务键的来源回执 | `GET /api/portrait/members/{memberId}/receipts?type=PAY&businessKey=...` |

提交返回 HTTP 202 和任务 ID，批量请求为每个会员返回一个任务。客户端轮询到 `SUCCEEDED` 后读取快照。若返回 `FAILED`，查看任务的 `error`。任务以提交时的事件序列上界计算，处理中的新事件由后续刷新纳入。同一会员按任务顺序处理，分段扫描保存游标与进度，服务重启可继续未完成任务。

同一浏览器标签页刷新后会继续查看原任务。等待较久或轮询网络失败时，可点击「继续查看任务进度」。画像表展示最近 100 条计入统计的事件，带业务键的事件可展开来源回执，区分计入与跨源重复。回执反映当前已导入的数据，每个业务键至多显示最早 100 条。

## 导入格式和去重

请求体必须含 `members` 和 `events` 两个数组，每个最多 1000 项。`occurredAt` 使用 ISO 8601 时间戳，验证近期画像时请替换为最近 30 天内的时间。

```json
{
  "members": [
    {"source":"shop","externalId":"42","memberId":"member-1"},
    {"source":"payment","externalId":"buyer-42","memberId":"member-1"}
  ],
  "events": [
    {"source":"shop","eventId":"browse-1","externalId":"42","type":"VIEW","product":"咖啡豆","category":"食品","occurredAt":"2026-11-30T09:00:00Z"},
    {"source":"payment","eventId":"pay-1","externalId":"buyer-42","type":"PAY","product":"咖啡豆","category":"食品","occurredAt":"2026-11-30T10:00:00Z","businessKey":"mall:order:A123"}
  ]
}
```

`source + externalId` 映射至统一的 `memberId`。相同 `source + eventId` 与相同载荷重放计入 `duplicates`。跨源去重使用 `type + businessKey`，同一会员的同一业务事实只参与一次统计，保留后续来源记录用于追溯。同键归属其他会员、来源身份改绑或既有事件载荷冲突会拒绝整批。旧记录缺少业务键时，先用原身份和原事件载荷回放补键，再导入其他来源的同键事件。历史同键冲突需先核对归属。

## 接入真实 mall

`scripts/sync_mall.py` 使用当前登录会员的 token，从 mall 的会员信息、MongoDB 浏览记录和 MySQL 订单 API 读取数据。同步脚本逐页导入，将两个来源映射至 `mall-<会员 ID>`。订单以 `paymentTime` 判断是否已付，一张已付订单计一个支付事件，订单号组成 `mall:order:<订单号>`。浏览来源缺少历史品类时保留占位标签，多品类订单单独归类。

在本地设置 `MALL_MEMBER_TOKEN` 为 mall 登录接口返回的原始 token，然后运行下面的同步命令。脚本输出 `memberId` 及新增、重复条数，可到网页选中该会员刷新。

```powershell
python member-portrait/scripts/sync_mall.py --portal http://127.0.0.1:48185 --portrait http://127.0.0.1:8093
```

### 复跑接口集成验证

准备专用的 MySQL、MongoDB 和 Redis 测试实例。实测使用 MySQL 8.0.43 的 43327 端口、MongoDB 8.0.16 的 42717 端口和 Redis 的 46379 端口。将 [mall.sql](../document/sql/mall.sql) 导入测试 MySQL 的 `mall` 库，确认至少有 3 件有效样例商品。以下启动示例按本地空密码测试账号写成，按实际连接设置调整。若测试账号有密码，验证脚本通过进程环境变量 `MYSQL_PWD` 读取，`--mysql-user` 可覆盖用户名。

```powershell
mysql --no-defaults --host=127.0.0.1 --port=43327 --user=root --execute="CREATE DATABASE IF NOT EXISTS mall CHARACTER SET utf8mb4"
mysql --no-defaults --host=127.0.0.1 --port=43327 --user=root --database=mall --execute="source document/sql/mall.sql"
mvn -pl mall-portal -am -Ddocker.skip=true -DskipTests package
java -jar mall-portal/target/mall-portal-1.0-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=48185 '--spring.datasource.url=jdbc:mysql://127.0.0.1:43327/mall?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true' --spring.datasource.username=root --spring.datasource.password= --spring.data.mongodb.host=127.0.0.1 --spring.data.mongodb.port=42717 --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=46379 --spring.rabbitmq.listener.simple.auto-startup=false --spring.rabbitmq.dynamic=false --management.health.rabbit.enabled=false
```

另开终端并保持画像服务运行，确保 `mysql` 命令在 PATH 中。脚本会在测试库创建随机会员及订单，请使用可丢弃的数据库。

```powershell
python member-portrait/scripts/verify_mall.py --portal http://127.0.0.1:48185 --mysql-port 43327 --disposable-db
```

验证脚本先同步零订单会员的三条浏览，再写入并同步测试订单。带两件商品的已付订单计一次，未付订单被过滤。重复同步返回 0 新增、4 重复。支付状态由测试脚本写入隔离数据库，验收范围为事件接入与画像。

同步沿用 mall 的分页接口并逐页提交。某一页失败后可重复运行。若源端在同步期间插入或删除数据，页偏移可能使本次遍历漏读，建议在数据稳定时再跑一次。需要实时、完整地捕获源库变化时，应使用可持续推进的上游游标或变更日志。

## 验证恢复、模型调用和数据量

以下命令在仓库根目录运行，Python 需可用。运行恢复脚本前先打包 JAR。浏览器烟测和数据量脚本使用独立的本地实例。

- 单元及集成测试可通过 `mvn -f member-portrait/pom.xml test` 执行。
- 恢复与模型替身可通过 `python member-portrait/scripts/verify_recovery.py` 执行。实测在约 25% 时终止进程，重启后原任务 ID 继续至完成。批量场景覆盖 4 名会员，其中 3 名有事件，形成 2 份不同聚合输入，共发送 1 次 HTTP 请求（`max_tokens=400`）。重复刷新命中缓存，新增 HTTP 请求为 0。
- 浏览器烟测需安装 Playwright（`python -m pip install playwright`）和 Chrome，然后在新 H2 测试实例上运行 `python member-portrait/scripts/browser_smoke.py http://127.0.0.1:8093`。实测覆盖桌面与 390px 视口、上传自定义 JSON、单会员刷新后快照回读，以及演示会员与自定义会员的批量任务轮询（2 项均成功）。
- 数据量验证需另开一个仅用于测试的本地画像实例，启动时附加 `--portrait.worker.page-size=1000 --portrait.worker.delay-ms=25`，再运行 `python member-portrait/scripts/verify_large_refresh.py --url http://127.0.0.1:8093 --rows 300000`。脚本按每批 1000 条写入模拟数据，并核对 270000 次浏览、30000 次支付、中间进度、分类合计和最近 100 条证据。30 万条模拟事件已通过上述统计与进度核验。

默认使用规则摘要。可设置 `PORTRAIT_MODEL_BASE_URL`、`PORTRAIT_MODEL_NAME` 和 `PORTRAIT_MODEL_API_KEY` 试用兼容接口。模型输入使用浏览、支付和品类聚合指标，最多包含排名靠前的 12 个品类。空画像跳过模型。同轮完成聚合的任务可以合并调用，每轮最多处理 8 份，扫描页数不同的任务可能跨轮完成。相同输入合并并复用已有缓存，调用失败时降级为规则摘要。HTTP 请求次数由本地替身核验，真实外部模型调用及账单待验证。

## 简历表述参考

- 基于开源 mall 二次开发独立会员画像服务，接入登录会员的浏览记录和已付订单，按来源身份映射及业务键完成跨源去重。
- 使用 Spring Boot、JDBC 和 H2 实现任务异步刷新、状态轮询、分页聚合及游标恢复，验证进程被终止后同一任务可以继续。
- 为画像页面实现单会员和批量刷新、30 天统计及证据回读，使用真实本地 mall 链路和模拟事件数据核验统计口径。
- 实现模型摘要空输入跳过、同轮请求合并、结果缓存和规则降级，使用本地 HTTP 替身核验批处理和缓存复跑。

## 部署状态

腾讯云暂缓部署，当前无可用实例。取得实例后可用 Java 21 运行画像 JAR，保留默认回环监听，在持久目录中保存 H2 文件，并维持单实例运行。通过 `ssh -N -L 8093:127.0.0.1:8093 <用户>@<服务器>` 在本机访问工作台，云端安全组只向授权来源开放 SSH。
