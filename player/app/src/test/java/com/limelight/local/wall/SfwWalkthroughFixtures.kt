package com.limelight.local.wall

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import com.limelight.local.library.GuessKind
import com.limelight.local.library.HomeFavoriteRow
import com.limelight.local.library.HomeLibrarySnapshot
import com.limelight.local.library.HomeRowConfigMerger
import com.limelight.local.library.HomeRowEntity
import com.limelight.local.library.HomeRowIds
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.library.MatchSource
import com.limelight.local.library.MatchState
import com.limelight.local.library.MetaArtCache
import com.limelight.local.library.MetaArtKind
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleEpisodeEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TitlePersonEntity
import com.limelight.local.library.TitlePrefsEntity
import com.limelight.local.library.TitleSeasonEntity
import com.limelight.local.library.TmdbProvider
import com.limelight.local.library.UpNextCardKind
import com.limelight.local.library.UpNextEntry
import com.limelight.local.media.ActionChip
import com.limelight.local.media.Artwork
import com.limelight.local.media.Artworks
import com.limelight.local.media.Category
import com.limelight.local.media.ExtraField
import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterOption
import com.limelight.local.media.FilterSection
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page as MediaPage
import com.limelight.local.media.PairedToggle
import com.limelight.local.media.PersonCredit
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QueryableMediaSource
import com.limelight.local.media.ScopedActionKind
import com.limelight.local.media.ScopedBrowseOrSearchAction
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceBrowseSpec
import com.limelight.local.media.SourceKind
import com.limelight.local.media.StereoHint
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.WebDavSource
import com.limelight.local.media.YearRange
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 100% SFW Blender Open Movies & Sci-Fi/Animation dataset for full-workflow UX walkthroughs.
 *
 * Strictly zero NSFW domains, titles, tags, or imagery. Uses open-license Blender Foundation
 * film frames from an optional local fixture directory when configured, with deterministic cinematic
 * fallback bitmaps otherwise so the suite runs cleanly anywhere.
 */
internal object SfwWalkthroughFixtures {

    const val SOURCE_LOCAL = LocalVideoSource.ID
    const val SOURCE_WEBDAV = WebDavSource.ID
    const val SOURCE_SMB = "smb:nas-studio"
    const val SOURCE_JELLYFIN = "plugin:sfw-jellyfin"
    const val SOURCE_ANIME = "plugin:sfw-anime"

    data class SfwLibraryBundle(
        val titles: List<TitleEntity>,
        val files: List<LibraryFileEntity>,
        val seasons: List<TitleSeasonEntity>,
        val episodes: List<TitleEpisodeEntity>,
        val people: List<TitlePersonEntity>,
        val prefs: List<TitlePrefsEntity>,
        val progress: List<WatchProgress>,
        val homeSnapshot: HomeLibrarySnapshot,
        val homeRows: List<HomeRowEntity>,
    )

    private data class MovieSeed(
        val key: String,
        val title: String,
        val originalTitle: String,
        val year: Int,
        val rating: Float,
        val runtimeMin: Int,
        val genres: List<String>,
        val overview: String,
        val posterPath: String,
        val backdropPath: String,
        val height: Int,
        val hdr: String?,
        val codec: String,
        val edition: String? = null,
        val sourceId: String = SOURCE_LOCAL,
        val favorite: Boolean = false,
        val watchedRatio: Float = 0f,
    )

    private val movieSeeds = listOf(
        MovieSeed(
            key = "sfw:movie:sintel",
            title = "辛特尔 Sintel",
            originalTitle = "Sintel",
            year = 2010,
            rating = 8.9f,
            runtimeMin = 15,
            genres = listOf("奇幻", "冒险", "动画"),
            overview = "年轻的旅人辛特尔在漫天风雪与荒原中寻找她失散的小龙伙伴 Scales，一段关于守护与执念的开源奇幻史诗。",
            posterPath = "/sfw/sintel_01.png",
            backdropPath = "/sfw/sintel_bg.png",
            height = 2160,
            hdr = "HDR10",
            codec = "HEVC",
            edition = "4K 导演剪辑版",
            sourceId = SOURCE_LOCAL,
            favorite = true,
            watchedRatio = 0.42f,
        ),
        MovieSeed(
            key = "sfw:movie:tos",
            title = "钢铁之泪 Tears of Steel",
            originalTitle = "Tears of Steel",
            year = 2012,
            rating = 8.4f,
            runtimeMin = 12,
            genres = listOf("科幻", "动作", "机甲"),
            overview = "在近未来阿姆斯特丹运河桥畔，一群科学家与机械义肢战士试图重启一场决定人类命运的时空回忆实验。",
            posterPath = "/sfw/tos_01.png",
            backdropPath = "/sfw/tos_bg.png",
            height = 2160,
            hdr = "DV",
            codec = "HEVC",
            edition = "4K 杜比视界 · 3D SBS",
            sourceId = SOURCE_WEBDAV,
            favorite = true,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:bbb",
            title = "大雄兔 Big Buck Bunny",
            originalTitle = "Big Buck Bunny",
            year = 2008,
            rating = 8.2f,
            runtimeMin = 10,
            genres = listOf("动画", "喜剧", "短片"),
            overview = "晨曦微露的林间空地上，温和的大兔子决定用巧妙的机关反击三只爱搞恶作剧的森林小淘气。",
            posterPath = "/sfw/sintel_02.png",
            backdropPath = "/sfw/sintel_02.png",
            height = 2160,
            hdr = null,
            codec = "AV1",
            edition = "4K 60FPS",
            sourceId = SOURCE_LOCAL,
            favorite = false,
            watchedRatio = 1.0f,
        ),
        MovieSeed(
            key = "sfw:movie:spring",
            title = "春之牧歌 Spring",
            originalTitle = "Spring",
            year = 2019,
            rating = 8.8f,
            runtimeMin = 8,
            genres = listOf("奇幻", "动画", "治愈"),
            overview = "在云雾笼罩的山谷之上，年轻的牧羊少女与忠诚的牧羊犬唤醒沉睡的远古精灵，迎来新一轮季节更迭。",
            posterPath = "/sfw/sintel_03.png",
            backdropPath = "/sfw/sintel_03.png",
            height = 2160,
            hdr = "HDR10",
            codec = "HEVC",
            sourceId = SOURCE_SMB,
            favorite = true,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:charge",
            title = "充能纪元 Charge",
            originalTitle = "Charge",
            year = 2022,
            rating = 8.5f,
            runtimeMin = 5,
            genres = listOf("科幻", "动作", "机甲"),
            overview = "能源枯竭的废土工业站内，孤身闯入的拾荒者在充能穹顶遭遇高机动守卫机甲，展开惊险对峙。",
            posterPath = "/sfw/tos_02.png",
            backdropPath = "/sfw/tos_02.png",
            height = 2160,
            hdr = "HDR10",
            codec = "HEVC",
            edition = "3D OU",
            sourceId = SOURCE_WEBDAV,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:elephants",
            title = "大象之梦 Elephants Dream",
            originalTitle = "Elephants Dream",
            year = 2006,
            rating = 7.6f,
            runtimeMin = 11,
            genres = listOf("科幻", "悬疑", "动画"),
            overview = "两位旅伴穿行于无边无际的机械迷宫之中，在齿轮与光影间探寻这座巨型机器背后的真相。",
            posterPath = "/sfw/tos_03.png",
            backdropPath = "/sfw/tos_03.png",
            height = 1080,
            hdr = null,
            codec = "H264",
            sourceId = SOURCE_LOCAL,
            favorite = false,
            watchedRatio = 1.0f,
        ),
        MovieSeed(
            key = "sfw:movie:glass_half",
            title = "半杯艺术 Glass Half",
            originalTitle = "Glass Half",
            year = 2015,
            rating = 7.4f,
            runtimeMin = 4,
            genres = listOf("喜剧", "短片", "动画"),
            overview = "现代美术馆展厅里，两位脾气截然不同的评论家在每一幅抽象画前展开充满机锋的视觉辩论。",
            posterPath = "/sfw/sintel_04.png",
            backdropPath = "/sfw/sintel_04.png",
            height = 1080,
            hdr = null,
            codec = "H264",
            sourceId = SOURCE_SMB,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:caminandes",
            title = "巴塔哥尼亚驼羊 Caminandes",
            originalTitle = "Caminandes: Llamigos",
            year = 2016,
            rating = 8.0f,
            runtimeMin = 3,
            genres = listOf("喜剧", "冒险", "动画"),
            overview = "严寒的巴塔哥尼亚高原上，一只执着的小驼羊与企鹅为了一颗浆果踏上爆笑雪地历险。",
            posterPath = "/sfw/sintel_05.png",
            backdropPath = "/sfw/sintel_05.png",
            height = 1080,
            hdr = null,
            codec = "HEVC",
            sourceId = SOURCE_LOCAL,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:hero",
            title = "蜡笔勇者 Hero",
            originalTitle = "Hero",
            year = 2018,
            rating = 7.9f,
            runtimeMin = 4,
            genres = listOf("冒险", "奇幻", "短片"),
            overview = "完全以 Grease Pencil 手绘三维笔触打造的经典宝藏洞穴夺宝短片。",
            posterPath = "/sfw/sintel_06.png",
            backdropPath = "/sfw/sintel_06.png",
            height = 2160,
            hdr = null,
            codec = "HEVC",
            sourceId = SOURCE_WEBDAV,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:coffee_run",
            title = "晨光咖啡 Coffee Run",
            originalTitle = "Coffee Run",
            year = 2020,
            rating = 8.1f,
            runtimeMin = 3,
            genres = listOf("剧情", "治愈", "动画"),
            overview = "一杯热咖啡串联起女孩穿过喧嚣街角、列车车厢与记忆长廊的一日时空漫步。",
            posterPath = "/sfw/tos_04.png",
            backdropPath = "/sfw/tos_04.png",
            height = 2160,
            hdr = "HDR10",
            codec = "HEVC",
            sourceId = SOURCE_LOCAL,
            favorite = false,
            watchedRatio = 0.65f,
        ),
        MovieSeed(
            key = "sfw:movie:settlers",
            title = "星环拓荒者 Settlers",
            originalTitle = "Settlers of the Ring",
            year = 2024,
            rating = 9.1f,
            runtimeMin = 118,
            genres = listOf("科幻", "冒险", "剧场版"),
            overview = "近地轨道生态环建成前夕，三名空间站工程师在太阳风暴中守护最后一座生态穹顶。",
            posterPath = "/sfw/tos_05.png",
            backdropPath = "/sfw/tos_05.png",
            height = 2160,
            hdr = "DV",
            codec = "HEVC",
            edition = "IMAX 3D SBS",
            sourceId = SOURCE_SMB,
            favorite = true,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:meridian",
            title = "子午线迷雾 Meridian",
            originalTitle = "Meridian",
            year = 2017,
            rating = 7.8f,
            runtimeMin = 12,
            genres = listOf("悬疑", "剧情"),
            overview = "1940 年代洛杉矶雨夜，一名侦探沿着海岸线追查一桩与电磁风暴有关的神秘失踪案。",
            posterPath = "/sfw/tos_06.png",
            backdropPath = "/sfw/tos_06.png",
            height = 2160,
            hdr = "HDR10",
            codec = "HEVC",
            sourceId = SOURCE_WEBDAV,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:aurora_doc",
            title = "北境极光观测纪实",
            originalTitle = "Aurora Borealis 8K",
            year = 2025,
            rating = 9.3f,
            runtimeMin = 48,
            genres = listOf("纪录片", "自然"),
            overview = "使用全画幅立体摄影机记录冰岛与特罗姆瑟高纬度的地磁极光与冰川星轨。",
            posterPath = "/sfw/sintel_07.png",
            backdropPath = "/sfw/sintel_07.png",
            height = 2160,
            hdr = "HDR10",
            codec = "AV1",
            edition = "4K 60FPS 3D",
            sourceId = SOURCE_LOCAL,
            favorite = true,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:starlight_express",
            title = "星轨特快列车",
            originalTitle = "Starlight Express",
            year = 2023,
            rating = 8.6f,
            runtimeMin = 96,
            genres = listOf("科幻", "奇幻", "剧场版"),
            overview = "穿梭于低轨太空电梯之间的夜间列车上，少年天文学家发现了跨越光年的古老航图。",
            posterPath = "/sfw/sintel_08.png",
            backdropPath = "/sfw/sintel_08.png",
            height = 2160,
            hdr = "DV",
            codec = "HEVC",
            sourceId = SOURCE_SMB,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:mecha_hangar",
            title = "第零机库：黎明测试",
            originalTitle = "Hangar Zero",
            year = 2026,
            rating = 8.7f,
            runtimeMin = 104,
            genres = listOf("机甲", "科幻", "动作"),
            overview = "深空船坞的测试驾驶员必须在轨道坠落前完成新一代双足工程机甲的重力校准。",
            posterPath = "/sfw/tos_07.png",
            backdropPath = "/sfw/tos_07.png",
            height = 2160,
            hdr = "HDR10",
            codec = "HEVC",
            edition = "4K 高码率",
            sourceId = SOURCE_WEBDAV,
            favorite = false,
            watchedRatio = 0f,
        ),
        MovieSeed(
            key = "sfw:movie:cloud_atelier",
            title = "云端画室的夏天",
            originalTitle = "Cloud Atelier",
            year = 2021,
            rating = 8.3f,
            runtimeMin = 88,
            genres = listOf("治愈", "动画", "剧情"),
            overview = "海滨山丘上的旧灯塔画室里，四位年轻动画师合力完成一部手绘夏日剧场短片。",
            posterPath = "/sfw/tos_08.png",
            backdropPath = "/sfw/tos_08.png",
            height = 1080,
            hdr = null,
            codec = "HEVC",
            sourceId = SOURCE_LOCAL,
            favorite = false,
            watchedRatio = 1.0f,
        ),
    )

    private data class SeriesSeed(
        val key: String,
        val title: String,
        val year: Int,
        val rating: Float,
        val genres: List<String>,
        val overview: String,
        val posterPath: String,
        val backdropPath: String,
        val seasonEpisodeCounts: List<Pair<Int, Int>>,
        val watchedCountS1: Int,
        val inProgressEpS1: Int? = null,
        val favorite: Boolean = false,
    )

    private val seriesSeeds = listOf(
        SeriesSeed(
            key = "sfw:tv:cosmos",
            title = "宇宙洗衣店 Cosmos Laundromat",
            year = 2015,
            rating = 9.0f,
            genres = listOf("奇幻", "科幻", "动画"),
            overview = "在荒凉小岛上，绵羊弗兰克意外踏入一台连接多重宇宙的神秘洗衣机，由此开启跨越 24 个奇异世界的连载旅程。",
            posterPath = "/sfw/sintel_02.png",
            backdropPath = "/sfw/sintel_02.png",
            seasonEpisodeCounts = listOf(1 to 24, 2 to 12, 0 to 2),
            watchedCountS1 = 5,
            inProgressEpS1 = 6,
            favorite = true,
        ),
        SeriesSeed(
            key = "sfw:tv:agent327",
            title = "空间特工 Agent 327",
            year = 2017,
            rating = 8.5f,
            genres = listOf("动作", "喜剧", "动画"),
            overview = "荷兰机密情报局特工 327 在理发店暗门后展开一系列令人啼笑皆非的高科技潜行任务。",
            posterPath = "/sfw/tos_02.png",
            backdropPath = "/sfw/tos_02.png",
            seasonEpisodeCounts = listOf(1 to 12, 2 to 8),
            watchedCountS1 = 3,
            inProgressEpS1 = null,
            favorite = false,
        ),
        SeriesSeed(
            key = "sfw:tv:sprite",
            title = "森林奇遇 Sprite Fright",
            year = 2021,
            rating = 8.1f,
            genres = listOf("奇幻", "喜剧", "冒险"),
            overview = "露营少年团误入发光蘑菇精灵的古老林地，开启既惊奇又欢乐的夜林生态大冒险。",
            posterPath = "/sfw/sintel_05.png",
            backdropPath = "/sfw/sintel_05.png",
            seasonEpisodeCounts = listOf(1 to 16),
            watchedCountS1 = 0,
            inProgressEpS1 = null,
            favorite = false,
        ),
        SeriesSeed(
            key = "sfw:tv:wingit",
            title = "苍穹工坊 Wing It!",
            year = 2023,
            rating = 8.4f,
            genres = listOf("冒险", "喜剧", "动画"),
            overview = "急性子发明家猫头鹰与冷静小猫一起在谷仓打造冲向云霄的滑翔飞行器。",
            posterPath = "/sfw/sintel_06.png",
            backdropPath = "/sfw/sintel_06.png",
            seasonEpisodeCounts = listOf(1 to 12),
            watchedCountS1 = 12,
            inProgressEpS1 = null,
            favorite = true,
        ),
        SeriesSeed(
            key = "sfw:tv:orbit_mech",
            title = "近地轨道机甲日志",
            year = 2025,
            rating = 8.8f,
            genres = listOf("机甲", "科幻"),
            overview = "太阳同步轨道维修小队日常记录：在微重力环境下修复望远镜、拦截太空碎片与协同作战。",
            posterPath = "/sfw/tos_05.png",
            backdropPath = "/sfw/tos_05.png",
            seasonEpisodeCounts = listOf(1 to 12),
            watchedCountS1 = 2,
            inProgressEpS1 = 3,
            favorite = false,
        ),
        SeriesSeed(
            key = "sfw:tv:open_cinema",
            title = "开源影院幕后制作志",
            year = 2024,
            rating = 8.7f,
            genres = listOf("纪录片", "动画"),
            overview = "深入 Blender Studio 幕后，逐集拆解三维灯光、布料解算、空间音频与色彩管理工作流。",
            posterPath = "/sfw/tos_06.png",
            backdropPath = "/sfw/tos_06.png",
            seasonEpisodeCounts = listOf(1 to 8),
            watchedCountS1 = 1,
            inProgressEpS1 = null,
            favorite = false,
        ),
    )

    /** Preloads real SFW Blender Open Movie stills into [Artworks] in-memory cache so Compose renders crisp posters & backdrops. */
    fun preloadSfwArtworkBitmaps(pluginInstanceIds: List<String> = listOf("sfw-jf-1", "sfw-anime-1")) {
        val sampleFiles = discoverSfwSampleFiles()
        val locators = linkedSetOf<String>()
        movieSeeds.forEach {
            locators += it.posterPath
            locators += it.backdropPath
        }
        seriesSeeds.forEach {
            locators += it.posterPath
            locators += it.backdropPath
        }
        for (i in 1..24) {
            locators += "/sfw/ep_%02d.png".format(i)
        }
        val bitmaps = locators.mapIndexed { idx, loc ->
            val srcFile = sampleFiles.getOrNull(idx % sampleFiles.size.coerceAtLeast(1))
            val bmp = srcFile?.let { decodeScaled(it, 640) } ?: createFallbackCinematicBitmap(loc, idx)
            loc to bmp
        }

        for ((loc, bmp) in bitmaps) {
            for (kind in listOf(MetaArtKind.POSTER, MetaArtKind.BACKDROP, MetaArtKind.STILL, MetaArtKind.PROFILE)) {
                MetaArtCache.cacheKey(loc, kind)?.let { key ->
                    Artworks.putCachedByKey(key, bmp)
                }
            }
            // Non-plugin Artwork keys
            val cacheKey = "sfw:$loc"
            for (size in Artworks.Size.entries) {
                Artworks.putCachedByKey("$cacheKey@${size.px}", bmp)
                for (instId in pluginInstanceIds) {
                    Artworks.putCachedByKey("plugin:$instId:$cacheKey@${size.px}", bmp)
                }
            }
        }
    }

    private fun discoverSfwSampleFiles(): List<File> {
        val roots = listOfNotNull(
            File(System.getProperty("java.io.tmpdir") + "/dreama-sfw-samples"),
            System.getProperty("dreama.sfwSamplesDir")?.takeIf { it.isNotBlank() }?.let(::File),
        )
        val out = ArrayList<File>()
        for (dir in roots) {
            if (!dir.isDirectory) continue
            dir.listFiles { f ->
                f.isFile && (f.name.endsWith(".png", ignoreCase = true)) && !f.name.startsWith("contact_sheet")
            }?.sortedBy { it.name }?.forEach { out += it }
        }
        return out
    }

    private fun decodeScaled(file: File, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longSide / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun createFallbackCinematicBitmap(seed: String, idx: Int): Bitmap {
        val palettes = listOf(
            intArrayOf(0xFF1A2A3A.toInt(), 0xFF3E6378.toInt(), 0xFFD99559.toInt()),
            intArrayOf(0xFF211A30.toInt(), 0xFF4D3C6E.toInt(), 0xFFC6836B.toInt()),
            intArrayOf(0xFF142824.toInt(), 0xFF2B594E.toInt(), 0xFF9EB88C.toInt()),
            intArrayOf(0xFF2C1E1B.toInt(), 0xFF6B3E2E.toInt(), 0xFFE3A857.toInt()),
        )
        val colors = palettes[idx % palettes.size]
        val bmp = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 480f, 320f, colors, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, 480f, 320f, paint)
        return bmp
    }

    fun buildLibraryBundle(): SfwLibraryBundle {
        val nowMs = 1_780_000_000_000L
        val titles = ArrayList<TitleEntity>()
        val files = ArrayList<LibraryFileEntity>()
        val seasons = ArrayList<TitleSeasonEntity>()
        val episodes = ArrayList<TitleEpisodeEntity>()
        val people = ArrayList<TitlePersonEntity>()
        val prefs = ArrayList<TitlePrefsEntity>()
        val progressList = ArrayList<WatchProgress>()

        // 1. 16 SFW Movies (with multi-version Sintel & Tears of Steel)
        movieSeeds.forEachIndexed { idx, m ->
            val added = nowMs - idx * 86_400_000L
            val genresJson = m.genres.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
            titles += TitleEntity(
                titleKey = m.key,
                kind = TitleKind.MOVIE.name,
                title = m.title,
                originalTitle = m.originalTitle,
                year = m.year,
                overview = m.overview,
                rating = m.rating,
                voteCount = 2400 + idx * 180,
                runtimeMin = m.runtimeMin,
                genres = genresJson,
                posterUrl = m.posterPath,
                backdropUrl = m.backdropPath,
                language = "zh-CN",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = added,
                addedAt = added,
                lastAddedAt = added,
            )

            val mainItemId = "mov_${idx + 1}"
            val durMs = m.runtimeMin * 60_000L
            files += LibraryFileEntity(
                sourceId = m.sourceId,
                itemId = mainItemId,
                folderPath = "/OpenMovies/${m.year}",
                fileName = "${m.originalTitle.replace(' ', '.')}.${m.year}.${m.height}p.${m.codec}.mkv",
                sizeBytes = if (m.height >= 2160) 4_850_000_000L + idx * 120_000_000L else 1_450_000_000L,
                modifiedAt = added,
                durationMs = durMs,
                height = m.height,
                hdr = m.hdr,
                codec = m.codec,
                parsedTitle = m.title,
                parsedYear = m.year,
                guessKind = GuessKind.MOVIE.name,
                edition = m.edition,
                titleKey = m.key,
                matchState = MatchState.MATCHED.name,
                matchSource = MatchSource.TMDB.name,
                confidence = 0.98f,
                locked = false,
                firstSeenAt = added,
                lastSeenAt = added,
            )

            // Give Sintel 3 distinct versions across Local / WebDAV / SMB so multi-version sheet is rich!
            if (m.key == "sfw:movie:sintel") {
                files += LibraryFileEntity(
                    sourceId = SOURCE_WEBDAV,
                    itemId = "mov_sintel_3d_sbs",
                    folderPath = "/3D-Stereo/OpenMovies",
                    fileName = "Sintel.2010.3D.FullSBS.2160p.HEVC.mkv",
                    sizeBytes = 6_420_000_000L,
                    modifiedAt = added - 10_000L,
                    durationMs = durMs,
                    height = 2160,
                    hdr = "HDR10",
                    codec = "HEVC",
                    edition = "3D 全宽左右版",
                    parsedTitle = m.title,
                    parsedYear = m.year,
                    guessKind = GuessKind.MOVIE.name,
                    titleKey = m.key,
                    matchState = MatchState.MATCHED.name,
                    matchSource = MatchSource.NFO.name,
                    confidence = 1.0f,
                    locked = false,
                    firstSeenAt = added,
                    lastSeenAt = added,
                )
                files += LibraryFileEntity(
                    sourceId = SOURCE_SMB,
                    itemId = "mov_sintel_1080p",
                    folderPath = "/Movies/Archive",
                    fileName = "Sintel.2010.1080p.H264.mp4",
                    sizeBytes = 890_000_000L,
                    modifiedAt = added - 20_000L,
                    durationMs = durMs,
                    height = 1080,
                    hdr = null,
                    codec = "H264",
                    edition = "1080p 流畅版",
                    parsedTitle = m.title,
                    parsedYear = m.year,
                    guessKind = GuessKind.MOVIE.name,
                    titleKey = m.key,
                    matchState = MatchState.MATCHED.name,
                    matchSource = MatchSource.TMDB.name,
                    confidence = 0.95f,
                    locked = false,
                    firstSeenAt = added,
                    lastSeenAt = added,
                )
            }

            if (m.favorite) {
                prefs += TitlePrefsEntity(titleKey = m.key, favoriteAt = added)
            }
            if (m.watchedRatio > 0f) {
                progressList += WatchProgress(
                    sourceId = m.sourceId,
                    itemId = mainItemId,
                    title = m.title,
                    positionMs = (durMs * m.watchedRatio).toLong(),
                    durationMs = durMs,
                    updatedAt = nowMs - idx * 3_600_000L,
                )
            }

            // Cast & Crew for top movies
            if (idx < 4) {
                people += listOf(
                    TitlePersonEntity(m.key, 0, "科林·利维 Colin Levy", "导演", "Director", m.posterPath, "p:dir:$idx"),
                    TitlePersonEntity(m.key, 1, "哈琳娜·雷金 Halina Reijn", "辛特尔", "Actor", m.backdropPath, "p:act1:$idx"),
                    TitlePersonEntity(m.key, 2, "托恩·罗森达尔 Ton Roosendaal", "制片人", "Producer", null, "p:prod:$idx"),
                    TitlePersonEntity(m.key, 3, "扬·摩根斯特恩 Jan Morgenstern", "配乐", "Composer", null, "p:comp:$idx"),
                )
            }
        }

        // 2. 6 SFW Multi-Season Series (Cosmos Laundromat has 24 episodes in S1!)
        seriesSeeds.forEachIndexed { sIdx, s ->
            val added = nowMs - (sIdx + 2) * 43_200_000L
            val genresJson = s.genres.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
            val regularSeasons = s.seasonEpisodeCounts.count { it.first > 0 }
            titles += TitleEntity(
                titleKey = s.key,
                kind = TitleKind.SERIES.name,
                title = s.title,
                originalTitle = s.title,
                year = s.year,
                overview = s.overview,
                rating = s.rating,
                voteCount = 1900 + sIdx * 210,
                genres = genresJson,
                posterUrl = s.posterPath,
                backdropUrl = s.backdropPath,
                seasonCount = regularSeasons,
                language = "zh-CN",
                provider = TmdbProvider.PROVIDER_TMDB,
                fetchedAt = added,
                addedAt = added,
                lastAddedAt = added,
            )

            for ((seasonNum, epCount) in s.seasonEpisodeCounts) {
                seasons += TitleSeasonEntity(
                    titleKey = s.key,
                    season = seasonNum,
                    name = if (seasonNum == 0) "特别篇" else "第 $seasonNum 季",
                    posterUrl = s.posterPath,
                    episodeCount = epCount,
                )
                for (ep in 1..epCount) {
                    val epDurMs = (24 + (ep % 5) * 4) * 60_000L
                    val epItemId = "${s.key}_s${seasonNum}_e${ep}"
                    val epName = when {
                        seasonNum == 0 -> "幕后花絮 #$ep"
                        ep == 1 -> "启程与异世界入口"
                        ep == 6 -> "滚筒星云的回声"
                        ep == 12 -> "期中折跃点"
                        ep == 24 -> "终章：重返群岛"
                        else -> "第 $ep 章 · 旅途见闻"
                    }
                    episodes += TitleEpisodeEntity(
                        titleKey = s.key,
                        season = seasonNum,
                        episode = ep,
                        name = epName,
                        overview = "${s.title} 第 $seasonNum 季第 $ep 集精彩剧情。",
                        stillUrl = "/sfw/ep_%02d.png".format(((ep - 1) % 24) + 1),
                        runtimeMin = (epDurMs / 60_000L).toInt(),
                    )
                    files += LibraryFileEntity(
                        sourceId = if (sIdx % 2 == 0) SOURCE_SMB else SOURCE_LOCAL,
                        itemId = epItemId,
                        folderPath = "/Series/${s.title}/S%02d".format(seasonNum),
                        fileName = "${s.key.substringAfterLast(':')}.S%02dE%02d.2160p.HEVC.mkv".format(seasonNum, ep),
                        sizeBytes = 1_280_000_000L,
                        modifiedAt = added + ep * 1_000L,
                        durationMs = epDurMs,
                        height = 2160,
                        hdr = if (sIdx == 0) "HDR10" else null,
                        codec = "HEVC",
                        parsedTitle = s.title,
                        parsedYear = s.year,
                        guessKind = GuessKind.EPISODE.name,
                        titleKey = s.key,
                        season = seasonNum,
                        episode = ep,
                        matchState = MatchState.MATCHED.name,
                        matchSource = MatchSource.TMDB.name,
                        confidence = 0.99f,
                        locked = false,
                        firstSeenAt = added,
                        lastSeenAt = added,
                    )
                    if (seasonNum == 1 && ep <= s.watchedCountS1) {
                        progressList += WatchProgress(
                            sourceId = if (sIdx % 2 == 0) SOURCE_SMB else SOURCE_LOCAL,
                            itemId = epItemId,
                            title = "${s.title} S01E%02d".format(ep),
                            positionMs = (epDurMs * 0.97f).toLong(),
                            durationMs = epDurMs,
                            updatedAt = nowMs - (20 - ep) * 600_000L,
                        )
                    } else if (seasonNum == 1 && ep == s.inProgressEpS1) {
                        progressList += WatchProgress(
                            sourceId = if (sIdx % 2 == 0) SOURCE_SMB else SOURCE_LOCAL,
                            itemId = epItemId,
                            title = "${s.title} S01E%02d".format(ep),
                            positionMs = (epDurMs * 0.36f).toLong(),
                            durationMs = epDurMs,
                            updatedAt = nowMs - 1_200_000L,
                        )
                    }
                }
            }

            if (s.favorite) {
                prefs += TitlePrefsEntity(titleKey = s.key, favoriteAt = added)
            }
            if (sIdx == 0) {
                people += listOf(
                    TitlePersonEntity(s.key, 0, "马修·奥特里 Mathieu Auvray", "导演", "Director", s.posterPath, "p:sdir:0"),
                    TitlePersonEntity(s.key, 1, "皮埃尔·布兰查德 Pierre Bokma", "弗兰克", "Actor", s.backdropPath, "p:sact:1"),
                )
            }
        }

        // 3. 4 SFW Other Videos (unmatched local/WebDAV clips)
        val otherDefs = listOf(
            Triple("other_vr180", "冰岛极光 VR180 8K 立体实拍", 420_000L),
            Triple("other_color", "开源电影 PQ HDR10 色调映射对比样本", 285_000L),
            Triple("other_audio", "Quest 3S 双耳 KEMAR HRTF 环绕测试片", 190_000L),
            Triple("other_bts", "Blender 渲染管线幕后技术访谈", 1_620_000L),
        )
        otherDefs.forEachIndexed { idx, (id, name, dur) ->
            files += LibraryFileEntity(
                sourceId = if (idx % 2 == 0) SOURCE_LOCAL else SOURCE_WEBDAV,
                itemId = id,
                folderPath = "/Clips/Demo",
                fileName = "$id.mp4",
                sizeBytes = 640_000_000L + idx * 90_000_000L,
                modifiedAt = nowMs - idx * 10_000_000L,
                durationMs = dur,
                height = 2160,
                hdr = if (idx == 1) "HDR10" else null,
                codec = "HEVC",
                parsedTitle = name,
                parsedYear = 2025,
                guessKind = GuessKind.OTHER.name,
                titleKey = null,
                matchState = MatchState.OTHER.name,
                matchSource = MatchSource.NONE.name,
                confidence = 0f,
                locked = false,
                firstSeenAt = nowMs - idx * 10_000_000L,
                lastSeenAt = nowMs - idx * 10_000_000L,
            )
            if (idx == 0) {
                progressList += WatchProgress(
                    sourceId = SOURCE_LOCAL,
                    itemId = id,
                    title = name,
                    positionMs = 180_000L,
                    durationMs = dur,
                    updatedAt = nowMs - 2_400_000L,
                )
            }
        }

        // Build HomeLibrarySnapshot matching real Room contents
        val sintelTitle = titles.first { it.titleKey == "sfw:movie:sintel" }
        val sintelFile = files.first { it.titleKey == "sfw:movie:sintel" && it.sourceId == SOURCE_LOCAL }
        val sintelProg = progressList.first { it.itemId == sintelFile.itemId }

        val cosmosTitle = titles.first { it.titleKey == "sfw:tv:cosmos" }
        val cosmosEp6File = files.first { it.titleKey == "sfw:tv:cosmos" && it.season == 1 && it.episode == 6 }
        val cosmosEp6Meta = episodes.first { it.titleKey == "sfw:tv:cosmos" && it.season == 1 && it.episode == 6 }
        val cosmosEp6Prog = progressList.first { it.itemId == cosmosEp6File.itemId }

        val agentTitle = titles.first { it.titleKey == "sfw:tv:agent327" }
        val agentEp4File = files.first { it.titleKey == "sfw:tv:agent327" && it.season == 1 && it.episode == 4 }
        val agentEp4Meta = episodes.first { it.titleKey == "sfw:tv:agent327" && it.season == 1 && it.episode == 4 }

        val coffeeTitle = titles.first { it.titleKey == "sfw:movie:coffee_run" }
        val coffeeFile = files.first { it.titleKey == "sfw:movie:coffee_run" }
        val coffeeProg = progressList.first { it.itemId == coffeeFile.itemId }

        val upNext = listOf(
            UpNextEntry.LibraryWork(
                titleKey = sintelTitle.titleKey,
                title = sintelTitle,
                file = sintelFile,
                episodeMeta = null,
                kind = UpNextCardKind.RESUMABLE,
                seasonNumber = null,
                episodeNumber = null,
                isCrossSeason = false,
                progress = sintelProg,
                updatedAt = sintelProg.updatedAt,
            ),
            UpNextEntry.LibraryWork(
                titleKey = cosmosTitle.titleKey,
                title = cosmosTitle,
                file = cosmosEp6File,
                episodeMeta = cosmosEp6Meta,
                kind = UpNextCardKind.RESUMABLE,
                seasonNumber = 1,
                episodeNumber = 6,
                isCrossSeason = false,
                progress = cosmosEp6Prog,
                updatedAt = cosmosEp6Prog.updatedAt,
            ),
            UpNextEntry.LibraryWork(
                titleKey = agentTitle.titleKey,
                title = agentTitle,
                file = agentEp4File,
                episodeMeta = agentEp4Meta,
                kind = UpNextCardKind.NEXT_EPISODE,
                seasonNumber = 1,
                episodeNumber = 4,
                isCrossSeason = false,
                progress = null,
                updatedAt = nowMs - 3_600_000L,
            ),
            UpNextEntry.LibraryWork(
                titleKey = coffeeTitle.titleKey,
                title = coffeeTitle,
                file = coffeeFile,
                episodeMeta = null,
                kind = UpNextCardKind.RESUMABLE,
                seasonNumber = null,
                episodeNumber = null,
                isCrossSeason = false,
                progress = coffeeProg,
                updatedAt = coffeeProg.updatedAt,
            ),
        )

        fun TitleEntity.toCardRow() = LibraryTitleCardRow(
            titleKey = titleKey,
            kind = kind,
            title = title,
            year = year,
            rating = rating,
            voteCount = voteCount,
            posterUrl = posterUrl,
            lastAddedAt = lastAddedAt,
        )

        val movieCards = titles.filter { it.kind == TitleKind.MOVIE.name }.map { it.toCardRow() }
        val seriesCards = titles.filter { it.kind == TitleKind.SERIES.name }.map { it.toCardRow() }
        val recentCards = titles.sortedByDescending { it.lastAddedAt }.take(12).map { it.toCardRow() }
        val favKeys = prefs.filter { it.favoriteAt != null }.mapTo(HashSet()) { it.titleKey }
        val favRows = titles.filter { it.titleKey in favKeys }.mapIndexed { idx, t ->
            HomeFavoriteRow(
                titleKey = t.titleKey,
                kind = t.kind,
                title = t.title,
                year = t.year,
                rating = t.rating,
                voteCount = t.voteCount,
                posterUrl = t.posterUrl,
                backdropUrl = t.backdropUrl,
                provider = t.provider,
                lastAddedAt = t.lastAddedAt,
                favoriteAt = nowMs - idx * 1000L,
            )
        }
        val otherFiles = files.filter { it.matchState == MatchState.OTHER.name }

        val jfRowId = HomeRowIds.sourceShelf(SOURCE_JELLYFIN, "latest")
        val animeRowId = HomeRowIds.sourceShelf(SOURCE_ANIME, "featured")
        val homeRows = HomeRowConfigMerger.reconcile(
            stored = emptyList(),
            discoveredPluginRowIds = listOf(jfRowId, animeRowId),
            knownSourceIds = setOf(SOURCE_JELLYFIN, SOURCE_ANIME),
        )

        val snapshot = HomeLibrarySnapshot(
            loadedOnce = true,
            upNext = upNext,
            recent = recentCards,
            movies = movieCards,
            series = seriesCards,
            favorites = favRows,
            otherVideos = otherFiles,
            nonEmptyRowIds = setOf(
                HomeRowIds.UP_NEXT,
                HomeRowIds.RECENT,
                HomeRowIds.MOVIES,
                HomeRowIds.SERIES,
                HomeRowIds.FAVORITES,
                HomeRowIds.OTHER,
            ),
        )

        return SfwLibraryBundle(
            titles = titles,
            files = files,
            seasons = seasons,
            episodes = episodes,
            people = people,
            prefs = prefs,
            progress = progressList,
            homeSnapshot = snapshot,
            homeRows = homeRows,
        )
    }

    suspend fun populateRoomLibrary(db: WallDatabase, bundle: SfwLibraryBundle) {
        db.titles().upsertAll(bundle.titles)
        db.libraryFiles().upsertAll(bundle.files)
        db.titles().upsertSeasons(bundle.seasons)
        db.titles().upsertEpisodes(bundle.episodes)
        db.titles().upsertPeople(bundle.people)
        bundle.prefs.forEach { db.titlePrefs().upsert(it) }
        bundle.progress.forEach { db.progress().upsert(it) }
        db.homeRows().upsertAll(bundle.homeRows)
    }

    /**
     * Builds a 100% SFW QuickJS plugin `.d3plugin` package modeling a full anime/open-cinema
     * catalog with rich `filters()` (9 sorts, genre, multi-select SFW tags, brands, year/month,
     * duration), `browse({categoryId, cursor, sort, filters})`, `search()`, `detail()`, and `playback()`.
     * Runs inside the REAL QuickJS `PluginRuntime` sandbox!
     */
    fun buildSfwAnimePluginZip(): ByteArray {
        val manifest = """
        {
          "api": 1,
          "id": "dev.dreama.sfw.anime.mock",
          "name": "开源动画馆 (SFW Mock)",
          "version": "1.0.0",
          "description": "100% SFW 开源动画与科幻剧场测试插件（验证 filters/sort/search 全链路）",
          "author": "Dreama QA",
          "homepage": "https://sfw-anime.local",
          "license": "MIT",
          "minApp": "1.0.0",
          "capabilities": ["search", "filters", "favorites", "played", "categories"],
          "auth": "none",
          "multiInstance": true,
          "permissions": {
            "hosts": ["sfw-anime.local"],
            "userHosts": false,
            "lan": false
          },
          "config": [
            { "key": "baseUrl", "label": "服务端地址", "type": "url", "required": true, "default": "http://sfw-anime.local" },
            { "key": "quality", "label": "默认清晰度", "type": "select", "default": "4k", "options": [
              { "value": "4k", "label": "4K 超清" },
              { "value": "1080p", "label": "1080P 高码率" }
            ]}
          ]
        }
        """.trimIndent()

        val mainJs = """
        const ITEMS = [
          { id: 'an-1', kind: 'movie', title: '辛特尔 Sintel (4K 剧场版)', subtitle: '2010 · 奇幻 · Blender Studio', year: 2010, rating: 8.9, durationMs: 900000, genres: ['奇幻', '冒险', '剧场版'], tags: ['4K', '60FPS', '中文字幕', '导演剪辑'], brand: 'Blender Studio', poster: 'https://sfw-anime.local/img/sintel_01.png', backdrop: 'https://sfw-anime.local/img/sintel_bg.png', badges: ['4K', 'HDR', '中字'], overview: '年轻旅人辛特尔在冰雪荒原寻找小龙伙伴的开源奇幻电影。' },
          { id: 'an-2', kind: 'movie', title: '钢铁之泪 Tears of Steel', subtitle: '2012 · 科幻 / 机甲 · Blender Studio', year: 2012, rating: 8.4, durationMs: 720000, genres: ['科幻', '机甲', '剧场版'], tags: ['4K', '双语配音', '3D'], brand: 'Blender Studio', poster: 'https://sfw-anime.local/img/tos_01.png', backdrop: 'https://sfw-anime.local/img/tos_bg.png', badges: ['4K', '3D'], overview: '近未来阿姆斯特丹运河桥畔的时空实验与机甲防卫战。' },
          { id: 'an-3', kind: 'series', title: '宇宙洗衣店：多重宇宙篇', subtitle: '2015 · 奇幻连载 · 共 24 集', year: 2015, rating: 9.0, durationMs: 1440000, genres: ['奇幻', '科幻'], tags: ['4K', '中文字幕', '双语配音'], brand: 'OpenFilm Lab', poster: 'https://sfw-anime.local/img/sintel_02.png', backdrop: 'https://sfw-anime.local/img/sintel_02.png', badges: ['连载 24 集', '4K'], childCount: 24, overview: '绵羊弗兰克踏入神秘洗衣机穿越 24 个平行世界的奇幻连载动画。' },
          { id: 'an-4', kind: 'movie', title: '春之牧歌 Spring', subtitle: '2019 · 治愈 / 奇幻 · Blender Studio', year: 2019, rating: 8.8, durationMs: 480000, genres: ['奇幻', '治愈', '短片'], tags: ['4K', '60FPS', '中文字幕'], brand: 'Blender Studio', poster: 'https://sfw-anime.local/img/sintel_03.png', backdrop: 'https://sfw-anime.local/img/sintel_03.png', badges: ['4K', '60FPS'], overview: '云雾山谷中的牧羊少女唤醒远古自然精灵。' },
          { id: 'an-5', kind: 'movie', title: '充能纪元 Charge', subtitle: '2022 · 科幻 / 机甲 · Starlight Works', year: 2022, rating: 8.5, durationMs: 300000, genres: ['科幻', '机甲', '短片'], tags: ['4K', '中文字幕', '导演剪辑'], brand: 'Starlight Works', poster: 'https://sfw-anime.local/img/tos_02.png', backdrop: 'https://sfw-anime.local/img/tos_02.png', badges: ['4K', 'HDR'], overview: '能源站内的拾荒者与守卫机甲对峙。' },
          { id: 'an-6', kind: 'movie', title: '星轨特快列车', subtitle: '2023 · 科幻 / 剧场版 · Starlight Works', year: 2023, rating: 8.6, durationMs: 5760000, genres: ['科幻', '奇幻', '剧场版'], tags: ['4K', '双语配音', '中文字幕'], brand: 'Starlight Works', poster: 'https://sfw-anime.local/img/sintel_08.png', backdrop: 'https://sfw-anime.local/img/sintel_08.png', badges: ['杜比视界'], overview: '穿梭于太空电梯之间的星际夜间列车冒险。' },
          { id: 'an-7', kind: 'series', title: '空间特工 Agent 327', subtitle: '2017 · 动作 / 喜剧 · 共 12 集', year: 2017, rating: 8.5, durationMs: 1320000, genres: ['动作', '喜剧'], tags: ['中文字幕', '60FPS'], brand: 'OpenFilm Lab', poster: 'https://sfw-anime.local/img/tos_04.png', backdrop: 'https://sfw-anime.local/img/tos_04.png', badges: ['12 集全'], childCount: 12, overview: '机密特工的高科技潜行喜剧连载。' },
          { id: 'an-8', kind: 'movie', title: '第零机库：黎明测试', subtitle: '2026 · 机甲 / 科幻 · Starlight Works', year: 2026, rating: 8.7, durationMs: 6240000, genres: ['机甲', '科幻', '剧场版'], tags: ['4K', '60FPS', '双语配音'], brand: 'Starlight Works', poster: 'https://sfw-anime.local/img/tos_07.png', backdrop: 'https://sfw-anime.local/img/tos_07.png', badges: ['2026 新番', '4K'], overview: '深空船坞的新世代工程机甲轨道测试。' }
        ];

        function toWire(it) {
          return {
            id: it.id, kind: it.kind, title: it.title, subtitle: it.subtitle,
            year: it.year, rating: it.rating, durationMs: it.durationMs,
            genres: it.genres, badges: it.badges, overview: it.overview,
            childCount: it.childCount,
            poster: { url: it.poster, cacheKey: 'sfw:/sfw/' + it.poster.split('/').pop() },
            backdrop: { url: it.backdrop, cacheKey: 'sfw:/sfw/' + it.backdrop.split('/').pop() }
          };
        }

        export default {
          async home() {
            return [
              { category: { id: 'featured', title: '精选推荐', count: ITEMS.length }, items: ITEMS.slice(0, 6).map(toWire) },
              { category: { id: 'scifi', title: '科幻与机甲', count: 5 }, items: ITEMS.filter(x => x.genres.includes('科幻') || x.genres.includes('机甲')).map(toWire) },
              { category: { id: 'fantasy', title: '奇幻与治愈', count: 4 }, items: ITEMS.filter(x => x.genres.includes('奇幻') || x.genres.includes('治愈')).map(toWire) }
            ];
          },
          async filters() {
            return {
              sorts: [
                { value: 'latest_release', label: '最新发布' },
                { value: 'latest_upload', label: '最新上传' },
                { value: 'daily_rank', label: '本日排行' },
                { value: 'weekly_rank', label: '本周排行' },
                { value: 'monthly_rank', label: '本月排行' },
                { value: 'most_views', label: '观看次数' },
                { value: 'most_likes', label: '最多好评' },
                { value: 'rating_desc', label: '最高评分' },
                { value: 'in_progress', label: '正在观看' }
              ],
              filters: [
                { key: 'genre', label: '类型', options: [
                  { value: 'all', label: '全部' }, { value: '科幻', label: '科幻' },
                  { value: '奇幻', label: '奇幻' }, { value: '机甲', label: '机甲' },
                  { value: '剧场版', label: '剧场版' }, { value: '短片', label: '短片' }
                ]},
                { key: 'tags', label: '规格与标签', options: [
                  { value: '4K', label: '4K 超清' }, { value: '60FPS', label: '60FPS' },
                  { value: '中文字幕', label: '中文字幕' }, { value: '双语配音', label: '双语配音' },
                  { value: '导演剪辑', label: '导演剪辑' }, { value: '3D', label: '原生 3D' }
                ]},
                { key: 'brand', label: '制作厂牌', options: [
                  { value: 'Blender Studio', label: 'Blender Studio' },
                  { value: 'OpenFilm Lab', label: 'OpenFilm Lab' },
                  { value: 'Starlight Works', label: 'Starlight Works' }
                ]},
                { key: 'year', label: '发布年份', options: [
                  { value: '2026', label: '2026' }, { value: '2023', label: '2023' },
                  { value: '2022', label: '2022' }, { value: '2019', label: '2019' },
                  { value: '2015', label: '2015' }, { value: '2010', label: '2010' }
                ]},
                { key: 'duration', label: '片长', options: [
                  { value: 'short', label: '15 分钟以内' },
                  { value: 'medium', label: '15–60 分钟' },
                  { value: 'long', label: '60 分钟以上' }
                ]}
              ]
            };
          },
          async browse(ctx, { categoryId = '', sort = null, filters = null } = {}) {
            if (!categoryId || categoryId === 'root') {
              return {
                items: [
                  { id: 'featured', kind: 'folder', title: '全部精选片库', subtitle: '支持 9 维排序与多标签筛选', childCount: ITEMS.length },
                  { id: 'scifi', kind: 'folder', title: '科幻 · 机甲专区', subtitle: 'Blender & Starlight', childCount: 5 },
                  { id: 'fantasy', kind: 'folder', title: '奇幻 · 治愈剧场', subtitle: '高分口碑短片', childCount: 4 },
                  { id: 'schedule', kind: 'folder', title: '新番排期表', subtitle: '2026 季度更新', childCount: 6 }
                ],
                nextCursor: null
              };
            }
            let list = ITEMS.slice();
            if (categoryId === 'scifi') list = list.filter(x => x.genres.includes('科幻') || x.genres.includes('机甲'));
            if (categoryId === 'fantasy') list = list.filter(x => x.genres.includes('奇幻') || x.genres.includes('治愈'));
            if (filters && filters.genre && filters.genre !== 'all') {
              list = list.filter(x => x.genres.includes(filters.genre));
            }
            if (filters && filters.brand) {
              list = list.filter(x => x.brand === filters.brand);
            }
            if (filters && filters.tags) {
              const reqTags = String(filters.tags).split(',').filter(Boolean);
              list = list.filter(x => reqTags.every(t => x.tags.includes(t)));
            }
            if (sort === 'rating_desc') list.sort((a, b) => b.rating - a.rating);
            if (sort === 'latest_release') list.sort((a, b) => b.year - a.year);
            return { items: list.map(toWire), nextCursor: null };
          },
          async search(ctx, { query = '', kind = null } = {}) {
            const q = String(query).toLowerCase();
            let list = ITEMS.filter(x =>
              x.title.toLowerCase().includes(q) ||
              x.subtitle.toLowerCase().includes(q) ||
              x.genres.some(g => g.toLowerCase().includes(q)) ||
              x.tags.some(t => t.toLowerCase().includes(q))
            );
            if (kind) list = list.filter(x => x.kind === kind);
            return { items: list.map(toWire), nextCursor: null };
          },
          async detail(ctx, { itemId }) {
            const found = ITEMS.find(x => x.id === itemId) || ITEMS[0];
            const wire = toWire(found);
            wire.people = [
              { name: '科林·利维', role: '导演', id: 'dir-1' },
              { name: '托恩·罗森达尔', role: '监制', id: 'prod-1' }
            ];
            wire.extra = [
              { label: '制作厂牌', value: found.brand },
              { label: '标签', value: found.tags.join(' / ') }
            ];
            if (found.kind === 'series') {
              wire.seasons = [
                { id: found.id + '-s1', kind: 'season', title: '第 1 季', index: 1, childCount: 24 },
                { id: found.id + '-s2', kind: 'season', title: '第 2 季', index: 2, childCount: 12 }
              ];
              wire.episodes = Array.from({ length: 24 }, (_, idx) => ({
                id: found.id + '-e' + (idx + 1),
                kind: 'episode',
                title: '第 ' + (idx + 1) + ' 集 · 星际旅途',
                index: idx + 1,
                durationMs: 1440000,
                played: idx < 5,
                progressMs: idx === 5 ? 520000 : null,
                parentId: found.id + '-s1',
                thumb: { url: 'https://sfw-anime.local/img/ep_' + String(idx + 1).padStart(2, '0') + '.png', cacheKey: 'sfw:/sfw/ep_' + String(idx + 1).padStart(2, '0') + '.png' }
              }));
            }
            return wire;
          },
          async playback(ctx, { itemId }) {
            return {
              url: 'http://sfw-anime.local/stream/' + itemId + '.mp4',
              title: itemId,
              qualities: [
                { id: '4k', label: '4K HDR', selected: true },
                { id: '1080p', label: '1080P 高码率' },
                { id: '720p', label: '720P 流畅' }
              ]
            };
          }
        };
        """.trimIndent()

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("main.js"))
            zos.write(mainJs.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    /** Creates an in-memory SFW fake plugin [MediaSource] backed by real Blender Open Movies metadata for UI rendering. */
    fun createSfwUiMediaSource(
        id: String,
        name: String,
        description: String,
        kind: SourceKind = SourceKind.PLUGIN,
    ): MediaSource {
        val artOf = { path: String -> Artwork(url = "https://sfw.local$path", cacheKey = "sfw:$path") }
        val folders = listOf(
            Item("featured", ItemKind.FOLDER, "全部精选片库", subtitle = "支持 9 维排序与多标签筛选", childCount = 24, previews = listOf(artOf("/sfw/sintel_01.png"), artOf("/sfw/tos_01.png"), artOf("/sfw/sintel_02.png"), artOf("/sfw/sintel_03.png"))),
            Item("scifi", ItemKind.FOLDER, "科幻 · 机甲专区", subtitle = "4K HDR / 3D SBS", childCount = 12, previews = listOf(artOf("/sfw/tos_01.png"), artOf("/sfw/tos_02.png"), artOf("/sfw/tos_05.png"), artOf("/sfw/tos_07.png"))),
            Item("fantasy", ItemKind.FOLDER, "奇幻 · 治愈剧场", subtitle = "Blender Open Movies", childCount = 8, previews = listOf(artOf("/sfw/sintel_01.png"), artOf("/sfw/sintel_03.png"), artOf("/sfw/sintel_05.png"), artOf("/sfw/sintel_06.png"))),
            Item("series", ItemKind.FOLDER, "连载动画剧集", subtitle = "含 24 集长番", childCount = 6, previews = listOf(artOf("/sfw/sintel_02.png"), artOf("/sfw/tos_04.png"))),
            Item("schedule", ItemKind.FOLDER, "2026 新番月历", subtitle = "季度更新追踪", childCount = 10, previews = listOf(artOf("/sfw/sintel_08.png"))),
            Item("vr3d", ItemKind.FOLDER, "原生 3D / VR180 专场", subtitle = "SBS / OU / 180°", childCount = 5, previews = listOf(artOf("/sfw/sintel_07.png"))),
        )
        val sfwFiltersSpec = FiltersSpec(
            sorts = listOf(
                FilterOption("latest_release", "最新发布"),
                FilterOption("latest_upload", "最新上传"),
                FilterOption("daily_rank", "本日排行"),
                FilterOption("weekly_rank", "本周排行"),
                FilterOption("monthly_rank", "本月排行"),
                FilterOption("most_views", "观看次数"),
                FilterOption("most_likes", "最多好评"),
                FilterOption("rating_desc", "最高评分"),
                FilterOption("in_progress", "正在观看"),
            ),
            defaultSort = "latest_release",
            filters = listOf(
                FilterGroup(
                    key = "genre",
                    label = "分类题材",
                    kind = FilterGroupKind.SELECT,
                    options = listOf(
                        FilterOption("all", "全部题材"),
                        FilterOption("科幻", "科幻"),
                        FilterOption("奇幻", "奇幻"),
                        FilterOption("机甲", "机甲"),
                        FilterOption("剧场版", "剧场版"),
                        FilterOption("治愈", "治愈"),
                        FilterOption("冒险", "冒险"),
                        FilterOption("短片", "短片"),
                    ),
                ),
                FilterGroup(
                    key = "tags",
                    label = "规格与标签",
                    kind = FilterGroupKind.MULTI,
                    options = listOf(
                        FilterOption("4K修复", "4K修复"),
                        FilterOption("HDR10", "HDR10"),
                        FilterOption("杜比视界", "杜比视界"),
                        FilterOption("60FPS", "60FPS"),
                        FilterOption("中文字幕", "中文字幕"),
                        FilterOption("双语配音", "双语配音"),
                        FilterOption("导演剪辑", "导演剪辑"),
                        FilterOption("赛博朋克", "赛博朋克"),
                        FilterOption("星际航行", "星际航行"),
                        FilterOption("手绘质感", "手绘质感"),
                        FilterOption("治愈日常", "治愈日常"),
                        FilterOption("硬核机甲", "硬核机甲"),
                        FilterOption("原生3D", "原生3D"),
                        FilterOption("全景声", "全景声"),
                    ),
                    sections = listOf(
                        FilterSection(
                            id = "quality",
                            label = "画质与规格",
                            options = listOf(
                                FilterOption("4K修复", "4K修复"),
                                FilterOption("HDR10", "HDR10"),
                                FilterOption("杜比视界", "杜比视界"),
                                FilterOption("60FPS", "60FPS"),
                                FilterOption("中文字幕", "中文字幕"),
                                FilterOption("双语配音", "双语配音"),
                            ),
                        ),
                        FilterSection(
                            id = "world",
                            label = "题材与世界观",
                            options = listOf(
                                FilterOption("赛博朋克", "赛博朋克"),
                                FilterOption("星际航行", "星际航行"),
                                FilterOption("硬核机甲", "硬核机甲"),
                                FilterOption("导演剪辑", "导演剪辑"),
                            ),
                        ),
                        FilterSection(
                            id = "style",
                            label = "美术与氛围",
                            options = listOf(
                                FilterOption("手绘质感", "手绘质感"),
                                FilterOption("治愈日常", "治愈日常"),
                            ),
                        ),
                        FilterSection(
                            id = "spatial",
                            label = "立体与声场",
                            options = listOf(
                                FilterOption("原生3D", "原生3D"),
                                FilterOption("全景声", "全景声"),
                            ),
                        ),
                    ),
                    pairedToggle = PairedToggle(
                        key = "broad",
                        label = "广泛配对",
                        hint = "命中任意所选标签即展示，关闭则要求同时匹配全部标签",
                        onValue = "true",
                        defaultOn = false,
                    ),
                ),
                FilterGroup(
                    key = "brands",
                    label = "制作厂牌",
                    kind = FilterGroupKind.MULTI,
                    searchable = true,
                    options = listOf(
                        FilterOption("Blender Studio", "Blender Studio"),
                        FilterOption("OpenFilm Lab", "OpenFilm Lab"),
                        FilterOption("Starlight Works", "Starlight Works"),
                        FilterOption("Aurora Docs", "Aurora Docs"),
                        FilterOption("Cloudline Animation", "Cloudline Animation"),
                        FilterOption("Meridian Craft", "Meridian Craft"),
                        FilterOption("Nova 3D", "Nova 3D"),
                        FilterOption("Orbit Cinematics", "Orbit Cinematics"),
                        FilterOption("Pixel Forge", "Pixel Forge"),
                        FilterOption("星光工房", "星光工房"),
                        FilterOption("云镜动画", "云镜动画"),
                    ),
                ),
                FilterGroup(
                    key = "date",
                    label = "发布日期",
                    kind = FilterGroupKind.YEAR_MONTH,
                    options = listOf(
                        FilterOption("24h", "过去 24 小时"),
                        FilterOption("week", "最近一周"),
                        FilterOption("month", "最近一月"),
                        FilterOption("year", "近一年"),
                    ),
                    yearRange = YearRange(2008, 2026),
                    allowMonth = true,
                ),
                FilterGroup(
                    key = "duration",
                    label = "片长范围",
                    kind = FilterGroupKind.SELECT,
                    options = listOf(
                        FilterOption("all", "全部片长"),
                        FilterOption("short", "15 分钟以内"),
                        FilterOption("medium", "15–60 分钟"),
                        FilterOption("long", "60 分钟以上"),
                    ),
                ),
            ),
            supportsBrowseQuery = true,
            supportsSearchWithFilters = true,
        )

        val gridItems = movieSeeds.take(12).mapIndexed { idx, m ->
            val brand = when (idx % 3) {
                0 -> "Blender Studio"
                1 -> "Starlight Works"
                else -> "OpenFilm Lab"
            }
            val itemTags = buildList {
                if (m.height >= 2160) add("4K修复")
                if (m.hdr == "HDR10") add("HDR10")
                if (m.hdr == "DV") add("杜比视界")
                if ("科幻" in m.genres) add("赛博朋克")
                if ("机甲" in m.genres) add("硬核机甲")
                if ("治愈" in m.genres) add("治愈日常")
                if (m.edition?.contains("3D") == true) add("原生3D")
                add("中文字幕")
            }
            Item(
                id = "cat_${idx + 1}",
                kind = ItemKind.MOVIE,
                title = m.title,
                subtitle = "${m.year} · ${m.genres.joinToString("/")} · $brand",
                poster = artOf(m.posterPath),
                backdrop = artOf(m.backdropPath),
                year = m.year,
                rating = m.rating,
                durationMs = m.runtimeMin * 60_000L,
                overview = m.overview,
                genres = m.genres,
                badges = listOfNotNull(if (m.height >= 2160) "4K" else "1080P", m.hdr, if (m.edition?.contains("3D") == true) "3D" else null),
                tags = itemTags.map { tag ->
                    ActionChip(
                        label = tag,
                        value = tag,
                        action = ScopedBrowseOrSearchAction(
                            kind = ScopedActionKind.BROWSE,
                            categoryId = "featured",
                            title = "标签 · $tag",
                            filters = mapOf("tags" to FilterSelection.Multi(listOf(tag))),
                        ),
                    )
                },
                extra = listOf(
                    ExtraField(
                        label = "制作厂牌",
                        value = brand,
                        action = ScopedBrowseOrSearchAction(
                            kind = ScopedActionKind.BROWSE,
                            categoryId = "featured",
                            title = brand,
                            filters = mapOf("brands" to FilterSelection.Multi(listOf(brand))),
                        ),
                    ),
                ),
            )
        }
        val series24 = Item(
            id = "sfw-plugin-series-cosmos",
            kind = ItemKind.SERIES,
            title = "宇宙洗衣店：多重宇宙篇",
            subtitle = "2015 · 奇幻 / 科幻 · 共 2 季",
            poster = artOf("/sfw/sintel_02.png"),
            backdrop = artOf("/sfw/sintel_02.png"),
            year = 2015,
            rating = 9.0f,
            overview = "在荒凉小岛上，绵羊弗兰克意外踏入一台连接多重宇宙的神秘洗衣机，开启跨越 24 个平行世界的开源奇幻连载旅程。",
            genres = listOf("奇幻", "科幻", "动画"),
            badges = listOf("4K", "中文字幕", "Blender Studio"),
            tags = listOf(
                ActionChip(
                    label = "4K修复",
                    value = "4K修复",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.BROWSE,
                        categoryId = "featured",
                        title = "4K修复专区",
                        filters = mapOf("tags" to FilterSelection.Multi(listOf("4K修复"))),
                    ),
                ),
                ActionChip(
                    label = "科幻",
                    value = "科幻",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.BROWSE,
                        categoryId = "featured",
                        title = "科幻片单",
                        filters = mapOf("genre" to FilterSelection.Single("科幻")),
                    ),
                ),
                ActionChip(
                    label = "赛博朋克",
                    value = "赛博朋克",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.BROWSE,
                        categoryId = "featured",
                        title = "赛博朋克",
                        filters = mapOf("tags" to FilterSelection.Multi(listOf("赛博朋克"))),
                    ),
                ),
                ActionChip(
                    label = "治愈日常",
                    value = "治愈日常",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.BROWSE,
                        categoryId = "featured",
                        title = "治愈日常",
                        filters = mapOf("tags" to FilterSelection.Multi(listOf("治愈日常"))),
                    ),
                ),
            ),
            favorite = true,
            people = listOf(
                PersonCredit(
                    name = "马修·奥特里",
                    role = "导演",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.SEARCH,
                        query = "马修·奥特里",
                    ),
                ),
                PersonCredit(
                    name = "皮埃尔·布兰查德",
                    role = "弗兰克",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.SEARCH,
                        query = "弗兰克",
                    ),
                ),
            ),
            extra = listOf(
                ExtraField(
                    label = "制作厂牌",
                    value = "Blender Studio",
                    action = ScopedBrowseOrSearchAction(
                        kind = ScopedActionKind.BROWSE,
                        categoryId = "featured",
                        title = "Blender Studio",
                        filters = mapOf("brands" to FilterSelection.Multi(listOf("Blender Studio"))),
                    ),
                ),
            ),
            related = gridItems.take(5),
            seasons = listOf(
                Item("s1", ItemKind.SEASON, "第 1 季", index = 1, childCount = 24),
                Item("s2", ItemKind.SEASON, "第 2 季", index = 2, childCount = 12),
            ),
        )
        val s1Episodes = (1..24).map { ep ->
            Item(
                id = "ep-$ep",
                kind = ItemKind.EPISODE,
                title = when (ep) {
                    1 -> "启程与异世界入口"
                    6 -> "滚筒星云的回声"
                    12 -> "期中折跃点"
                    24 -> "终章：重返群岛"
                    else -> "第 $ep 章 · 奇异世界见闻"
                },
                index = ep,
                durationMs = 1_440_000L,
                played = ep <= 5,
                progressMs = if (ep == 6) 540_000L else null,
                parentId = "s1",
                thumb = artOf("/sfw/ep_%02d.png".format(ep)),
                stereoHint = StereoHint.MONO,
            )
        }

        return object : QueryableMediaSource {
            override val source = Source(id, name, kind, description)
            override val supportsFilters: Boolean = true
            override val supportsSearch: Boolean = true
            override val usesOpaqueCursor: Boolean = true
            override suspend fun home(): List<Shelf> = listOf(
                Shelf(Category("featured", "精选推荐", gridItems.size), gridItems.take(6)),
            )
            override suspend fun filtersForCategory(categoryId: String): FiltersSpec = sfwFiltersSpec
            override suspend fun browse(categoryId: String, page: Int): MediaPage<Item> = when {
                page > 0 -> MediaPage(emptyList(), null)
                categoryId == MediaSource.ROOT -> MediaPage(folders, null)
                categoryId == "s1" -> MediaPage(s1Episodes, null)
                categoryId == "s2" -> MediaPage(s1Episodes.take(12), null)
                else -> MediaPage(gridItems, null)
            }
            override suspend fun browseScoped(
                spec: SourceBrowseSpec,
                cursor: String?,
                filtersSpec: FiltersSpec?,
            ): MediaPage<Item> {
                if (cursor != null) return MediaPage(emptyList(), null, null)
                if (spec.categoryId == MediaSource.ROOT) return MediaPage(folders, null, null)
                if (spec.categoryId == "s1") return MediaPage(s1Episodes, null, null)
                if (spec.categoryId == "s2") return MediaPage(s1Episodes.take(12), null, null)
                var list = gridItems.toList()
                val q = spec.query.trim().lowercase()
                if (q.isNotEmpty()) {
                    list = list.filter { item ->
                        item.title.lowercase().contains(q) ||
                            item.genres.any { it.lowercase().contains(q) } ||
                            item.tags.any { it.label.lowercase().contains(q) }
                    }
                }
                val filters = spec.selections
                val genre = (filters["genre"] as? FilterSelection.Single)?.value
                if (!genre.isNullOrBlank() && genre != "all") {
                    list = list.filter { genre in it.genres }
                }
                val reqTags = (filters["tags"] as? FilterSelection.Multi)?.values.orEmpty()
                val broad = (filters["broad"] as? FilterSelection.Single)?.value == "true"
                if (reqTags.isNotEmpty()) {
                    list = list.filter { item ->
                        val labels = item.tags.map { it.label }.toSet()
                        if (broad) reqTags.any { it in labels } else reqTags.all { it in labels }
                    }
                }
                val reqBrands = (filters["brands"] as? FilterSelection.Multi)?.values.orEmpty()
                if (reqBrands.isNotEmpty()) {
                    list = list.filter { item -> reqBrands.any { b -> item.subtitle?.contains(b) == true } }
                }
                val dateVal = (filters["date"] as? FilterSelection.Single)?.value
                if (!dateVal.isNullOrBlank() && dateVal.length >= 4 && dateVal.take(4).all { it.isDigit() }) {
                    val yr = dateVal.take(4).toInt()
                    list = list.filter { it.year == yr }
                }
                val sorted = when (spec.sort) {
                    "rating_desc", "most_likes" -> list.sortedByDescending { it.rating ?: 0f }
                    "latest_release", "latest_upload" -> list.sortedByDescending { it.year ?: 0 }
                    else -> list
                }
                return MediaPage(sorted, null, null)
            }
            override suspend fun detail(itemId: String): Item =
                if (itemId == series24.id) series24 else gridItems.firstOrNull { it.id == itemId } ?: gridItems.first()
            override suspend fun playback(itemId: String): PlaybackInfo =
                PlaybackInfo("http://sfw.local/stream/$itemId.mp4", title = itemId)
        }
    }
}
