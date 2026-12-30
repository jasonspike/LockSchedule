# Changelog

本项目采用 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 风格记录每个版本的变更，版本号遵循语义化版本（`MAJOR.MINOR.PATCH`）。

## [2.2.1] - 2026-12-30

### Fixed
- 修复无障碍锁屏服务在 Android 14/15/16（ColorOS）下提示「此服务出现故障」的根因：移除模式 A 在后台回调中非法拉起前台服务的逻辑，并将模式 B 的 `startForeground` 升级为 `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)` 配合异常隔离与 `lastLockError` 诊断。

### Added
- **解决与其他应用锁屏通知重叠**：新增可选「智能避让锁屏通知」服务（仅统计其他应用通知数量，不读取标题或正文）——无通知时贴合时钟下方、1 条时自动下移、2 条及以上自动收起为精简胶囊。
- **一键折叠/展开胶囊**：点击玻璃卡片标题即可随时切换精简胶囊（`今日 · 剩 N 项`）与完整卡片，无需额外权限也防遮挡。
- 卡片垂直位置滑块范围扩展至 `18%–62%`。
- GitHub Releases 与应用内更新弹窗现已自动从 `CHANGELOG.md` 读取对应版本说明。

## [2.2.0] - 2026-12-30

### Added
- SQLite DB v2 → v3 无损迁移，新增 `sort_order` 字段（同步至云端 `task.patch`）。
- 应用内未完成日程支持拖动手柄/长按上下自由排序，进度卡右下角新增 `添加顺序 ⇄ 按时间排序` 快捷切换（与锁屏卡片顺序一致）。
- 新建/编辑日程弹窗新增 `09:00` / `14:00` / `20:00` 快捷时间预设。
- 锁屏磨砂玻璃卡片新增不透明度滑块（35%–92%）、2.5dp 极细薄荷绿进度线、全完成提示文案及三态诊断（权限/服务/浮窗）。
- 新增可选的后台强守护开关与 `MY_PACKAGE_REPLACED` 更新后自动恢复。

### Fixed
- 拆分系统亮灭屏/解锁广播（`RECEIVER_EXPORTED`）与内部数据广播（`RECEIVER_NOT_EXPORTED`），配合窗口切换双向校验 `isKeyguardLocked` 与可见态 350ms 看门狗，解决锁屏不显示及解锁后卡片残留问题（兼容人脸解锁停留锁屏场景）。
- 修复经 Codex Plus 独立代码审核发现的 8 处隐患：亮屏重试被误取消、跨行拖动 `Collections.swap` 数据错位、排序槽位碰撞、临时抑制无法恢复、守护服务启停同步、`clearView` 滑动/拖动串扰、已勾选任务可拖动、进度线残留。

## [2.1.0] - 2026-12-30

### Added
- 新增 **原生锁屏玻璃卡片**（`TYPE_ACCESSIBILITY_OVERLAY`），不遮挡 ColorOS 时钟与屏下指纹，支持深/浅磨砂质感、垂直位置调节、5 秒实时预览、横滑收起、来电/闹钟/相机/密码界面自动退让。
- 新增可选 **专属毛玻璃锁屏页**（壁纸穿透 + 大时钟 + 居中玻璃卡片 + 底部解锁）。
- 新增 ColorOS 权限体检与一键跳转引导页。

## [2.0.0] - 2026-12-30

### Added
- 新增 **Agent 双向云同步**（私有 GitHub 数据仓库追加式 JSONL 日志 + SHA 乐观锁 + 幂等 `op_id` + Keystore AES-256-GCM 加密 PAT + `JobScheduler` 低功耗调度）。
- 新增日期切换与永久历史记录浏览（SQLite v1 → v2 无损迁移，引入永久 UUID `sync_id` 与生效区间 `[start_date, end_date_exclusive)`，取消 30 天清理），锁屏严格隔离真实今天。
- 新增每日小记（`user_note`）与 Agent 复盘总结（`agent_summary`）双字段分离功能。
- 新增 `.agents/skills/lockschedule/` 共用 Skill 与零依赖 Python CLI，供 Antigravity 与 Codex 直接调用。

## [1.2.0] - 2026-12-29

### Added
- 新增应用内自动更新（GitHub Releases `latest.json` + 流式下载 + SHA-256 校验 + 自动拉起安装器 + 可选镜像前缀）。
- 切换为公开分发仓库 `jasonspike/LockSchedule`，签名密钥加密存入 GitHub Secrets。

## [1.1.0] - 2026-12-29

### Added
- 结合 OPPO Find X8s 真机反馈与 Codex Plus 评审：应用内勾选改为「本次停留原位完成，下次进入归类」，消除跳底与水波纹残留。
- 锁屏折叠态通知支持直接打卡第一条待办（带 600ms 防连点保护），展开态精简为每页 4 行，隐私解除需跳转解锁，增加跨天日期校验防误勾。
- 修复进度卡「今日已全部完成」孤字换行与单行任务文字偏上问题；新增单次任务「顺延到明天」、连续滑删批量撤销、通知频道健康状态。

## [1.0.0] - 2026-12-29

### Added
- 首个可用版本：锁屏可勾选通知卡片（划掉沉底、全完成自动隐藏、超 5 条翻页、一键隐私遮蔽）、本地待办与每日重复习惯、可选只读同步 OPPO 系统日历、深浅色自适应。
