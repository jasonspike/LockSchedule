# LockSchedule 产品定位、架构方案与演进路线图

> **状态**：最新讨论结论归档（`2026-12-30` · 基于 **Antigravity + Codex API** 两轮联合评审）
> **当前基线**：`v2.3.3`（纯原生 Release APK 约 **1.53 MB**，OPPO Find X8s 实测解锁消失耗时 **30–54 ms**）

---

## 一、产品总定位：AI Agent 的手机端感知与执行闭环终端

LockSchedule 的目标从「锁屏日程打卡工具」升级为面向多品牌 Android（并预留未来 iOS 协议）的**超轻量个人 Agent 手机端感知与执行终端**，形成四层闭环：

```text
手机 Sense（任务执行 / 应用使用 / 个人状态）
                  ↓
        本地隐私过滤与脱敏聚合
                  ↓
电脑端 Agent Analyze → Adjust（趋势 / 分心证据 / 目标追踪 / 调整提案）
                  ↓
手机 Act（确认计划 / 锁屏提醒 / 打卡 / 微反馈）
                  ↺
```

| 手机端负责（轻量、无痕、离线可用） | 电脑端 Agent 负责（重度推理与动态调优） |
| :--- | :--- |
| 记录每日任务执行、时间戳与原计划快照 | 跨日 / 跨周分析执行力、目标推进与波动规律 |
| 复用系统原生接口重建客观应用使用时间线 | 识别高分心时段、诱因类别与任务估时偏差 |
| 计算任务窗口与手机使用的重叠证据（含置信度） | 结合用户自述状态与日记解释原因，避免误判 |
| 1 秒精力 / 状态微打卡、隐私过滤与分层同步 | 生成可解释的计划调整提案（拆分 / 改期 / 重排） |
| 锁屏秒级提醒打卡、用户一键接受或拒绝提案 | 管理长期目标层级（可选 `goal_id`） |

### 设计原则与轻量边界

1. **守住轻量技术栈**：延续纯 Kotlin + Android Framework Views + `SQLiteOpenHelper` + `JobScheduler` + `HttpURLConnection`（目标体积 `1.5–2 MB`），不引入本地 LLM、重型图表库、相机扫码 SDK 或后台常驻轮询。
2. **输出客观证据，不做粗暴打分**：汇报「行为证据 + 关联程度 + 置信度」（例如「计划学习 60 分钟，窗口内出现 12 分钟娱乐应用，另有 23 分钟通讯 / 浏览待确认」），不直接给用户贴「自律分」标签，也不把查资料或聊正事误判为摸鱼。
3. **引入可选 `goal_id`**：任务可关联一个可选长期目标标识，便于 Agent 追踪周 / 月级目标推进。
4. **用户拥有最终控制权**：Agent 提交的是带原因和前置版本校验的「调整提案」，绝不静默覆盖用户手工安排。

---

## 二、核心拓展能力与关键架构决策

### 2.1 原生手机使用画像采集（零新增核心权限）

- **复用权限、解耦路径**：复用 `v2.3.3` 已授予的 `PACKAGE_USAGE_STATS`（`UsageStatsManager.queryEvents`），但**严禁挂在锁屏 `25 ms` 解锁 watchdog 上**；改为独立后台执行器 + 独立本地 `JobScheduler`（每 `3–6` 小时周期 + 打开 App / 云同步前增量补算），即使关闭锁屏显示或离线也能独立运行。
- **Android / 多 ROM 统计口径**：
  ```text
  有效使用区间 = Activity 活跃区间 ∩ 屏幕可交互区间 ∩ 非锁屏区间
  总使用时间   = 所有有效使用区间的并集长度
  ```
  - 遇到 `SCREEN_NON_INTERACTIVE` / `KEYGUARD_SHOWN` 截断缺失的 `ACTIVITY_PAUSED`。
  - 查询前一日尾部恢复初始状态，按本地自然日边界切割跨午夜区间。
  - 维护活跃 Activity 集合并输出 `overlap_min`，防止分屏 / 浮窗造成时长虚高。
  - 遇到 `DEVICE_SHUTDOWN / STARTUP` 或墙钟跳变时重置状态并标记缺口。
  - 不申请 `QUERY_ALL_PACKAGES`；国产应用分类优先级：`用户手动覆盖 > 内置高频包名映射 > ApplicationInfo.category > unknown`。
- **本地存储隔离**：新建独立行为统计 SQLite 库并放在 `noBackupFilesDir`，避免受 `allowBackup=true` 影响被系统自动备份；**屏蔽 App 在聚合前彻底剔除**，防止从「总时长 − 分类时长」反推。

### 2.2 分心关联锚点与个人状况微打卡

- **最轻量执行模型**（保持建任务零负担）：
  - 任务定义新增可选字段：`planned_duration_min`（选时间后提供 `15 / 30 / 60 分钟` 快捷项）、`goal_id`、`focus_profile`。
  - 每日执行实例以 `(task_id, date)` 为主键，记录 `started_at`、`finished_at`、`anchor_source` 与 `plan_snapshot`（解决顺延直接改写日期导致丢失原计划证据的问题），同时保留系统日历事件的 `BEGIN/END` 区间。
  - 锁屏展开态与 App 内可选轻点「开始」，点完成自动结束。
- **区分两类分心证据**：
  - **执行中断（高置信度）**：用户明确点了「开始」后切至娱乐类应用。
  - **执行偏离（中 / 低置信度）**：仅在计划时间窗内出现娱乐使用，未明确开始。
  - 无时间且未开始的任务仅统计完成情况；历史补打不作为真实执行时刻。
- **1 秒个人状况微打卡**：在现有「今日小记」区增加一行可选状态条：
  - 精力：`低 / 一般 / 好`
  - 特殊情况标签：`生病 · 外出 · 加班 · 睡眠不足 · 临时事务`
  - 结构化独立字段（`energy`、`context_tags`、`reported_at`），同步开关与私人日记分开，帮助 Agent 区分「主动分心」与「客观状态受限」。

### 2.3 隐私分级、跨平台数据契约与未来 iOS 预留

将授权拆成 5 个独立层级：

| 层级 | 默认状态 | 数据范围 |
| :--- | :--- | :--- |
| 极速解锁秒隐 | 沿用现有授权 | 仅解锁瞬间短窗信号 |
| 本地行为统计 | 关闭 | 本机应用使用区间（不出设备） |
| 行为画像同步 | 关闭 | 每日总量、分类、24 小时分布（`1–3 KB/天`） |
| 任务关联同步 | 关闭 | 单任务窗口重叠统计 |
| 个人状态同步 | 关闭 | 精力与用户主动选择的标签 |

> **跨平台快照契约（`schema: 2`）**：引入 `platform` 与 `capabilities` 字段，能力状态区分 `available / unsupported / permission_denied / privacy_disabled / unavailable`，**缺失数据严禁补零**。未来 iOS 受限于 `DeviceActivityReport` 沙箱时，可通过「任务 + WidgetKit / Live Activities + 微打卡 + Focus Filter 专注上下文」无缝接入同一套电脑端 Agent 工具。

```json
{
  "schema": 2,
  "space_id": "random-space-id",
  "device_id": "random-device-id",
  "platform": "android",
  "timezone": "Asia/Shanghai",
  "capabilities": {
    "tasks": "read_write",
    "checkin": "available",
    "usage_categories": "available",
    "task_windows": "available",
    "focus_context": "unavailable",
    "lockscreen": "overlay"
  },
  "date": "2026-12-30",
  "as_of": "2026-12-30T21:00:00+08:00",
  "rev": 3,
  "final": false,
  "usage": {
    "active_min": 186,
    "screen_on_count": 62,
    "unlock_count": 43,
    "sessions": 51,
    "longest_session_min": 38,
    "overlap_min": 6,
    "hourly_min": [0,0,0,0,0,0,0,5,12,8,6,9,22,8,10,7,6,9,10,12,24,22,12,4],
    "categories_min": {
      "study": 36,
      "work": 22,
      "communication": 41,
      "entertainment": 58,
      "utility": 17,
      "unknown": 12
    }
  },
  "tasks": { "planned": 8, "completed": 6, "postponed": 1 },
  "windows": [
    {
      "task_id": "task-uuid",
      "source": "manual",
      "duration_min": 60,
      "entertainment_min": 12,
      "support_min": 15,
      "unknown_min": 8,
      "switches": 5,
      "confidence": "high"
    }
  ],
  "self": { "energy": 2, "tags": ["outdoor"] },
  "quality": { "coverage": 0.96, "gap_min": 15, "algorithm": 1 }
}
```

*(示例为设计数据，`windows` 与 `self` 按隐私授权整段省略；原始点击与事件流永不上云。)*

### 2.4 去 OPPO 绑定与多品牌 Android 通用化

源码复核确认项目**无任何 OPPO 私有 SDK 依赖**（日历已使用标准 `CalendarContract`）。通用化改造包括：

- **清理硬编码**：移除文案中的 OPPO / ColorOS 限定、重命名 `updateColorOsBanner()` / `colorOsTipDismissed`（兼容旧偏好键）、替换写死的 `oppo-find-x8s` 设备 ID 为随机持久化 `device_id`、移除 CLI 中指向作者私人仓库的默认值。
- **轻量 `DeviceProfile`**：以运行时能力检测为主，覆盖小米 HyperOS、vivo OriginOS、三星 One UI、Pixel / AOSP、支持 APK 的华为设备与 OPPO ColorOS（原生纯血鸿蒙另列为协议兼容端）。
- **自适应锁屏布局**：用 Android 11+ `WindowMetrics` + `WindowInsets` 替换固定经验偏移（`98dp / 186dp / 39%`），按「顶部安全区 → 底部保护线」可用高度比例计算，并保留一次性的多通知密度预览校准；空间不足时自动切紧凑态。
- **权限与解锁降级**：权限跳转统一按「专属设置页 → 应用详情 → 系统设置 → 文字说明」降级；提供解锁加速兼容开关，方便不同 ROM 按需回退。

### 2.5 降低 Agent 连接门槛（零 GitHub 架构）

```text
Android / 未来 iOS
        │
   统一业务协议（含 space_id 隔离）
        │
    SyncEngine
        │
   SyncTransport（可插拔适配器）
   ├─ Relay（默认主推：免账号 E2EE 轻量云中继）
   ├─ GitHub（保留给现有 / 极客用户）
   ├─ LAN（后续可选：局域网本地隐私模式）
   └─ WebDAV（后续可选：NAS 用户）
        │
  电脑端共享业务核心
   ├─ CLI
   └─ 标准本地 stdio MCP Server（Agent 原生直调）
```

- **同步文件按写权拆分**（解决单文件并发与体积增长问题）：
  - `sync/head.jsonl`：任务与打卡操作日志（立即补齐 `>1 MB` 编码/空内容完整性校验，防止异常响应覆盖旧日志）。
  - `sync/daily/YYYY-MM-DD.json`：手机单向写入的每日脱敏快照，同日覆盖、无并发冲突。
  - `sync/proposals/<proposal-id>.json`：Agent 写入的计划调整提案（含 `base_task_rev`、`source_snapshot_rev`、`reason`、`changes`、`expires_at`），手机端事务校验通过后经用户确认落地。
  - 数据库 Outbox / 已应用表与 CLI 幂等缓存统一补齐 **`space_id` 空间隔离**，切换同步通道或换配对不串数据。
- **默认主方案：免账号 E2EE 轻量云中继（Relay）**：
  - 电脑端通过一键工具 / MCP 生成一次性二维码 + **6 位短码**。
  - 手机端优先使用**系统相机扫码唤起** + **手输 6 位短码**（零相机 SDK / ML Kit 体积增量，保住 ~1.5 MB）。
  - 双方终端本地使用 AES-256-GCM 端到端加密，中继仅盲存密文与路由元数据，**部署者也无法查看用户内容**；长期密钥不进入 AI 对话上下文。
  - 后端遵循可替换 HTTP API：原型可用 Cloudflare Workers + D1（生产绑定自定义域名以保障国内连通性）或轻量 VPS + SQLite 单文件部署。
- **为什么不以 LAN 直连作为默认方案**：校园网 / 公司 Wi-Fi AP 隔离、防火墙、IP 变动、电脑休眠和外出 5G 断联会导致普通用户频繁同步失败；LAN 更适合作为进阶本地隐私备选。

---

## 三、四阶段演进路线图

| 阶段 | 核心交付 | 验收重点 |
| :--- | :--- | :--- |
| **`v2.3.4`** | 通过统一 `LockDisplayCoordinator` 修复「关闭锁屏显示」总开关 Bug（覆盖玻璃卡片、8 秒预览、守护服务、全屏页、通知与提示横幅）；清理 OPPO 专属文案与示例任务；补齐解回自身 `MainActivity` 同享 `~40 ms` 秒隐并收敛正式版调试日志 | 关闭后无浮窗 / 无守护通知 / 无误导横幅，重开无痕恢复 |
| **`v2.4.0`** | 轻量 `DeviceProfile` 与自适应锁屏避让、随机 `device_id`、`space_id` 隔离、`SyncTransport` 抽象、原生 `UsageEvents` 离线聚合、5 级隐私开关与屏蔽名单、1 秒精力微打卡、`plan_snapshot`、`schema: 2` 每日快照与 `>1 MB` 同步完整性保护（保留 GitHub 并扩展 CLI `pull --include-usage --include-state`） | 离线可采集、跨日可恢复、原始区间不上云 |
| **`v2.4.x`** | 免账号 E2EE 轻量 Relay 内测、6 位短码 / 系统相机扫码配对、电脑端一键配对工具与标准 `stdio` MCP Server（`get_day` / `get_usage` / `create_task` / `propose_plan` / `write_summary`） | 两端就绪后 30 秒内完成加密配对与双向同步 |
| **`v3.0`** | 可选任务时长 / `goal_id` / 轻量「开始」锚点、任务窗口分心证据与置信度、CLI 扩展 `patch-task / reschedule / split-task / reorder / propose-plan`、手机端一键接受/拒绝提案、轻量原生提醒 / 闹钟联动 | 可解释计划偏离并安全应用用户确认的动态调整 |
| **后续按需** | LAN 直连、WebDAV 适配器、自托管 Relay、iOS 客户端（WidgetKit / Live Activities / Focus Filter） | 复用同一业务协议与电脑端 Agent 工具 |

---

## 四、待真机与线上实测验证清单

- 不同品牌 Android（HyperOS / OriginOS / One UI / Pixel / ColorOS）的锁屏安全区避让、后台保活与无障碍重连表现。
- ColorOS 15/16 及其他 ROM 上 `UsageEvents` 的实际保留天数、分屏事件序列与国产应用分类覆盖率。
- 自定义域名下 E2EE Relay 的国内网络可达性、配对成功率与异常重试。
- 每次迭代保持 APK 体积、内存占用、锁屏秒隐耗时（`30–54 ms` 基线）与后台耗电回归测试。
