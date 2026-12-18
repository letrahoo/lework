# 自托管 Hub 的 iPhone 推送

桌面端在线且可接收通知时，优先只通知桌面，手机不重复响。没有可用桌面时，Android 可通过在线连接接收提醒，系统结束进程后无法推送。iOS 前台通过在线连接接收，后台优先使用 Apple Push Notification service（APNs）。未配置或环境不匹配时，仅在连接可用期间接收本机提醒，系统挂起后无法保证送达。经 APNs 发送的锁屏提醒只显示「有一项操作等待你确认」或通用任务状态，点击只打开 Lework。APNs 请求不带聊天文本、会话标题、指令、报错、主机名、会话 ID 或深链。本机通知和另行配置的外部通道可能包含会话标题和摘要，请按需调整系统通知预览。

## 先匹配 App、签名和 Hub

| 安装来源 | 真机签名 / 描述文件 | 最终 `aps-environment` | Hub 环境 | 唯一出站地址（HTTP/2，TCP 443） |
| --- | --- | --- | --- | --- |
| Xcode Run 或 `./scripts/ios-install.sh --install` | Apple Development / iOS Development | `development` | `sandbox` | `api.sandbox.push.apple.com` |
| TestFlight | Apple Distribution / App Store Connect | `production` | `production` | `api.push.apple.com` |

1. 在 Apple Developer 的 **Identifiers** 中给该 App 的显式 Bundle ID 开启 **Push Notifications**；保留原有 HealthKit 能力。重新生成开发和分发描述文件，或让 Xcode 刷新自动签名。旧 profile 仍有效不代表已包含新 entitlement。
2. 在同一开发团队的 **Keys** 中创建有 APNs 权限的签名密钥；若限制了环境或 topic，必须与上表和实际 Bundle ID 匹配。保存 Key ID、Team ID 和一次性下载的 `.p8`。**它不是 App Store Connect 上传用的 `.p8`**。不能用自己团队的 Key 向另一个团队签名的 TestFlight App 发推送；独立部署应使用自己团队签名的 App 和匹配的 Bundle ID。
3. `app/iosApp/project.yml` 是工程源。用 Xcode 直接打开前先在该目录执行 `xcodegen generate`。工程按普通 build / archive 选择环境，不按 Debug / Release 猜测（本地 Release 也可用开发签名）。如果另行导出或重签为不同环境，须以匹配的 `LEWORK_APNS_ENVIRONMENT=development` 或 `production` **重新构建**，不能复用另一环境的 token。
4. 检查实际签名，而不只是项目设置。以下命令只显示所需的一个字段；`APP` 指向已签名 `.app`，TestFlight 请检查导出 IPA 解包后的 `Payload/*.app`：

   ```sh
   codesign -d --entitlements :- "$APP" 2>/dev/null | plutil -extract aps-environment raw -
   ```

## 在 Hub 服务端配置

在运行 Hub 的可信主机放置 `.p8`，例如 `/var/lib/lework-secrets/apns.p8`。密钥目录只允许服务账号访问，私钥权限 `0600`。通过服务管理器注入以下变量，然后重启 Hub。不要只在交互 shell 中设置变量后重启一个不会继承这些变量的系统服务。

| 环境变量 | 值 |
| --- | --- |
| `LEWORK_APNS_ENVIRONMENT` | `sandbox` 或 `production`，每个 Hub 实例只选其一 |
| `LEWORK_APNS_TOPIC` | 所安装 App 的 Bundle ID；仓库默认 `com.letra.lework` |
| `LEWORK_APNS_TEAM_ID` | 签发 APNs Key 的 Apple Team ID（10 位） |
| `LEWORK_APNS_KEY_ID` | APNs Key ID（10 位） |
| `LEWORK_APNS_KEY_PATH` | Hub 服务账号可读的 `.p8` **绝对路径**，不是私钥内容 |

配置不完整或私钥无法解析时，Hub 不启用 APNs，不影响其他端。无需给 Hub 开公网入站端口；仅需能出站连接表中相应的 Apple 地址，允许 TLS/ALPN `h2`，并保持主机时钟准确。Hub 本地生成短时 ES256 签名，不支持自定义发送地址或 HTTP 重定向。切换/轮换 Key 后重启 Hub，再打开手机重连；成功后到 Apple 撤销旧 Key。不要把私钥、Bearer、设备 token 放入仓库、客户端、构建参数、CI、日志、截图或问题反馈。

## 真机验收（Dev 和 TestFlight 分开各做一遍）

1. 配好相应环境的 Hub，用上表对应方式在 iPhone 安装 App。先用有所有者权限的连接配对；在会话抽屉的「通知」中开启本机提醒并允许系统通知，确认主机推送已开启。首次启动但尚未连接时不应弹通知授权框。若已拒绝，请在 iOS「设置 → 通知 → Lework」开启，再回到前台。无需复制或手输设备 token。
2. 先保持桌面和手机都连接同一个 Hub，触发一条需要人工确认的操作，等待审批提醒。预期只有可接收通知的桌面收到；确认或取消后，再次触发一条新的审批用于下一个场景。
3. 退出桌面客户端，断开其他 Android 客户端（不要退出 Hub 服务）。先让 iPhone 停在前台：切换到另一个会话并开启其他会话提醒，触发新的审批，确认只收到一次本机提醒，正在查看的会话不弹窗；再把 App 切到后台并锁屏，对另一条审批重复验证。点击 APNs 通知只打开应用，**不会自动批准操作**。可同时确认长任务完成/失败的提示同样没有会话细节。测试时先关闭专注模式、定时摘要并允许锁屏通知。
4. 检查注销和过期：iOS 经鉴权的前台连接意外断开后，Hub 最多保留 **12 小时内存租约**。显式在线注销、撤销配对凭证、Hub 重启或租约到期后停止；需重新连接才会恢复。手机完全离线时手动断开，无法立即通知 Hub；需要立即阻止后续发送时，从 Hub 撤销配对凭证。已被 APNs 接受的在途通知无法召回。
5. Dev 通过后换用 TestFlight 安装包和 `production` Hub，再从步骤 1 开始。记录安装来源、签名环境、Hub 环境、前台/锁屏/桌面优先结果和时间，不记录凭证或 token。模拟器 `simctl push` 只能验证展示；它不能验证签名、APNs Key 或线上路由。

**排错顺序：**没有权限提示先看所有者身份、Hub 环境和 `.p8` 读取权限；注册失败先看真机网络和实际签名 entitlement；不送达先排除在线桌面/Android 抢先接收、租约到期、系统专注模式，然后核对 topic、Key 所属团队和环境。Apple 的 `200` 只表示接受请求，不保证系统已经展示；`400` 常见于 token/topic/环境不匹配，`403` 检查签名与时钟，`410 Unregistered` 表示旧 token 已失效，重新打开 App 并连接以注册当前 token。不要在两个环境间试投同一个 token。
