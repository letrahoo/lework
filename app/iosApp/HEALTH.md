# Apple 健康同步

支持 Apple 健康归档的门户通过原生 iPhone 授权和同步。原生入口仅在满足以下全部条件时显示：设备支持 HealthKit、当前为主人身份、门户显式声明了 `PortalItem.healthArchive` 能力配置，且门户原始地址为私有 HTTPS Tailnet 主机（`*.ts.net`）。用户明确确认目标主机（含端口）、范围和历史回填，iOS 负责逐项只读授权。切换主机或网页导航不会改变已确认的目标。

## 使用

1. 在主人身份下打开声明了 `healthArchive` 的门户，点击顶栏原生同步按钮（默认「同步 Apple 健康」，可由插件通过 `actionTitle` 声明）。首次确认私人主机和类别后在 iOS 逐项只读授权。从仅保存 `host` 的旧版升级时，客户端不会猜测端口，而是保留已有进度并要求打开设置确认一次升级后的目标地址与范围。
2. 默认自动接续。每类复用原始查询条件和受保护的进度，最多 400 条一页，轮流读取。手机只对有变更的页核对编号，仅补缺少的内容和对应的删除。只有核对无缺口或整页收到有效回执才保存进度。升级后的累计条数和暂停状态跨启动保留。切到后台、断网或锁屏后解锁重开可续传。主动暂停后要手动继续。
3. 自动模式会捕获补录和更正。所有选中类型均成功检查至无待处理页，且已有可读记录，才显示上次完整同步日至浏览当天的建议日期，含首尾两日。部分回执、手动查某天、一次后台通知和读取失败均不能单独推进完整同步时间。空跑不会覆盖上次成功时间。系统不披露被拒绝的读取权限，完成范围只涵盖实际可读的记录。
4. 需要复查特定日期时关闭「自动接续历史和新增记录」，选择起止日期或使用建议日期。日期分区默认使用 UTC 午夜边界；插件可通过 `utcOffsetMinutes`、`timeZoneLabel`、`dayStartOffsetMinutesByKind` 与 `dayBoundaryNote` 声明固定时区与按指标切日口径。逐日游标和自动模式隔离，跳过没有数据也没有游标的日期。若插件变更了时区或切日口径，会要求重新确认并仅清空逐日游标（保留自动模式游标）。
5. 后台时效受 iOS 和私网影响。若应用重启后代理未连接，请打开内嵌 Tailscale 后重开门户。「停止并清除本机进度」保留主机上的历史；系统读取权限在「健康」中撤销。对话中的 AI 读取授权与原生同步完全独立。

## 传输和数据

- 目标从门户原始 `https://` Origin 与 `healthArchive` 声明的相对路径（`sessionPath`、`missingPath`、`ingestPath`，仅允许 `/[A-Za-z0-9_-]+` 段）生成；HTTPS 会话拒绝重定向，使用短期上传凭据。设置和游标使用文件保护并排除备份。手机不另存健康样本副本。
- 指标分组（`groups`）、默认勾选（`defaultEnabled`）、按钮文案（`actionTitle`）与用途说明（`purpose`）均由插件通过 `PortalItem.healthArchive` 声明；宿主仅维护纯 HealthKit SDK 标识符到标准单位的映射表。
- 核对接口（`POST <missingPath>`）接收类型、日期或 `changes` 和两组 UUID，仅按位置返回 0 或 1。客户端校验响应类型、范围、长度和字符。接收端须支持通过可信主人代理在 `POST <sessionPath>` 获取短期上传凭据，并在 `POST <ingestPath>` 接收 `lework_healthkit_v2`，按类型和 UUID 幂等写入和删除。数据包括所选样本的时间、数值、单位、来源、设备型号及选定的训练字段。数值型百分比按 0 到 100 编码。没有病历、路线、心电波形、用药、自由文本或全量元数据。
- 发布前核实 App ID 和签名描述文件包含 HealthKit 和后台更新权限，核对隐私说明及健康用途。真机验收要覆盖部分授权、锁屏、重复同步、删除、离线重连、暂停与停用。无签名的编译无法验证这些行为。

## 本地协议检查

在仓库根目录运行。此检查只构造合成数据并验证本机 SDK 支持的类型、单位、日界线与目标校验，不查询健康数据库。

```sh
swiftc app/iosApp/iosApp/HealthArchive.swift app/iosApp/tests/HealthContract.swift -o /tmp/lework-health-contract
/tmp/lework-health-contract
swiftc app/iosApp/iosApp/HealthArchive.swift app/iosApp/iosApp/HealthDays.swift app/iosApp/tests/HealthDaysContract.swift -o /tmp/lework-health-days
/tmp/lework-health-days
swiftc app/iosApp/iosApp/HealthArchive.swift app/iosApp/iosApp/HealthDays.swift app/iosApp/iosApp/HealthUpload.swift app/iosApp/tests/HealthDestinationContract.swift -o /tmp/lework-health-dest
/tmp/lework-health-dest
```
