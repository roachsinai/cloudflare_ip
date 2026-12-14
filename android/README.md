# Cloudflare 优选 IP 订阅 App（Android）

本目录为原 Python 服务的原生 Android 移植版（Kotlin + Jetpack Compose），专为手机端 + **Clash Meta for Android** 场景优化：

- **手动按需优选**：去除后台定时轮询，点击按钮后执行两步测速（种子池优先 → 不达标自动回退全量），测速过程由前台服务保活，随时可停止；
- **关键日志可视化**：主界面常驻结构化实时日志（网络/VPN 检测、延迟与下载进度节流展示、种子轮命中/回退、Top IP 摘要、`/sub` 拉取与替换回显）；
- **内置本地订阅服务**：按需启停 `http://127.0.0.1:9986/sub`，复刻上游订阅三级回退（`cf_ip` 优选 IP + SNI 直连 → DNS 直连 → 本地代理）与原始 IP 自动替换；
- **Clash Meta 深度联动**：自动探测 VPN 状态，支持一键启/停 Clash Meta、一键导入订阅（`clash://install-config`），也支持通过 Clash 访问控制黑名单绕过 VPN 实现无感直连测速。

## 构建步骤

```bash
# 1. 下载 cfst_linux_arm64（打包为 libcfst.so）与 CA 证书
./download-cfst.sh

# 2. 编译 Debug APK（需要 JDK 17/21 与 Android SDK）
./gradlew assembleDebug

# 3. 安装到已连接的 Android 设备
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
