# LockSchedule（今日日程）

面向 **OPPO Find X8s（ColorOS 15 / 16）** 定制的超轻量、高颜值、可与电脑端 Agent 双向联动的 Android 锁屏日程打卡应用。

## 项目背景

ColorOS 原生便签/待办小组件只能在解锁后的桌面勾选，锁屏上的流体云和日历提醒偏单次事件通知，缺少一张**亮屏即见、免解锁即可逐条打勾、全部完成后自动隐藏**的今日清单。

LockSchedule 旨在补上这一空缺：坚持纯原生轻量开发（当前 `v2.3.3` Release APK 约 **1.53 MB**，无 Compose / Room / 第三方网络框架），离线可用、低功耗，并支持与电脑端的 **Antigravity** 和 **Codex** 协作同步。

> **最新定位与演进路线**：关于本项目升级为「跨平台个人 Agent 感知与执行闭环终端」（多品牌 Android 通用化、未来 iOS 预留、手机使用行为画像、零 GitHub 免账号 E2EE 中继 + MCP 连接方案，以及 `v2.3.4 → v3.0` 分期计划）的最新讨论已汇总在 **[docs/ROADMAP.md](docs/ROADMAP.md)**。

## 核心功能

- **三种锁屏展示模式**
  - **原生锁屏玻璃卡片（推荐）**：通过无障碍特殊窗口悬浮在系统时钟与屏下指纹之间，不遮挡指纹解锁。
    - **Apple 风格三层玻璃质感**：`LockGlassMaterial` 三层渲染（垂直深浅渐变 + 顶部柔和反光 + 1px 精密内描边），支持深色烟晶 / 浅色瓷白两套配色。
    - **默认置顶单任务紧凑卡片**：固定宽度、紧贴时钟下方仅展示当前第一条待办；点击圆圈直接打勾并自动切至下一项，轻点卡片本体原地展开完整清单（展开/收起顶部锚点锁定，重新锁屏自动恢复紧凑态）。
    - **可选个人座右铭**：最多 36 字、仅本地保存，留空或开启隐私模式时自动隐藏不占位。
    - **位置策略与外观调节**：支持「永远置顶（默认）」与「智能避让通知（可选，仅统计外部可见高优先级通知数、不读内容）」两档策略；垂直位置 `18%–62%`、不透明度 `55%–96%`（默认 `88%`），支持 **只读 8 秒实时预览**（预览时可点击体验展开/收起且不修改真实数据）、横滑临时收起、隐私一键遮蔽，以及来电/闹钟/相机/密码界面自动退让。
    - **极速解锁秒隐**：`0ms` 无障碍事件超时 + 非锁屏界面提前挂起 + 可选 `UsageStatsManager` 极速加速；OPPO Find X8s 实测解锁消失耗时由 ~`350ms` 降至 **`30–54ms`**（早于 ColorOS 解锁动画启动），且人脸解锁停留锁屏 0 误隐。
  - **专属毛玻璃锁屏页（可选）**：壁纸穿透 + 极简大时钟 + 居中玻璃日程卡 + 底部点击/上滑解锁。
  - **系统通知卡片（轻量兜底）**：无需无障碍权限，折叠态可直接打卡第一条待办。
- **极简日程与自由排序**
  - 支持单次日程、每日重复习惯、快捷时间预设（`09:00` / `14:00` / `20:00`）、单次顺延明天、左右滑删除（支持连续撤销）、可选只读同步 OPPO 系统日历。
  - 默认按**添加顺序**排列，未完成任务支持拖动手柄或长按上下自由调整顺序，进度卡右下角可一键切换 **`添加顺序 ⇄ 按时间排序`**（与锁屏顺序实时同步）。
- **日期切换与永久历史记录**
  - 支持切换任意过去/未来日期查阅记录与规划日程；**锁屏卡片始终严格只显示真实今天**。
  - 停止每日习惯可选「从今天停 / 从明天停」，不丢失过往完成记录。
- **每日小记 & Agent 复盘**
  - 列表底部内置极简「今日小记」，输入停顿自动保存；用户手写日记（`user_note`）与 Agent 复盘总结（`agent_summary`）双字段完全分离，互不覆盖。
- **Agent 双向云同步（可选）**
  - 通过独立的私有 GitHub 数据仓库（追加式 JSONL 操作日志 + `blob SHA` 乐观锁 + 幂等 `op_id`）实现无服务器同步，手机端 Token 使用 Android Keystore AES-256-GCM 加密存储，私人日记同步默认关闭。
  - 同步请求固定直连官方 `https://api.github.com`，与 APK 更新镜像彻底隔离。
- **应用内自动更新**
  - 通过 GitHub Releases 的 `latest.json` 检测新版本（启动时每 6 小时最多检查一次）；`latest.json` 自动生成精简 4 条摘要，更新弹窗内置独立滚动区且下载按钮固定可见，下载后自动执行 SHA-256 校验并拉起系统安装器无缝覆盖升级。

## 快速上手

1. **下载安装**：前往 [Releases](https://github.com/jasonspike/LockSchedule/releases/latest) 下载 `LockSchedule-release.apk` 安装（后续版本可直接在 App **设置 → 检查更新** 内一键升级）。
2. **开启锁屏玻璃卡片（OPPO Find X8s）**：
   - 打开 **设置 → 锁屏玻璃卡片设置（推荐）**，选择 **原生锁屏玻璃卡片**。
   - 按提示开启无障碍服务「今日日程锁屏卡片」、关闭电池优化、并在多任务界面给应用加锁，确保后台划掉后锁屏依然稳定显示。
   - （推荐）在「锁屏玻璃卡片设置」一键开启 **「极速解锁秒隐」（使用情况访问权限）**，解锁时在系统动画启动前秒隐。
   - （可选）开启 **「智能避让通知」（通知使用权）** 并切换位置策略，防止锁屏卡片遮挡其他应用通知。
   - 点 **实时预览 8 秒** 调整位置、透明度、风格与座右铭。
3. **（可选）连接 Antigravity / Codex**：
   - 在电脑端生成不含密钥的配对串：
     ```powershell
     python .agents/skills/lockschedule/scripts/lockschedule_cli.py pair-config
     ```
   - 创建仅限私有数据仓库 `Contents: Read and write` 权限的 Fine-grained PAT，填入 App **设置 → 连接 Agent 云同步** 并保存。
   - 常用 CLI 命令：
     ```powershell
     # 推送任务
     python .agents/skills/lockschedule/scripts/lockschedule_cli.py push-task --title "复习数值分析" --date today --time 20:00 --request-id "na-20261230"
     # 拉取当日任务与日记
     python .agents/skills/lockschedule/scripts/lockschedule_cli.py pull --date today --include-notes --json
     # 写入 Agent 复盘总结（多行内容可用 --stdin）
     python .agents/skills/lockschedule/scripts/lockschedule_cli.py write-summary --date today --agent Codex --text "今日复盘..." --request-id "sum-20261230"
     Get-Content summary.txt -Raw | python .agents/skills/lockschedule/scripts/lockschedule_cli.py write-summary --date today --agent Codex --stdin --request-id "sum-20261230"
     ```

## 本地开发与真机调试

无需安装 Android Studio：`.tools/`（已加入 `.gitignore`）内置独立无头工具链（JDK 17 + Gradle 8.10.2 + Android SDK 35 + ADB）。Debug 构建使用 `applicationIdSuffix = ".debug"`（应用名 `今日日程 Dev`），可与正式签名包 `今日日程` 同机并存调试。

```powershell
.\.tools\dev.ps1 status                  # 检查本地工具链与在线 ADB 设备
.\.tools\dev.ps1 build                   # 本地增量编译 Debug APK
.\.tools\dev.ps1 install                 # 自动路由 USB/无线 ADB 覆盖安装（加 -Release -SkipBuild 可推正式包）
.\.tools\dev.ps1 tcpip                   # USB 一键切无线 ADB
.\.tools\dev.ps1 wireless <ip:port>      # 连接无线 ADB
.\.tools\dev.ps1 audit -Capture <dir>    # 四维真机体检（版本/服务/内存/帧率/窗口/截屏）
```

## 技术栈与目录结构

- **技术栈**：纯 Kotlin、Android Framework Views、Material 3、`SQLiteOpenHelper`、`JobScheduler`、`HttpURLConnection`、`AndroidKeyStore`（无 Compose / Room / Retrofit / 第三方推送 SDK）。
- **构建发布**：GitHub Actions 自动签名打包（签名密钥加密存于 GitHub Secrets，不进入代码仓库）。普通推送到 `main` 仅执行编译验证与 Artifact 留档，**仅当推送 `v*` 标签或手动触发 `workflow_dispatch` 时**才正式发布 GitHub Release 与 `latest.json`（不污染线上更新）。

```text
lock-schedule/
├── app/src/debug/     # .debug 开发包配置（今日日程 Dev）
├── app/src/main/java/com/spike/lockschedule/
│   ├── data/          # SQLite v3 迁移、仓库、统一排序逻辑
│   ├── lockscreen/    # 无障碍玻璃卡片、三层玻璃渲染、通知避让监听、全屏壁纸锁屏、守护服务
│   ├── notification/  # 锁屏通知卡片兜底与广播处理
│   ├── receiver/      # 午夜刷新与更新后状态恢复
│   ├── security/      # Android Keystore Token 加密存储
│   ├── sync/          # GitHub 私有仓库 JSONL 同步引擎与 JobScheduler
│   ├── ui/            # 主界面、拖动排序、日记/设置/锁屏模式弹窗
│   └── update/        # Releases 自动更新与 SHA-256 校验
├── .agents/skills/lockschedule/  # Antigravity & Codex 共用 Skill 与 Python CLI
├── .github/workflows/            # 自动签名构建与发布 Release 工作流
├── docs/ROADMAP.md               # 最新产品定位、架构讨论与迭代路线图
├── CHANGELOG.md                  # 各版本更新说明
└── README.md
```

## 文档与版本更新

- 最新产品定位、架构方案与后续路线图讨论请见 [docs/ROADMAP.md](docs/ROADMAP.md)。
- 每个版本的详细变更记录请见 [CHANGELOG.md](CHANGELOG.md)，安装包与发布说明见 [GitHub Releases](https://github.com/jasonspike/LockSchedule/releases)。
