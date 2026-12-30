# LockSchedule（今日日程）

超轻量、零无障碍权限、高颜值、可与电脑端 Agent（**Antigravity / Codex**）免登录双向直连的 Android 锁屏日程打卡应用。

> **最新定位与演进路线**：关于产品演进为「个人 Agent 手机端感知与执行闭环终端」以及后续规划，请见 **[docs/ROADMAP.md](docs/ROADMAP.md)**。

## 项目背景

手机自带待办小组件通常需要在解锁后的桌面操作，缺少一张**零隐私风险、亮屏即见、免解锁即可逐条打勾、全完自动隐藏**的今日清单。

LockSchedule 坚持纯原生轻量开发（无 Compose / Room / Retrofit / 无障碍服务 / 后台常驻守护），离线可用、极低功耗，并支持通过**电脑直连 Bridge + 6 位配对码（零注册、免手机登 GitHub）**与 **Antigravity / Codex** 无感互通。

## 核心功能（`v2.4.0`）

- **零无障碍原生锁屏通知卡片（主力）**
  - **彻底移除** `AccessibilityService`、`NotificationListenerService` 与前台锁屏守护服务，零读屏/支付隐私风险、解锁随系统动画原生 `0 ms` 无痕消失、永不与其他应用通知重叠。
  - 独立无声高优频道（`lock_schedule_card_v2`：`CATEGORY_REMINDER` + `PRIORITY_HIGH` + `setSortKey("0000")`，频道层保持静音无振动），避免被系统折叠进「静默通知」导致显示不及时。
  - **Apple 风格视觉排版**：折叠态展示可选座右铭、大触控圆圈、首条待办、等宽时间与 `+N` 剩余胶囊（免解锁直接打勾切至下一项）；展开态展示细进度条、`done/total` 分数胶囊、4 行清单、翻页、隐私遮蔽与快捷同步。
- **零权限桌面玻璃小组件**
  - 桌面直接查看并勾选今日待办（支持座右铭、细进度线、隐私遮蔽与快捷同步），即使关闭锁屏通知卡片也可独立使用。
- **极简日程与自由排序**
  - 支持单次日程、每日重复习惯、快捷时间预设（`09:00` / `14:00` / `20:00`）、单次顺延明天、左右滑删除（支持连续撤销）、可选只读同步系统日历。
  - 默认按**添加顺序**排列，未完成任务支持拖动手柄或长按上下自由调整顺序，一键切换 **`添加顺序 ⇄ 按时间排序`**（与锁屏/桌面小组件实时同步）。
- **日期切换、历史记录与每日小记**
  - 支持浏览过去/未来日期，**锁屏卡片与桌面小组件始终严格只显示真实今天**。
  - 用户手写日记（`user_note`）与 Agent 复盘总结（`agent_summary`）双字段完全分离，互不覆盖。
- **免登录电脑直连 Agent（方案 1 · 默认）+ 可选 GitHub（高级）**
  - **零注册、免浏览器登录**：电脑运行 `tools/lockschedule_bridge.py serve`，手机同 Wi-Fi 自动发现（或插 USB 走 `adb reverse`），输入一次性 **6 位配对码**即可长期双向无感同步。
  - 手机端严格限制明文 `http://` 仅允许本机回环或局域网私有 IP（公网地址强制 `https://`）；同步 Token 由 Android Keystore AES-256-GCM 加密存储。
  - 提供零依赖标准 `stdio` MCP Server（`tools/lockschedule_mcp.py`），供 Antigravity / Codex 等支持 MCP 的 Agent 直接调用。
  - 保留经严格完整性校验加固的 GitHub 私有仓库同步（含 `1 MiB` 只读导出保护）作为高级备选。
- **应用内自动更新**
  - 通过 GitHub Releases 的 `latest.json` 检测新版本（启动时每 6 小时最多检查一次），下载后自动执行 SHA-256 校验并拉起系统安装器。

## 快速上手

1. **安装应用**：从 Releases 安装正式包，或使用本地 `.tools/dev.ps1 install` 推送 Debug 并存包 `今日日程 Dev`。
2. **开启锁屏秒显**：
   - 打开 **设置 → 打开锁屏通知频道设置（置顶/锁屏）**。
   - 勾选 **「锁屏」** 并打开 **「置顶通知」**（默认已静音无振动），即可每次亮屏即见、解锁零残留。
   - 可按需在桌面长按添加 **「今日日程卡片」** 小组件，或在设置里填写一句本地座右铭。
3. **连接电脑端 Agent（免注册 · 6 位码）**：
   - 在电脑启动本地 Bridge（会同时打印局域网 URL、USB 地址与 **6 位配对码**）：
     ```powershell
     python tools/lockschedule_bridge.py serve
     ```
     *若用 USB 连接，额外执行一次：`adb reverse tcp:18730 tcp:18730`，手机地址填 `http://127.0.0.1:18730`。*
   - 打开 App **设置 → 连接电脑 Agent（免登录 · 6 位码）**：点 **「搜索局域网电脑」**，输入 6 位配对码，点 **「保存并立即同步」**。
   - 常用 CLI 命令：
     ```powershell
     python tools/lockschedule_bridge.py status
     python tools/lockschedule_bridge.py push-task --title "复习数值分析" --date today --time 20:00 --request-id "na-20261230"
     python tools/lockschedule_bridge.py pull --date today --include-notes --json
     python tools/lockschedule_bridge.py write-summary --date today --agent Antigravity --text "今日复盘..." --request-id "sum-20261230"
     ```
   - MCP 客户端可直接挂载：`python tools/lockschedule_mcp.py`（`stdio` 传输）。

## 本地开发与真机调试

无需安装 Android Studio：`.tools/`（已加入 `.gitignore`）内置独立无头工具链（JDK 17 + Gradle 8.10.2 + Android SDK 35 + ADB）。Debug 构建使用 `applicationIdSuffix = ".debug"`（应用名 `今日日程 Dev`），可与正式包同机并存。

```powershell
.\.tools\dev.ps1 status                  # 检查本地工具链与在线 ADB 设备
.\.tools\dev.ps1 build                   # 本地增量编译 Debug APK
.\.tools\dev.ps1 install                 # 自动路由 USB/无线 ADB 覆盖安装
python -m unittest discover -s tests -v  # 运行 Bridge / MCP / GitHub CLI 单元测试
```

## 目录结构

```text
lock-schedule/
├── app/src/main/java/com/spike/lockschedule/
│   ├── data/          # SQLite v3 迁移、仓库、统一排序与偏好
│   ├── lockscreen/    # LockDisplayCoordinator 统一锁屏与桌面展示协调
│   ├── notification/  # 原生锁屏通知卡片（高优无声置顶）与操作广播
│   ├── receiver/      # 午夜刷新、开机与更新后状态恢复
│   ├── security/      # Android Keystore Token 加密存储
│   ├── sync/          # LocalBridgeClient、严格 JSON/UTF-8 校验、GitHub 备选引擎与 JobScheduler
│   ├── ui/            # 主界面、拖动排序、日记/设置/同步弹窗
│   ├── update/        # Releases 自动更新与 SHA-256 校验
│   └── widget/        # 零权限桌面玻璃小组件
├── tools/
│   ├── lockschedule_bridge.py  # 零依赖电脑本地 Bridge HTTP/UDP 服务与 CLI
│   └── lockschedule_mcp.py     # 零依赖标准 stdio MCP Server
├── tests/                      # Bridge / MCP / GitHub CLI 单元测试
├── .agents/skills/lockschedule/  # Agent 共用 Skill 与旧版 GitHub CLI
├── .github/workflows/            # 自动签名构建与 tag 门控发布 Release 工作流
├── docs/ROADMAP.md               # 最新产品定位、架构讨论与迭代路线图
├── CHANGELOG.md                  # 各版本更新说明
└── README.md
```

## 文档与版本更新

- 最新产品定位、架构方案与后续路线图请见 [docs/ROADMAP.md](docs/ROADMAP.md)。
- 各版本变更记录请见 [CHANGELOG.md](CHANGELOG.md)，安装包见 [GitHub Releases](https://github.com/jasonspike/LockSchedule/releases)。
