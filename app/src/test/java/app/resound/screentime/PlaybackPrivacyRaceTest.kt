package app.resound.screentime

import android.app.Application
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.data.testSql
import app.resound.privacy.RoomPrivacyActions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import org.robolectric.annotation.SQLiteMode
import java.io.File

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

/** 播放心跳/切歌与隐私删除交错：已遗忘区间不得被迟到的写入恢复（issue #17）。 */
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

    private fun openRow(title: String?, fromAt: Long, lastSeenAt: Long) = PlaybackRow(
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

    @Test
    fun heartbeatCannotExtendAnOpenRowEndingAtTheForgetStart() = runBlocking {
        val dao = db.screenTime()
        dao.insertPlayback(openRow("原节目", fromAt = 0, lastSeenAt = 80))
        dao.insertPlayback(openRow("上次心跳早于起点", fromAt = 0, lastSeenAt = 70).copy(sessionKey = "earlier"))
        val gate = PrivacyRaceDao(dao)
        val recorder = PlaybackRecorder(gate, settings(), { emptyMap() })
        val heartbeat = async { recorder.heartbeat("k", 125) }
        gate.snapshotRead.await()
        RoomPrivacyActions(db, now = { 100 }).deleteRange(80, 100)
        val sealedAt = dao.playbacksOverlapping(0, 80).associate { it.sessionKey to it.untilAt }
        gate.privacyCommitted.complete(Unit)
        heartbeat.await()
        val queries = PlaybackQueries(dao)
        assertTrue(queries.overlapping(80, 100).isEmpty())
        recorder.disconnected(130)
        assertTrue(queries.overlapping(80, 100).isEmpty())
        assertEquals(mapOf("原节目" to 80L, "上次心跳早于起点" to 70L), queries.overlapping(0, 80).associate { it.title to it.until })
        assertEquals(mapOf("k" to 80L, "earlier" to 70L), sealedAt)
    }

    @Test
    fun titleChangeSampledInsideForgottenRangeCannotOpenAfterReadingOldRow() = runBlocking {
        val dao = db.screenTime()
        dao.insertPlayback(openRow("旧节目", fromAt = 0, lastSeenAt = 85))
        val gate = PrivacyRaceDao(dao)
        val delayed = PlaybackRecorder(gate, settings(), { emptyMap() })
        val change = async { delayed.changed("k", "a", "被遗忘的节目", null, true, 90) }
        gate.snapshotRead.await()
        RoomPrivacyActions(db, now = { 100 }).deleteRange(80, 100)
        gate.privacyCommitted.complete(Unit)
        change.await()
        val recorder = PlaybackRecorder(dao, settings(), { emptyMap() })
        recorder.heartbeat("k", 125)
        val queries = PlaybackQueries(dao)
        assertTrue(queries.overlapping(80, 100).isEmpty())
        assertNull(dao.openPlayback("k"))
        assertEquals("旧节目", queries.overlapping(0, 80).single().title)
        recorder.changed("k", "a", "边界节目", null, true, 100)
        recorder.changed("k", "a", "新节目", null, true, 105)
        recorder.heartbeat("k", 125)
        assertEquals(listOf(100L to 105L, 105L to 125L), queries.overlapping(80, 126).map { it.from to it.until })
    }

    @Test
    fun titleFillAfterPrivacySealReopensOnlyAtOrAfterTheRightBoundary() = runBlocking {
        val dao = db.screenTime()
        val delayedRecorders = listOf(90L, 100L, 105L).associateWith { at ->
            dao.insertPlayback(openRow(null, fromAt = 0, lastSeenAt = 85).copy(sessionKey = at.toString()))
            val gate = PrivacyRaceDao(dao)
            gate to PlaybackRecorder(gate, settings(), { emptyMap() })
        }
        val changes = delayedRecorders.map { (at, pair) ->
            async { pair.second.changed(at.toString(), "a", "新标题", null, true, at) }
        }
        for ((gate, _) in delayedRecorders.values) gate.snapshotRead.await()
        RoomPrivacyActions(db, now = { 100 }).deleteRange(80, 100)
        for ((gate, _) in delayedRecorders.values) gate.privacyCommitted.complete(Unit)
        for (change in changes) change.await()
        // 在心跳可能把违规写入封成零长度行之前，确认区间内样本没有成功开行。
        assertNull(dao.openPlayback("90"))
        for ((at, pair) in delayedRecorders) pair.second.heartbeat(at.toString(), 125)

        val queries = PlaybackQueries(dao)
        assertTrue(queries.overlapping(80, 100).isEmpty())
        assertEquals(
            listOf(Triple("新标题", 100L, 125L), Triple("新标题", 105L, 125L)),
            queries.overlapping(100, 126).map { Triple(it.title, it.from, it.until) },
        )
    }

    /** 时钟回拨：补标题回调早于当前行起点时，条件更新落空不得误判旧行已封口而开出第二条进行中行。 */
    @Test
    fun titleFillCallbackEarlierThanOpenRowStartDoesNotOpenASecondRow() = runBlocking {
        val dao = db.screenTime()
        val recorder = PlaybackRecorder(dao, settings(), { emptyMap() })
        recorder.changed("k", "a", null, null, true, 100)
        recorder.changed("k", "a", "Title", null, true, 90)
        recorder.heartbeat("k", 125)
        val rows = PlaybackQueries(dao).overlapping(80, 126)
        assertEquals(listOf(100L to 125L), rows.map { it.from to it.until })
        assertNull(rows.single().title)
        assertEquals("k", dao.openPlayback("k")?.sessionKey)
    }

    @Test
    fun playingCallbackCannotOpenWhenForgetCommittedBeforeReading() = runBlocking {
        val dao = db.screenTime()
        RoomPrivacyActions(db, now = { 100 }).deleteRange(80, 100)
        val recorder = PlaybackRecorder(dao, settings(), { emptyMap() })
        recorder.changed("k", "a", "左边界", null, true, 80)
        recorder.changed("k", "a", "区间内", null, true, 90)
        recorder.heartbeat("k", 125)
        assertTrue(PlaybackQueries(dao).overlapping(80, 100).isEmpty())
        assertNull(dao.openPlayback("k"))
    }

    @Test
    fun delayedOpeningBeforeTheRangeCannotLaterCrossIt() = runBlocking {
        val dao = db.screenTime()
        dao.forgetPlayback(80, 100)
        val recorder = PlaybackRecorder(dao, settings(), { emptyMap() })
        recorder.changed("k", "a", "旧节目", null, true, 70)
        recorder.heartbeat("k", 75)
        recorder.heartbeat("k", 125)
        val queries = PlaybackQueries(dao)
        assertTrue(queries.overlapping(80, 100).isEmpty())
        assertEquals(75L, queries.overlapping(70, 80).single().until)
        assertNull(dao.openPlayback("k"))
    }

    @Test
    fun deleteAllErasesRowsButOnlyBlocksSamplesBeforeItsClock() = runBlocking {
        val dao = db.screenTime()
        dao.insertPlayback(openRow("全删前在库的播放", fromAt = 110, lastSeenAt = 120))
        RoomPrivacyActions(db, now = { 100 }).deleteAll()
        val queries = PlaybackQueries(dao)
        assertTrue(queries.overlapping(0, 150).isEmpty())
        val recorder = PlaybackRecorder(dao, settings(), { emptyMap() })
        recorder.changed("k", "a", "迟到节目", null, true, 90)
        recorder.heartbeat("k", 110)
        assertTrue(queries.overlapping(80, 100).isEmpty())
        recorder.changed("k", "a", "全删后节目", null, true, 100)
        recorder.heartbeat("k", 125)
        val row = queries.overlapping(0, 150).single()
        assertEquals("全删后节目", row.title)
        assertEquals(100L to 125L, row.from to row.until)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PlaybackForgottenRangeMigrationTest {
    @Test
    fun migrate38PreservesPlaybackAndPersistsTheForgetBarrierAcrossReopen() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "playback-forgotten-migration.db"
        context.deleteDatabase(name)
        val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/38.json").readText())
            .getJSONObject("database")
        context.openOrCreateDatabase(name, 0, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                fun sql(key: JSONObject) = key.getString("createSql").replace("\u0024{TABLE_NAME}", entity.getString("tableName"))
                old.execSQL(sql(entity))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) old.execSQL(sql(indices.getJSONObject(j)))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO playback_rows (id, sessionKey, pkg, name, title, fromAt, untilAt, lastSeenAt) VALUES (17, 'old', 'a', 'app', '节目', 0, NULL, 85)")
            old.version = 38
        }
        fun open() = Room.databaseBuilder(context, CaptureDatabase::class.java, name)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries()
            .addMigrations(*CaptureDatabase.MIGRATIONS).build()
        try {
            val migrated = open()
            try {
                assertEquals(CaptureDatabase.VERSION, migrated.testSql.version)
                val row = migrated.screenTime().openPlayback("old")
                assertEquals(17L, row?.id)
                assertEquals(85L, row?.lastSeenAt)
                assertEquals("节目", row?.title)
                migrated.screenTime().forgetPlayback(80, 100)
            } finally { migrated.close() }
            val reopened = open()
            try {
                val dao = reopened.screenTime()
                val row = PlaybackRow(sessionKey = "k", pkg = "a", name = "app", title = "迟到节目", subtitle = null,
                    fromAt = 90, untilAt = null, lastSeenAt = 90)
                dao.insertPlayback(row)
                dao.touchOpenPlayback("k", 125)
                val queries = PlaybackQueries(dao)
                assertTrue(queries.overlapping(80, 100).isEmpty())
                assertEquals(80L, queries.overlapping(0, 80).single().until)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name) }
    }
}
