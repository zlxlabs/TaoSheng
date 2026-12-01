package app.resound.screentime

import android.app.Application
import androidx.room.Room
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 在 recorder 读取快照后挂起，等隐私删除事务提交再放行：固定交错顺序（不靠 sleep）复现「读快照 → 删除提交 → 继续写」窗口。 */
private class PrivacyRaceDao(private val real: ScreenTimeDao) : ScreenTimeDao by real {
    val snapshotRead = CompletableDeferred<Unit>()
    val privacyCommitted = CompletableDeferred<Unit>()

    override suspend fun openPlayback(sessionKey: String): PlaybackRow? {
        val row = real.openPlayback(sessionKey)
        snapshotRead.complete(Unit)
        privacyCommitted.await()
        return row
    }
}

/** 播放心跳/切歌与隐私删除交错：已删除区间不得被整行写回复活（issue #17）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class PlaybackPrivacyRaceTest {
    private lateinit var db: CaptureDatabase

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CaptureDatabase::class.java)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver())
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun close() { db.close() }

    private fun settings() = PlaybackTitleSettings(
        readBoolean = { _, _ -> true }, saveBoolean = { _, _ -> true },
        readLong = { _, def -> def }, saveLong = { _, _ -> true }, now = { 0L },
    )

    private fun openRow(title: String, fromAt: Long, lastSeenAt: Long) = PlaybackRow(
        sessionKey = "k", pkg = "a", name = "a", title = title, subtitle = null,
        fromAt = fromAt, untilAt = null, lastSeenAt = lastSeenAt,
    )

    /** 心跳路径：快照读出后「忘记最近一段时间」提交，心跳继续写不得复活已删区间，行收尾在隐私边界。 */
    @Test
    fun heartbeatDoesNotResurrectForgottenInterval() = runBlocking {
        val t0 = 1_000_000_000_000L
        db.screenTime().insertPlayback(openRow("秘密电台", fromAt = t0, lastSeenAt = t0 + 20_000))
        val gate = PrivacyRaceDao(db.screenTime())
        val recorder = PlaybackRecorder(gate, settings(), { emptyMap() })
        val heartbeat = async { recorder.heartbeat("k", t0 + 30_000) }
        gate.snapshotRead.await()
        val from = t0 + 5_000
        val until = t0 + 15_000
        db.screenTime().forgetPlayback(from, until)
        gate.privacyCommitted.complete(Unit)
        heartbeat.await()
        assertTrue(db.screenTime().playbacksOverlapping(from, until).isEmpty())
        val row = db.screenTime().playbacksOverlapping(0, until).single()
        assertEquals(from, row.untilAt)
        assertEquals(from, row.lastSeenAt)
    }

    /** changed（切歌）路径：快照读出后隐私删除提交，旧段收尾不得写回删除前区间，新段从切歌时刻开始。 */
    @Test
    fun titleChangeDoesNotResurrectForgottenInterval() = runBlocking {
        val t0 = 1_000_000_000_000L
        db.screenTime().insertPlayback(openRow("旧节目", fromAt = t0, lastSeenAt = t0 + 20_000))
        val gate = PrivacyRaceDao(db.screenTime())
        val recorder = PlaybackRecorder(gate, settings(), { emptyMap() })
        val change = async { recorder.changed("k", "a", "新节目", null, true, t0 + 30_000) }
        gate.snapshotRead.await()
        val from = t0 + 5_000
        val until = t0 + 15_000
        db.screenTime().forgetPlayback(from, until)
        gate.privacyCommitted.complete(Unit)
        change.await()
        assertTrue(db.screenTime().playbacksOverlapping(from, until).isEmpty())
        val rows = db.screenTime().playbacksOverlapping(0, t0 + 31_000)
        assertEquals(2, rows.size)
        val old = rows.first { it.title == "旧节目" }
        assertEquals(from, old.untilAt)
        assertEquals(from, old.lastSeenAt)
        val new = rows.first { it.title == "新节目" }
        assertEquals(t0 + 30_000, new.fromAt)
        assertNull(new.untilAt)
    }
}
