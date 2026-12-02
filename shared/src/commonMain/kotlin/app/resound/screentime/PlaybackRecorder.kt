package app.resound.screentime

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 媒体会话变化的落库实现。四个方法共用一把 Mutex；「记录播放标题」关闭时全部直接返回、不写库。
 * 断开缺口的 code 为 [GapCode.LISTENER_DISCONNECTED]（listener_disconnected）。
 * 落库失败 fail fast 上抛，由平台采集入口接入 FailureNotes（只记固定位置与异常类型，不记标题和包名）。
 * 对已有行只做定向条件更新，不用内存快照重建已结束/删除的旧段。
 * 补标题命中 0 行时，仅当样本时刻不早于当前行起点才视为旧行已封口，走遗忘区间屏障尝试开新行；
 * 时钟回拨（样本早于行起点）时条件更新落空但旧行仍开放，不得开出第二条进行中行。
 */
class PlaybackRecorder(
    private val dao: ScreenTimeDao,
    private val settings: PlaybackTitleSettings,
    private val appNames: suspend (Set<String>) -> Map<String, String>,
) : PlaybackSink {
    private val gate = Mutex()

    override suspend fun changed(sessionKey: String, pkg: String, title: String?, subtitle: String?, playing: Boolean, at: Long) {
        gate.withLock {
            if (!settings.enabled.value) return@withLock
            dao.closeOpenPlaybacksBefore(settings.enabledAt)
            val cleanTitle = blankToNull(title)
            val cleanSubtitle = blankToNull(subtitle)
            if (!playing) {
                dao.closeOpenPlayback(sessionKey, at)
                return@withLock
            }
            val open = dao.openPlayback(sessionKey)
            when {
                open == null -> openRow(sessionKey, pkg, cleanTitle, cleanSubtitle, at)
                open.title != null && cleanTitle != null && open.title != cleanTitle -> {
                    dao.closeOpenPlayback(sessionKey, at)
                    openRow(sessionKey, pkg, cleanTitle, cleanSubtitle, at)
                }
                open.title == null && cleanTitle != null -> {
                    if (dao.fillOpenPlaybackTitle(sessionKey, cleanTitle, cleanSubtitle, at) == 0 && open.fromAt <= at) {
                        openRow(sessionKey, pkg, cleanTitle, cleanSubtitle, at)
                    }
                }
                else -> dao.touchOpenPlayback(sessionKey, at)
            }
        }
    }

    override suspend fun heartbeat(sessionKey: String, at: Long) {
        gate.withLock {
            if (!settings.enabled.value) return@withLock
            dao.closeOpenPlaybacksBefore(settings.enabledAt)
            if (dao.openPlayback(sessionKey) == null) return@withLock
            dao.touchOpenPlayback(sessionKey, at)
        }
    }

    override suspend fun disconnected(at: Long) {
        gate.withLock {
            if (!settings.enabled.value) return@withLock
            dao.closeOpenPlaybacksBefore(settings.enabledAt)
            dao.closeOpenPlaybacksAtLastSeen()
            dao.recordGap(
                ScreenCoverageGapRow(
                    source = PLAYBACK_SOURCE, fromAt = at, untilAt = Long.MAX_VALUE,
                    code = GapCode.LISTENER_DISCONNECTED,
                ),
            )
        }
    }

    override suspend fun connected(at: Long) {
        gate.withLock {
            if (!settings.enabled.value) return@withLock
            dao.closeOpenPlaybacksBefore(settings.enabledAt)
            val closed = dao.closePlaybackDisconnectGaps(at)
            if (closed == 0) {
                val open = dao.openPlaybacks()
                if (open.isNotEmpty()) {
                    val from = open.maxOf { it.lastSeenAt }
                    if (from < at) {
                        dao.recordGap(
                            ScreenCoverageGapRow(
                                source = PLAYBACK_SOURCE, fromAt = from, untilAt = at,
                                code = GapCode.LISTENER_DISCONNECTED,
                            ),
                        )
                    }
                }
            }
            dao.closeOpenPlaybacksAtLastSeen()
        }
    }

    private suspend fun openRow(sessionKey: String, pkg: String, title: String?, subtitle: String?, at: Long) {
        val name = appNames(setOf(pkg))[pkg] ?: pkg
        dao.insertPlayback(
            PlaybackRow(
                sessionKey = sessionKey, pkg = pkg, name = name, title = title, subtitle = subtitle,
                fromAt = at, untilAt = null, lastSeenAt = at,
            ),
        )
    }

    private fun blankToNull(value: String?): String? {
        val trimmed = value?.trim()
        return if (trimmed.isNullOrEmpty()) null else trimmed
    }
}
