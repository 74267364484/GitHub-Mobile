# V7.0.0 验证说明

## 已实现

- OAuth Device Flow 账号登录入口（需要用户自己的 OAuth App Client ID，启用 Device Flow）。
- 令牌加速下载：多连接 Range 分段、临时文件校验、失败回退单连接。
- 后台保活：前台服务、通知进度、WakeLock、Wi-Fi Lock、分段重试、电池优化豁免入口。
- 悬浮控制台：令牌加速 / 后台保活 / 链接接管 / 悬浮窗开关。
- 深链增强：`githubmobile://login`、`githubmobile://features`、GitHub 登录/设备授权/Token 管理路径。

## 本地验证步骤

1. `cd web && npm ci && npx tsc --noEmit && npm run build`
2. `./scripts/build-apk.sh`
3. 安装 APK 到模拟器或真机。
4. 设置 → 账户：填写 OAuth App Client ID，登录页使用“GitHub 账号登录”。
5. 设置 → 下载与悬浮窗：开启令牌加速、后台保活、悬浮控制台。
6. 下载一个大于 2MB 的 Release 附件，按 Home/锁屏，观察通知进度与文件完整性。
7. 使用 `adb shell am start -a android.intent.action.VIEW -d "https://github.com/owner/repo" com.octodeck.app` 验证深链。

## 不能保证的部分

- Android 不允许第三方应用强制接管浏览器地址栏中未验证 App Links 的 `github.com` 网址。可设为默认打开、分享链接或使用 `githubmobile://open?url=`。
- GitHub 高级网页功能（部分组织/企业设置、Marketplace、Codespaces 等）仍通过受限应用内 WebView 兜底，不能保证 100% 替代 github.com。
- 厂商省电策略可能杀进程；需要用户允许后台运行/忽略电池优化。
