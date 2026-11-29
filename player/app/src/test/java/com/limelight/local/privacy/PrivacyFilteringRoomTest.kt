package com.limelight.local.privacy

import android.app.Application
import androidx.room.Room
import com.limelight.local.library.GuessKind
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.MatchSource
import com.limelight.local.library.MatchState
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.media.Category
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page as MediaPage
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.search.SearchIdleDataBuilder
import com.limelight.local.search.SearchSourceClassifier
import com.limelight.local.wall.Load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Hidden and locked sources drop out of what Home, 媒体库, 搜索 and 继续观看 read, through
 * the `privacy_excluded_sources` table the controller writes and the snapshot it publishes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyFilteringRoomTest {

    private lateinit var app: Application
    private lateinit var db: WallDatabase
    private lateinit var controller: PrivacyController

    private val local = "local"
    private val hiddenShare = "smb:hidden"
    private val lockedShare = "smb:locked"
    private val lockedPlugin = "plugin:jf"
    private val pin = "5791"

    @Before
    fun setUp() = runBlocking<Unit> {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, WallDatabase::class.java)
            .addCallback(WallDatabase.PRIVACY_ON_OPEN)
            .allowMainThreadQueries()
            .build()
        controller = PrivacyController(
            repo = PrivacyRepository(db.privacy(), wallClock = { 1_700_000_000_000L }),
            session = PrivacySession(clock = { 0L }),
            monotonic = { 0L },
            hashDispatcher = Dispatchers.Unconfined,
        )
        controller.load()
        seed()
        assertTrue(controller.createPin(pin))
        controller.setHidden(hiddenShare, true)
        assertTrue(controller.setLocked(lockedShare, true))
        assertTrue(controller.setLocked(lockedPlugin, true))
        controller.lock(LockReason.MANUAL)
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
    }

    private fun title(key: String, added: Long) = TitleEntity(
        titleKey = key,
        kind = TitleKind.MOVIE.name,
        title = key,
        language = "zh-CN",
        provider = "TMDB",
        fetchedAt = 1,
        addedAt = 1,
        lastAddedAt = added,
    )

    private fun file(src: String, id: String, key: String?) = LibraryFileEntity(
        sourceId = src,
        itemId = id,
        folderPath = "/Movies",
        fileName = "$id.mkv",
        sizeBytes = 100,
        modifiedAt = 1,
        parsedTitle = id,
        guessKind = if (key == null) GuessKind.OTHER.name else GuessKind.MOVIE.name,
        titleKey = key,
        matchState = if (key == null) MatchState.OTHER.name else MatchState.MATCHED.name,
        matchSource = if (key == null) MatchSource.NONE.name else MatchSource.TMDB.name,
        confidence = 1f,
        locked = false,
        firstSeenAt = 10,
        lastSeenAt = 10,
    )

    private fun progress(src: String, id: String, at: Long) =
        WatchProgress(src, id, "看到一半 $id", 600_000L, 6_000_000L, at)

    private suspend fun seed() {
        db.titles().upsertAll(
            listOf(
                title("m:visible", 400),
                title("m:hidden", 300),
                title("m:locked", 200),
                title("m:both", 100),
            ),
        )
        db.libraryFiles().upsertAll(
            listOf(
                file(local, "v1", "m:visible"),
                file(hiddenShare, "h1", "m:hidden"),
                file(lockedShare, "l1", "m:locked"),
                file(local, "b-local", "m:both"),
                file(lockedShare, "b-locked", "m:both"),
                file(local, "o-local", null),
                file(lockedShare, "o-locked", null),
                file(hiddenShare, "o-hidden", null),
            ),
        )
        db.progress().upsert(progress(local, "v1", 1_000))
        db.progress().upsert(progress(hiddenShare, "h1", 2_000))
        db.progress().upsert(progress(lockedShare, "l1", 3_000))
        db.progress().upsert(progress(lockedPlugin, "ep-1", 4_000))
    }

    private fun fakeSource(id: String, name: String, kind: SourceKind) = object : MediaSource {
        override val source = Source(id, name, kind, "test")
        override suspend fun home(): List<Shelf> = emptyList()
        override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> = MediaPage(emptyList(), null)
        override suspend fun detail(itemId: String): Item = Item(itemId, ItemKind.VIDEO, itemId)
        override suspend fun playback(itemId: String): PlaybackInfo = PlaybackInfo("file:///x.mp4")
    }

    @Test
    fun homeRowsSkipHiddenAndLockedSources() = runBlocking {
        assertEquals(listOf("m:visible", "m:both"), db.titles().queryHomeRecentTitles(10).map { it.titleKey })
        assertEquals(listOf("o-local"), db.libraryFiles().queryHomeOtherVideos(10).map { it.itemId })
        assertEquals(
            setOf("m:visible", "m:both"),
            db.titles().listExistingRecentTitleKeys(listOf("m:visible", "m:hidden", "m:locked", "m:both")).toSet(),
        )

        controller.check(pin, unlockOnSuccess = true)
        assertEquals(listOf("m:visible", "m:locked", "m:both"), db.titles().queryHomeRecentTitles(10).map { it.titleKey })
        assertEquals(setOf("o-local", "o-locked"), db.libraryFiles().queryHomeOtherVideos(10).map { it.itemId }.toSet())
    }

    @Test
    fun libraryGridsCountsAndDetailVersionsSkipThem() = runBlocking {
        assertEquals(listOf("m:visible", "m:both"), db.titles().observeAllActive().first().map { it.titleKey })
        assertEquals(2, db.titles().observeActiveTitleCount(TitleKind.MOVIE.name, null).first())
        assertEquals(0, db.titles().observeActiveTitleCount(TitleKind.MOVIE.name, lockedShare).first())
        assertEquals(
            setOf(local),
            db.titles().observeActiveTitleCountsBySource(TitleKind.MOVIE.name).first().map { it.sourceId }.toSet(),
        )
        // A work with a copy on a locked share still shows, with only the copy that may be seen
        assertEquals(listOf("b-local"), db.libraryFiles().observeActiveByTitleKey("m:both").first().map { it.itemId })
        assertEquals(
            setOf("v1", "b-local"),
            db.libraryFiles().listActiveByTitleKeys(listOf("m:visible", "m:hidden", "m:locked", "m:both")).map { it.itemId }.toSet(),
        )
        assertEquals(3, db.libraryFiles().observeStats().first().total)
        assertTrue(db.libraryFiles().observeAllActive().first().all { it.sourceId == local })
    }

    @Test
    fun continueWatchingSkipsThem() = runBlocking {
        assertEquals(listOf(local), db.progress().listRecent(10).map { it.sourceId })
        assertEquals(listOf(local), db.progress().recent(10).first().map { it.sourceId })
        assertTrue(db.progress().observeForTitle("m:locked").first().isEmpty())

        controller.check(pin, unlockOnSuccess = true)
        assertEquals(listOf(lockedPlugin, lockedShare, local), db.progress().listRecent(10).map { it.sourceId })
    }

    @Test
    fun roomFlowsFollowTheSessionWithoutResubscribing() = runBlocking {
        val recent = db.progress().recent(10)
        assertEquals(listOf(local), recent.first().map { it.sourceId })
        controller.check(pin, unlockOnSuccess = true)
        withTimeout(5_000) { recent.first { rows -> rows.any { it.sourceId == lockedShare } } }
        controller.lock(LockReason.IDLE)
        withTimeout(5_000) { recent.first { rows -> rows.map { it.sourceId } == listOf(local) } }
        // The hidden one never comes back while hidden
        assertTrue(db.progress().listRecent(10).none { it.sourceId == hiddenShare })
    }

    @Test
    fun searchOnlySeesTheShownSources() = runBlocking {
        val all = listOf(
            fakeSource(local, "本机", SourceKind.LOCAL),
            fakeSource(hiddenShare, "隐藏的共享", SourceKind.SMB),
            fakeSource(lockedShare, "上锁的共享", SourceKind.SMB),
            fakeSource("webdav", "Mac", SourceKind.WEBDAV),
        )
        val shown = controller.state.value.shownOnly(all) { it.source.id }
        assertEquals(listOf(local, "webdav"), shown.map { it.source.id })

        // Shelves still cached for a source that just dropped out are not searched
        val shelves = mapOf(
            local to Load.Ready(listOf(Shelf(Category("all", "全部"), listOf(Item("v1", ItemKind.VIDEO, "流浪地球"))))),
            lockedShare to Load.Ready(listOf(Shelf(Category("all", "全部"), listOf(Item("l1", ItemKind.VIDEO, "私人片"))))),
        )
        val recent = SearchIdleDataBuilder.buildRecentWatched(db.progress().listRecent(50), shown, shelves)
        assertEquals(listOf(local), recent.map { it.source.source.id })
        val catalog = SearchIdleDataBuilder.buildLocalCatalog(shown, shelves, recent)
        assertEquals(setOf("v1"), catalog.map { it.item.id }.toSet())

        val partition = SearchSourceClassifier.partition(shown, emptyList(), shelves, "插件")
        assertEquals(listOf("本机", "Mac"), partition.nonSearchableNames)
        assertTrue(partition.searchable.isEmpty())
    }
}
