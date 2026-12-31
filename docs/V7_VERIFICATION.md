# V7 验证说明

## 7.2.3 改动（默认即最快）

- 「内置加速源」默认值为 `自动（测速最快）`（`mirrorIndex = -1`），保留手动锁定某个源的能力，悬浮窗点按可在 自动 → 5 个源 → 自动 之间循环。
- 应用启动时后台预热镜像测速（Hello-World 源码包 1 字节 Range），测速结果按域名缓存 10 分钟；首次下载不再额外等待探测。
- 并发分段数默认由 4 改为 16（`FEATURE.segments` 未显式设置时）。
- 版本 7.2.3 / versionCode 723。

验证要点：全新安装后打开设置 → 内置加速源应显示「自动（测速最快）」；等 2~3 秒后悬浮窗应显示 `自动·xxx`；下载任意 Release 附件，应在测速最快的源上开始传输；并发分段数默认显示 16 段。

## 7.2.2 改动（更多加速源）

- 内置镜像扩到 5 个：`gh-proxy.com`、`gh-proxy.org`、`xsadwsd.kdns.fr`、`github.ednovas.xyz`、`ghproxy.net`。
- 镜像测速结果按域名缓存 10 分钟，同一网络下多次下载只探测一次；失败不缓存。
- 版本 7.2.2 / versionCode 722。

验证要点：设置 → 下载与悬浮窗 → 内置加速源应能看到 5 项；悬浮控制台点「加速源」应在 5 个源之间循环；连续下载两个文件，第二个文件应明显更快开始传输（跳过测速）。

## 7.2.1 改动（内置 OAuth Client ID）

- 登录页内置本应用的 OAuth App Client ID（`DEFAULT_DEVICE_CLIENT_ID`），首次打开即可直接发起 Device Flow，无需先创建 OAuth App。
- 用户手动填写的 Client ID 会覆盖内置值，并新增「恢复内置 Client ID」一键还原。
- `device_flow_disabled` / `incorrect_client_credentials` / `unsupported_grant_type` 转为中文提示。
- 版本 7.2.1 / versionCode 721。

验证要点：全新安装（或清除应用数据）→ 登录页 Client ID 已预填 `Ov23li…` → 点「使用 GitHub 账号登录」→ 弹出应用内 GitHub 页面并显示设备码 → 输入设备码并授权 → 自动回到应用并已登录。

## 7.2.0 改动（继续提速）

- 镜像按 1 字节 Range 探测的首字节时间排序，自动先走最快源。
- 并发段数上限 16、最小分段 512 KB；同时下载任务数 3。
- 头像落盘缓存（7 天），页面就绪后预热 API 的 TLS 连接。
- 版本 7.2.0 / versionCode 720。

## 7.1.1 改动（上传修复）

- WebView 实现 `onShowFileChooser`，`<input type="file">` 可以打开系统文件选择器（支持多选、取消回调）。
- `allowContentAccess` 改为开启，选中文件后 WebView 能读取 `content://` URI。
- 应用内网页视图同样支持选择文件。
- 版本 7.1.1 / versionCode 711。

验证要点：仓库 → 代码 → 上传文件 → 选择文件（应弹出系统选择器）→ 提交，文件应出现在仓库里。

## 7.1.0 改动（镜像加速）

- 下载 URL 先改写成镜像前缀（Release 附件、archive 源码包），失败按序切换其他镜像，最后回退直连/令牌 API。
- 内置 `gh-proxy.com`、`ghproxy.net` 两个源，支持自定义前缀；登录状态下也优先镜像，但令牌绝不发给镜像。
- 悬浮控制台新增「镜像加速下载」开关与加速源切换行。
- 仓库 Code 弹窗新增镜像 clone 地址（`https://gh-proxy.com/https://github.com/owner/repo.git`）。
- 版本 7.1.0 / versionCode 710。

## 7.0.3 改动（下载提速）

- 分段传输强制 HTTP/1.1：每段独立 TCP 连接，真正叠加带宽；连接池 32。
- 未登录的公开下载默认先走内置镜像，失败自动回退直连；可关闭或替换为自定义前缀。
- 镜像同样支持 Range，保持多连接与断点续传。
- 版本 7.0.3 / versionCode 703。

## 7.0.2 改动（网络与下载优化）

- Host 映射不再只绑定单个边缘 IP：映射地址之后追加系统 DNS 结果，连接失败自动落到下一个地址；API 连接超时 12s → 6s。
- 头像等图片请求改用独立 8 线程池，不再和 API 请求争抢 4 个线程。
- 未登录的公开下载（Release 附件、源码包、Raw）也启用 Range 分段；令牌加速开关仍控制总开关。
- 设置 → 下载与悬浮窗新增可选下载镜像前缀，仅作用于未登录的公开下载，带令牌请求始终直连。
- 版本 7.0.2 / versionCode 702，签名不变。

## 7.0.1 已验证

- 构建级：`npx tsc --noEmit`、`vite build`、JVM 单测 13 项、`assembleDebug` 全部通过。
- CI（GitHub Actions，ubuntu runner 带 KVM）：`build` 与 `emulator-smoke` 两个 job 均通过。模拟器为 Android 14（API 34，Pixel 6），APK 安装成功，`MainActivity` 启动并保持前台，`https://github.com/sindresorhus/awesome` 与 `githubmobile://login` 两个深链均被应用内处理，未出现崩溃。
- 冒烟截图：[v701-emulator-smoke.png](screenshots/v701-emulator-smoke.png)，可见版本号 `GitHub Mobile v7.0.1`。
- 前端实跑：无头 Chromium 加载 APK 内同一份前端产物，登录页正常渲染，页脚为 v7.0.1，无错误边界。
- 产物：`GitHubMobile-7.0.1.apk`，4,303,477 字节，SHA-256 `b105e79b54737ba69a4f2b3b6987f762a503567f2655769ceb2c7949784dd4a2`，已随 Release v7.0.1 发布。

以下改动中的下载链路、开关同步与链接接管行为建议在真机/模拟器上人工复核。

## 7.0.1 改动（缺陷修复）

- 下载引擎化：断点续传、任务持久化、事件重放、托盘取消；分段响应校验 `Content-Range`/ETag，越界或长度变化时整体重下并回退单连接。
- 下载服务只在有活动任务时持有 WakeLock/Wi-Fi Lock；系统重启服务时无待续任务立即退出；Android 15 的 dataSync 6 小时限额触发 `onTimeout` 时暂停并保留已下载字节。
- 链接接管开关生效：关闭后外部 `github.com` 链接交给系统浏览器；悬浮窗与设置页开关状态实时同步。
- 多链接分享弹出选择框；裸链接不再误判 `mygithub.com/x`、`example.com/blog/github.com/x`。
- 深链保留 query 参数，`?path=` 可直达文件。
- 输错令牌不再注销已生效令牌；Device Flow 取消后重开不再双路轮询。
- 并发段数不再被 OkHttp 每主机 5 连接限制截断；悬浮气泡不能拖出屏幕；Keystore 不可用时如实提示；原生 GraphQL 回传状态码。

### 7.0.1 本地验证步骤

1. `cd web && npm ci && npx tsc --noEmit && npm run build`
2. `./scripts/build-apk.sh`
3. 安装 `GitHubMobile-7.0.1.apk` 到模拟器或真机（与 7.0.0 同签名，可直接覆盖）。
4. 设置 → 下载与悬浮窗：开启令牌加速、后台保活；并发段数选 8 段时实际并发应为 8（不再被截断到 5）。
5. 下载一个大于 2MB 的 Release 附件：下载中按 Home / 锁屏，观察通知进度；完成后校验文件大小与 `sha256sum`。
6. 下载过程中进入设置 → 账户，输错一个令牌并保存：原令牌仍然有效（未被注销）。
7. 下载过程中执行 `adb shell am force-stop com.octodeck.app`，重新打开应用：任务从断点继续，而不是从 0 开始。
8. 下载托盘点击「取消」：任务消失，缓存中的临时文件被清理（`adb shell run-as com.octodeck.app ls cache/ghm-dl` 为空）。
9. 分享一段包含两个 GitHub 链接的文本到应用：弹出链接选择框，两个链接都能打开。
10. 关闭「GitHub 链接接管」后执行 `adb shell am start -a android.intent.action.VIEW -d "https://github.com/sindresorhus/awesome"`：链接在浏览器打开，不再进入应用。
11. 在悬浮窗切换「令牌加速」，回到设置页：开关状态已同步。
12. `adb shell am start -a android.intent.action.VIEW -d "https://github.com/owner/repo?path=README.md" com.octodeck.app`：深链保留查询参数并打开对应文件。

## 7.0.0 已实现

- OAuth Device Flow 账号登录入口（需要用户自己的 OAuth App Client ID，启用 Device Flow）。
- 令牌加速下载：多连接 Range 分段、临时文件校验、失败回退单连接。
- 后台保活：前台服务、通知进度、WakeLock、Wi-Fi Lock、分段重试、电池优化豁免入口。
- 悬浮控制台：令牌加速 / 后台保活 / 链接接管 / 悬浮窗开关。
- 深链增强：`githubmobile://login`、`githubmobile://features`、GitHub 登录/设备授权/Token 管理路径。

## 不能保证的部分

- Android 不允许第三方应用强制接管浏览器地址栏中未验证 App Links 的 `github.com` 网址。可设为默认打开、分享链接或使用 `githubmobile://open?url=`。
- GitHub 高级网页功能（部分组织/企业设置、Marketplace、Codespaces 等）仍通过受限应用内 WebView 兜底，不能保证 100% 替代 github.com。
- 厂商省电策略可能杀进程；需要用户允许后台运行/忽略电池优化。进程被杀后依靠断点续传恢复，而不是保证进程永不被杀。
