- [x] M-alarm-1: 强杀进程后阶段闹钟冷启被 Android 12+ 拦截，计时不再推进

**变更类型：** corrective
**优先级：** P1
**Owner：** agent
**影响面：** 模块：[service/AlarmManagerDeadlineScheduler、service/TimerService、AndroidManifest]；需求条目：无（缺陷登记）；ADR：无
**回归范围：** 模块回归（闹钟冷启复现脚本 B5、Service 生命周期、进程死亡恢复）+ 全量单测/detekt/lint/assemble
**版本线：** refactor/architecture（本卡基于该分支，修复独立 commit；未合 main）

## 目标
进程被强杀后，到点的阶段闹钟能拉起应用并把计时推进到下一阶段/完成，全程不需要用户打开 UI。

## 来源
- 变更来源：重构期真机测试发现的既有缺陷（B4 旧包同样复现，非本次重构引入）。logcat 证据：闹钟到点时系统拦截 `PendingIntent.getService` 对 TimerService 的冷启，`Background start not allowed: ... Intent { ... act=com.looptimer.action.DEADLINE_REACHED }`（Android 12+ 后台服务启动限制）。
- 关联需求/设计：无

## 验收标准
- [x] 复现：旧实现（getService 直启 Service）在强杀进程后，闹钟到点无法冷启，logcat 出现 Background start not allowed（修复前留证，已抓到系统日志原文）
- [x] 修复后：同场景不打开 UI，进程被闹钟冷启（新 pid≠旧 pid），计时自动推进到完成，阶段/完成通知发出（静音 8/8、响铃 8/8）
- [x] 响铃边界冷启首次即以 mediaPlayback(2) 定型，3s Fixed 自动停铃退前台无 FGS 超时/ANR（消除 forever 长响铃被 shortService 3 分钟超时杀掉的隐患）
- [x] 进程存活时前台/后台行为不回归（生命周期 9/9）；SIGKILL 后重启恢复偏差 ≤1s（4/4）
- [x] 单测 75/detekt/lint/assemble 全绿；connectedDebugAndroidTest 4/4（注：需 pm clear 后干净跑，真机注入脚本会污染默认配置断言）
- [x] CHANGELOG 随动

## 技术要点
- 根因：`AlarmManagerDeadlineScheduler.firePendingIntent()` 用 `PendingIntent.getService` 直接投递 TimerService。进程存活时是普通 startService 没问题；进程死亡后闹钟触发属于后台启动 context，Android 12+（API 31+）禁止后台启动 Service，PendingIntent 直接被系统丢弃。
- 方案演进（真机取证驱动，两版）：
  1. 先做 receiver 版：getBroadcast→DeadlineReceiver→startForegroundService，Service 先以 shortService 履约再 re-type mediaPlayback。dumpsys 真机证据 `isShortFgs=true types=00000800 startForegroundCount=2` 证明后台不允许 short FGS 改型，长/forever 响铃会在约 3 分钟被超时杀掉；且 receiver→service 跳转有被 OOM killer 打断风险（DeskClock 注释）。弃用。
  2. 最终版（DeskClock 同款）：闹钟直接 `PendingIntent.getForegroundService` 投递给 Service。精确闹钟 setAlarmClock 是后台 FGS 启动的明文豁免（dumpsys `allowStartForeground=ALARM_MANAGER_ALARM_CLOCK` 证实），无跳转、无 re-type。
- FGS 类型首次定型：DEADLINE 进 onStartCommand 时按 `controller.config.alarm.isEnabled` 选择——响铃边界 startForeground(mediaPlayback)（该类型无运行时前置条件、可撑过 3 分钟），静音边界 startForeground(shortService) 并在同步推进后立即 leaveForeground 毫秒级退前台。加 onTimeout 安全网（Android 14+ shortService 残留时 stopSelf）。
- 冷启订阅顺序（修真实隐患）：onCreate 内先启动 events 收集器（Main.immediate 同步订阅，SharedFlow 无 replay 防丢响铃/通知事件），再 restoreRunInProgress()（过期边界会同步推进并发事件），最后启动 state 收集器——避免其初始 IDLE 发射在 restore 读快照前 persist(IDLE)→clear 掉待恢复快照。
- 关键文件：service/AlarmManagerDeadlineScheduler.kt（getForegroundService）、service/TimerService.kt（promoteForDeadlineDispatch(rings)/订阅顺序/onTimeout）、AndroidManifest.xml（Service 类型 mediaPlayback|shortService）。DeadlineReceiver 版已弃用移回收站。

## 产出物
- 代码：AlarmManagerDeadlineScheduler.kt、TimerService.kt、AndroidManifest.xml（commit 待提交）
- 测试：scratch 真机脚本 looptimer_alarm_coldstart_repro.py（静音 8/8）、looptimer_alarm_ring_coldstart.py（响铃 8/8）、looptimer_restore_debug.py（恢复 4/4）、looptimer_b5_lifecycle.py（9/9）；connectedDebugAndroidTest 4/4；单测 75 全绿
- 文档：CHANGELOG.md（Fixed 条目）、本变更卡
- 发布：不发布（等用户发话）

## 备注
- 裁剪跳过项：不补 requirements（缺陷登记即可）；不立 ADR（沿用既有 AlarmManager+FGS 架构，无新选型）。
- 发布纪律：不合 main / 不 push / 不发版，等用户明确发话。
