# 261201 缺陷分诊（TaoSheng）

主脑：Claude Code（小仓合集 5 分诊会话，12-01）。合集主分诊文件（跨仓根因归并、双顾问裁决、合集滚动队列）在 zlxlabs/podcast-insights `docs/sessions/261201-issue-triage/triage.md`。风险档 internal（用户 12-01 裁决，本 PR 补 `AGENTS.md` 声明），手工部署：全绿即合并，发版先问用户。

## 一、范围与核实

范围：open 且标 `bug`：#18；未标签候选 #17（核实为缺陷、已补 `bug` 标签纳入）、#14（复审遗留意见）。#16 需真机不纳入。
核实：只读卡 dlg-20261201-072553-924d86，基线 `0b527467`（= origin/main）。本地 Gradle 在只读快照内不可建，结论用静态证据链 + CI 记录定案。

| issue | 子条目 | 一句话 | 判定 | 根因组 |
|---|---|---|---|---|
| #18 | 1 | 流式期间消息用内存负 id，点「确认」落库后用旧 id 查不到，静默丢弃 | 仍成立 | X6 身份未持久化 |
| #18 | 2 | 提问只在回答结束时随 saveExchange 落库，流式窗口内进程被杀则输入丢失 | 仍成立 | X6 |
| #17 | 1 | 播放心跳/切歌在私有 Mutex 内读整行快照 `@Update` 全列写回，与隐私删除事务互不加锁，已删区间复活 | 仍成立 → 纳入 | X3c 读改写丢更新 |
| #17 | 2 | 查询直接读行，无第二道防线 | 随 17-1 根治 | — |
| #14 | 1-6、8-11 | 复审意见 10 条 | **不成立**（已在 #14 逐条评论反证：CI 双绿、零残留引用、已有防护） | — |
| #14 | 7、12、13 | 长查询 take(8) 静默截断、等值边界无测试、截图测试零断言 | 低危改进 → **不纳入**，#14 保留为改进跟踪 | — |

## 二、分批（滚动队列；按文件不重叠）

| 卡 | 覆盖 | 文件 | 依赖 | 验收判据 |
|---|---|---|---|---|
| TS-1 播放侧定向更新（**ready 待用户网页合并 PR #23 → `12a79f5a0381`，取代 #20/#21/#22；原生 Codex r7 PASS 0 P1 + 本地全量 Gradle 112 tasks 全绿 + `check_shared` 通过**；因 GitHub Actions 自 11-16 起未对本仓 PR 触发检查被 `merge_gate` 拦截，需用户网页合入并关闭 #17） | #17 | `shared/.../screentime/PlaybackRecorder.kt`、`ScreenTimeDao.kt`、`CaptureDatabase.kt`、`DayVolumeRows.kt`、交错与备份往返测试 | 无 | 遗忘区间持久化 + Room v39 迁移 + `global` 分卷备份 + 时钟回拨守卫，固定交错与恢复往返全绿 |
| TS-2 Ask 先落库占位 | #18 | `shared/.../ask/AskStoreRepository.kt`（`AskContract.kt` 若需改签名先按仓约定交负责人确认） | 无 | 流式开始前提问已在库、消息 id 稳定；流式中确认生效 |

编译约束：派发单元内存 8G，gradlew 一律 `flock $HOME/.cache/build-locks/taosheng-gradle.lock ./gradlew --no-daemon --max-workers=1 -Xmx2g ...`。

## 三、双顾问要点（全文见合集主文件第五节）

- Codex：#17 隐私删除被撤销应进首批；采纳。
- 两家：#17 与 #18 分卡，#18 是重设计；采纳。
- fable：若心跳合并的是内存累积区间，事务救不了，需删除水位线——要求执行器在报告确认心跳是否只拥有进度列。

## 四、打回明细

| 卡号 | PR | 第几轮 | 打回来源 | 问题类型 | 一句话原因 | 返修方式 |
|---|---|---|---|---|---|---|

## 五、待用户批准

| 事项 | 说明 |
|---|---|
| 网页合并 PR #23（head `12a79f5a03810a324d9012581d2ac07eb770fde5`）并关闭 #17 | PR #23 已通过 Native Codex 终审 PASS（0 P1）与本地全量 Gradle（352 JVM + 1345 Android 全绿）、`mergeStateStatus=CLEAN`；但 GitHub Actions 未触发 PR 检查（close/reopen 仍无 check-runs）导致自动 `merge_gate` 拒绝放行。推荐：由用户在 GitHub 网页直接合并 PR #23 并关闭 #17。 |
| 发版 | 合并后不自动发版；是否发版由用户决定 |

## 六、流程摩擦记录

（收尾时填写。）
