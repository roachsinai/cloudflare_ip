# Cloudflare 优选 IP 订阅服务

本地常驻小服务：定时用 [cfst (CloudflareSpeedTest)](https://github.com/XIU2/CloudflareSpeedTest)
测速选出最快的 Cloudflare IP，并把 Clash 订阅里的节点 IP **实时替换**成优选 IP。

真实订阅地址只保存在 `.env`（不入库），服务只监听 `127.0.0.1`，不对外暴露。

## 快速开始

```bash
# 1. 准备配置（复制模板并填入你的 sub_url）
cp .env.example .env

# 2. 下载当前平台的 cfst 二进制（约 8MB，来自 XIU2/CloudflareSpeedTest releases）
./install-cfst.sh

# 3. 启动
./start.sh
```

然后在 **Clash Verge** 里把订阅地址换成：

```
http://127.0.0.1:9986/sub
```

完成。之后：

- Verge 里每次刷新/更新订阅，拿到的配置中节点 IP 已是**最近一轮测速**的优选 IP
  （端口、uuid、sni、host、path 等全部保持原样，只换 IP）；
- 每次刷新同时会在后台**触发下一轮测速**（默认 5 分钟冷却，防止频繁刷新重复测速）；
- 即使 Verge 不刷新，服务也会**每 30 分钟自动测速**一次。

依赖：Python 3（仅标准库，零第三方包）+ curl（下载 cfst 用）。

## 工作机制

```
Clash Verge ──GET /sub──▶ server.py（127.0.0.1:9986）
                            │ 1. 拉 .env 里的真实订阅（60s 缓存）
                            │ 2. 把节点原 IP 替换成当前优选 IP
                            │ 3. 返回给 Verge（透传流量/文件名等响应头）
                            │ 4. 顺手触发下一轮测速（冷却 5 分钟）
                            ▼
                cfst（每 30 分钟或按需）──▶ optimal_ip/result.csv
                            │ 取下载速度最快的 IP
                            ▼
                optimal_ip/best_ip.txt + state.json
```

- **两步测速（种子池 + 丢包评估）**：每轮测速先只测「种子池」里历史表现好的 IP（默认 10 个，
  带 `-tl 400 -sl 2 -tlr 0.0` 延迟/速度/零丢包门槛），有达标者直接采用（约 1~2 分钟）；全部不达标才回退
  全量测速（带 `-tlr 0.25` 丢包上限，约 5 分钟），并按综合有效速度 `下载速度 × (1 - 丢包率)²` 选出最优 IP。
  全量轮中满足零丢包门槛的优胜者进入种子池（种子轮全未达标时自动换血淘汰旧失效种子）；种子轮达标者
  刷新为最新。`seed_count=0` 可禁用（总是全量）。种子池见 `optimal_ip/seed_ips.txt`
  和 `/status` 的 `seeds` 字段；
- cfst 用**节点同款端口**测速（`-tp`，默认自动取订阅节点端口），比 443 更贴近真实链路；
- 上游订阅拉取有三种方式，按序自动回退并记住上次成功的方式：
  **优选 IP + SNI 直连 CF 边缘**（默认）→ DNS 直连 → 本地代理（`.env` 配置
  `upstream_proxy` 后启用）。订阅域名本身托管在 Cloudflare 上、直连其非标端口
  会被阻断时，第一种方式依然可用——和 vless 节点的优选原理相同，
  不依赖 DNS 和 Clash 是否在运行；
- IP 段列表每天自动从 [cloudflare.com/ips-v4](https://www.cloudflare.com/ips-v4) 更新一次，
  失败则回退用 cfst 自带的 ip.txt；
- 测速失败时保留上一轮优选 IP，订阅不受影响；
- 首次启动若还没有优选结果，`/sub` 直接透传原始订阅（原 IP 仍可用）。

## HTTP 端点

| 端点 | 说明 |
|---|---|
| `GET /sub` | 给 Clash Verge 用的新订阅地址 |
| `GET /status` | JSON：当前优选 IP、上轮/下轮测速时间、是否正在测速、端点列表等 |
| `GET /ip` | 浏览器查看当前轮次 IP 排序表（`?format=json` 取 JSON） |
| `GET /best` | 纯文本当前优选 IP |
| `GET /result.csv` | 最近一轮完整测速结果 |
| `GET /refresh` | 手动强制触发一轮测速（忽略冷却时间） |
| `GET /testing` | 当前是否正在测速及已运行时长（`?format=text` 返回一句话摘要） |

## 配置（.env）

复制 `.env.example` 为 `.env` 后按需修改：

| 键 | 默认 | 说明 |
|---|---|---|
| `sub_url` | 必填 | 真实订阅地址（含密钥，勿提交） |
| `host` / `port` | `127.0.0.1` / `9986` | 本地服务监听地址（改 host 前注意安全） |
| `interval_minutes` | `30` | 定时测速间隔 |
| `trigger_cooldown_seconds` | `300` | Verge 刷新触发测速的冷却时间 |
| `seed_count` | `10` | 种子池容量；`0` 禁用种子轮（总是全量） |
| `seed_max_latency_ms` | `400` | 种子轮达标：平均延迟上限（ms） |
| `seed_min_speed_mb` | `2.0` | 种子轮达标：下载速度下限（MB/s） |
| `seed_max_loss_rate` | `0.0` | 种子轮达标及入池：丢包率上限（`0.0` = 零丢包） |
| `max_loss_rate` | `0.25` | 全量轮丢包率上限（`-tlr`，`0.25` 表示 4 包最多丢 1 包） |
| `test_port` | 节点端口 | cfst 测速端口（留空自动取节点端口；可改 `443`） |
| `cfst_extra_args` | 空 | 附加 cfst 参数，如 `-dn 5 -dt 5 -t 2` |
| `upstream_cache_seconds` | `60` | 上游订阅缓存秒数 |
| `profile_update_hours` | `1` | 返回给 Verge 的自动更新间隔（小时，覆盖上游的 24h），`0` 禁用 |
| `upstream_proxy` | 空 | 可选本地代理（如 Clash 混合端口 `http://127.0.0.1:7897`）；配置后优先尝试，代理不可用时瞬时回退直连 |
| `original_ip` | 自动解析 | 要被替换的原始 IP（默认从 sub_url 解析） |

改完 `.env` 后 `./stop.sh && ./start.sh` 生效。

## 常驻 / 开机自启（macOS launchd）

用 `start.sh` 启动的服务在重启电脑后不会自动运行。如果想开机自启：

```bash
# 先停掉 start.sh 启动的实例，避免端口冲突
./stop.sh

# 安装 LaunchAgent（登录后自动启动，崩溃自动拉起）
cp com.gfw.optimal-sub.plist ~/Library/LaunchAgents/
launchctl load ~/Library/LaunchAgents/com.gfw.optimal-sub.plist
```

> plist 内的路径按 `/Users/tal/code/repos/cloudflare_ip` 写死，
> 仓库放在其他位置时需同步修改其中的 4 处路径。
> launchd 与 `start.sh` 二选一，同时用会抢 9986 端口。

卸载：

```bash
launchctl unload ~/Library/LaunchAgents/com.gfw.optimal-sub.plist
rm ~/Library/LaunchAgents/com.gfw.optimal-sub.plist
```

## 在 Linux 服务器上运行

`server.py` 会自动按平台选择二进制目录（`cfst_linux_amd64` 等）：

```bash
cp .env.example .env       # 填入 sub_url
./install-cfst.sh          # 下载 Linux 版 cfst
./start.sh
```

- 订阅地址同样是 `http://127.0.0.1:9986/sub`（默认只监听本机回环；如需给其他设备用，
  改 `.env` 的 `host=0.0.0.0`，**切勿暴露到公网**——它会返回你的完整订阅配置）；
- 常驻推荐 **systemd 用户服务**（开机自启 + 崩溃自动拉起 + 日志落文件）：

  ```bash
  loginctl enable-linger        # 无 SSH 会话时也保持运行
  mkdir -p ~/.config/systemd/user
  cp optimal-sub.service optimal-sub-logrotate.service optimal-sub-logrotate.timer \
     ~/.config/systemd/user/
  # 按部署路径调整 unit 内的 %h/gfw 与解释器绝对路径
  systemctl --user daemon-reload
  systemctl --user enable --now optimal-sub optimal-sub-logrotate.timer
  ```

  - 日志写入 `optimal_ip/server.log`（`StandardOutput=append:`，systemd ≥240，
    实测 Alibaba Linux 8 的 239 亦支持；不支持时删掉该行走 journal，
    用 `journalctl --user -u optimal-sub -f` 查看）；
  - `optimal-sub-logrotate.timer` 每日执行 `log-rotate.sh`：`server.log` 与
    `cfst.log` 超 10MB 截断保留最近 2MB，日志不会无限增长。

## 在 Windows 上运行

Windows 使用 PowerShell 脚本（`install-cfst.ps1` / `start.ps1` / `stop.ps1`），与 bash 版逻辑一致：

```powershell
Copy-Item .env.example .env    # 填入 sub_url
powershell -ExecutionPolicy Bypass -File .\install-cfst.ps1 -Proxy http://127.0.0.1:7890
powershell -ExecutionPolicy Bypass -File .\start.ps1
```

- 订阅地址同样是 `http://127.0.0.1:9986/sub`（默认只监听回环，勿改 `host` 对外暴露）；
- `start.ps1` 按以下顺序选择解释器：环境变量 `OPTSUB_PYTHON` → `.env` 的 `python_exe`
  → 仓库内 `.venv\Scripts\python.exe` → PATH 上的 `python`，支持 pyenv-win-venv 等虚拟环境
  （虚拟环境启动器会被自动转为基础解释器直接运行，避免双层进程）；
- `stop.ps1` 优先按 PID 文件清理进程树，并按端口/命令行兜底，确保 cfst 子进程一并结束；
- 开机自启（登录后 30 秒，幂等，服务已在运行时自动跳过）：

  ```powershell
  $action  = New-ScheduledTaskAction -Execute 'powershell.exe' `
    -Argument '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "<仓库路径>\start.ps1"'
  $trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
  $trigger.Delay = 'PT30S'
  $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
    -StartWhenAvailable -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
  Register-ScheduledTask -TaskName 'OptimalSubService' -Action $action -Trigger $trigger -Settings $settings
  # 移除：Unregister-ScheduledTask -TaskName 'OptimalSubService' -Confirm:$false
  ```

Windows 适配已内置在 `server.py`，无需额外配置：

- cfst 二进制自动识别 `cfst.exe`（`cfst_windows_amd64` 等目录）；
- cfst 输出写入 `optimal_ip/cfst_console.log`：无控制台时输出到 DEVNULL 会让 cfst
  直接退出，接管道又会因进度条写满缓冲而卡死，落盘是唯一稳妥方式；
- 以结果文件（`result.csv`）判定测速成功——cfst 结束时会等待回车，退出码不可靠；
- 测速子进程不继承 `HTTP(S)_PROXY` 等代理变量，避免系统代理（如 Clash）污染测速数据；
- cfst 进程用 Job Object 托管，服务意外退出时由系统连带清理；
- **测速永远直连，三层保障**：
  1. cfst 子进程环境剥离 `HTTP(S)_PROXY/ALL_PROXY/NO_PROXY`（代码级，每轮写入 `cfst.log`）；
  2. cfst 为 Go 程序、用自定义 TCP 拨号测速，既不读环境代理也不读 Windows 系统代理
     （WinINET 仅影响订阅拉取等 HTTP 请求）——已实证：给 cfst 配置死代理地址时测速照常完成；
  3. 启动时检测 TUN/TAP 虚拟网卡（Clash TUN 模式会在网络层全局接管流量，应用层无法绕过），
     检测到即警告——**开 TUN 期间测速结果不可信，请关闭 TUN 再用本服务**。

## 在 Android 上运行

仓库内 `android/` 目录提供了原生 Kotlin + Jetpack Compose 安卓 App，专为手机端 + **Clash Meta for Android** 设计：

- 手动点击触发优选（无后台定时轮询），保留两步测速（种子池优先 → 自动回退全量）与前台进度保活；
- 主界面常驻结构化实时日志（网络/VPN 状态、测速阶段进度、Top IP 摘要、`/sub` 拉取与替换回显）；
- 内置按需启停的 `http://127.0.0.1:9986/sub` 本地订阅服务与 Clash Meta 联动（一键启/停代理、VPN 接管检测、一键导入订阅）。

构建说明见 [android/README.md](android/README.md)。

## 日志与排查

- 服务日志：`optimal_ip/server.log`
- 每轮测速摘要：`optimal_ip/cfst.log`
- 状态速查：`curl http://127.0.0.1:9986/status`
- 日志不会无限增长：`log-rotate.sh` 超 10MB 截断保留最近 2MB（systemd 部署由
  `optimal-sub-logrotate.timer` 每日执行；nohup 方式请自行挂 cron/launchd）

常见问题：

- **Verge 更新订阅失败 / 连接被拒**：服务没在运行，`./start.sh` 或安装 launchd。
- **`/status` 里 `last_error` 非空**：看 `optimal_ip/cfst.log`；cfst 失败会保留旧 IP。
- **上游订阅获取失败（502）**：服务会依次尝试 优选IP直连 / DNS 直连 / 本地代理
  三种方式。都失败时检查 `.env` 里 `sub_url` 是否有效、网络是否通；也可以配置
  `upstream_proxy`（如 Clash 的混合端口 `http://127.0.0.1:7897`）走本地代理拉取。
- **流量消耗**：每轮 cfst 下载测速约消耗几百 MB 流量（10 个 IP × 10 秒）。
  想省流量可在 `.env` 里设 `cfst_extra_args=-dn 5 -dt 5`，或调大 `interval_minutes`。

## 文件结构

```
server.py                      服务主程序（纯 Python 标准库，零依赖）
start.sh / stop.sh             启动 / 停止
install-cfst.sh                按平台下载 cfst 二进制（v2.3.5）
.env.example                   配置模板（复制为 .env 使用）
com.gfw.optimal-sub.plist      macOS launchd 开机自启配置
log-rotate.sh                 日志截断（超 10MB 保留最近 2MB，Linux/macOS 通用）
optimal-sub*.service/.timer   Linux systemd 用户服务示例（常驻 + 日志截断定时器）
.env                           真实订阅地址 + 服务配置（gitignore，勿外传）
cfst/                          cfst 二进制目录（install-cfst.sh 下载，gitignore）
optimal_ip/                    运行产物：best_ip.txt / state.json / result.csv / 日志（gitignore）
```
