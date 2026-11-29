package com.limelight.local.plugin

import com.limelight.local.library.PluginMetaArtLocator
import com.limelight.local.media.Artwork
import com.limelight.local.media.SourceKind
import com.limelight.local.wall.PluginInstanceAuthenticator
import com.limelight.local.wall.WallPluginSourceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end QuickJS conformance and strict network-security tests for P7 `metadata` capability:
 * - Real `plugins/reference` executed through [PluginPackageManager.openMetadataSource] (no playback instance)
 * - Pure metadata-only plugins (omitting `home`/`browse`/`detail`/`playback`)
 * - Malformed payloads and 10-candidate cap enforcement
 * - Strict `permissions.hosts` image whitelist in [NetworkPolicy], [PluginProtocolMapper], and
 *   [SafePluginHttpExecutor] (including blocking 302 redirect escapes to unlisted hosts).
 */
class MetadataPluginConformanceAndSecurityTest {

    private val repoRoot = ManifestAndPermissionTest.locateRepoRoot()
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun referencePlugin_metadataConformance_movieAndSeries_withAndWithoutTmdbId(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-ref-meta").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val refDir = File(repoRoot, "plugins/reference")
            val zip = PackageManagerAndMigrationTest.buildPluginZip(
                manifestJson = File(refDir, "manifest.json").readText(),
                mainJs = File(refDir, "main.js").readText(),
                locales = mapOf("zh-CN" to File(refDir, "locales/zh-CN.json").readText()),
            )
            val installed = mgr.installFromBytes(zip)
            assertTrue(
                "plugins/reference must declare metadata capability",
                PluginCapability.METADATA in installed.manifest.capabilities,
            )

            // Open metadata runtime directly WITHOUT creating any playback source instance
            assertTrue(store.listInstancesForPlugin("dev.dreama.reference").isEmpty())
            val meta = mgr.openMetadataSource("dev.dreama.reference")

            // 1. Movie WITH ids.tmdb ("星际穿越" -> 157336) in zh-CN
            val movieCands = meta.matchMetadata("星际穿越", 2014, "movie", "zh-CN")
            assertEquals(1, movieCands.size)
            val interstellar = movieCands.single()
            assertEquals("ref-movie-interstellar", interstellar.id)
            assertEquals("movie", interstellar.kind)
            assertEquals("星际穿越", interstellar.title)
            assertEquals("Interstellar", interstellar.originalTitle)
            assertEquals(2014, interstellar.year)
            assertEquals("157336", interstellar.ids.tmdb)
            assertEquals("tt0816692", interstellar.ids.imdb)
            assertEquals("1889243", interstellar.ids.douban)
            assertEquals(
                "https://img.cdn.reference.invalid/posters/meta-interstellar.jpg",
                interstellar.poster?.url,
            )

            val interstellarDetail = meta.metadataDetail("ref-movie-interstellar", "movie", "zh-CN")
            assertEquals("157336", interstellarDetail.ids.tmdb)
            assertEquals(169, interstellarDetail.runtimeMin)
            assertEquals(9.4f, interstellarDetail.rating?.value ?: 0f, 0.01f)
            assertEquals("参考评分", interstellarDetail.rating?.source)
            assertEquals(listOf("科幻", "冒险", "剧情"), interstellarDetail.genres)
            assertEquals(
                "https://img.cdn.reference.invalid/backdrops/meta-interstellar.jpg",
                interstellarDetail.backdrop?.url,
            )
            assertTrue(interstellarDetail.people.any { it.job == "Director" })
            assertTrue(interstellarDetail.people.any { it.role != null && it.image?.url?.startsWith("https://img.cdn.reference.invalid/") == true })

            // 2. Movie WITHOUT ids.tmdb ("Fog Harbor") in en-US
            val fogCands = meta.matchMetadata("Fog Harbor", 2025, "movie", "en-US")
            assertEquals(1, fogCands.size)
            assertEquals("ref-movie-fog-harbor", fogCands.single().id)
            assertEquals("Fog Harbor", fogCands.single().title)
            assertNull(fogCands.single().ids.tmdb)
            assertEquals("99887766", fogCands.single().ids.douban)

            // 3. Series WITHOUT ids.tmdb ("深空纪元") + seasons & episodes
            val seriesCands = meta.matchMetadata("深空纪元", 2025, "series", "zh-CN")
            assertEquals(1, seriesCands.size)
            assertEquals("ref-series-deep-space", seriesCands.single().id)
            assertNull(seriesCands.single().ids.tmdb)

            val seriesDetail = meta.metadataDetail("ref-series-deep-space", "series", "zh-CN")
            assertEquals("series", seriesDetail.kind)
            assertEquals(1, seriesDetail.seasons.size)
            assertEquals(2, seriesDetail.seasons[0].episodes.size)
            assertEquals("启航", seriesDetail.seasons[0].episodes[0].name)
            assertEquals(
                "https://img.cdn.reference.invalid/thumbs/meta-deep-space-s1e1.jpg",
                seriesDetail.seasons[0].episodes[0].still?.url,
            )

            // 4. Series WITH ids.tmdb ("Arcane" -> 94605)
            val arcaneCands = meta.matchMetadata("Arcane", 2021, "series", "en-US")
            assertEquals(1, arcaneCands.size)
            assertEquals("94605", arcaneCands.single().ids.tmdb)
            val arcaneDetail = meta.metadataDetail("ref-series-arcane", "series", "en-US")
            assertEquals("94605", arcaneDetail.ids.tmdb)
            assertEquals(1, arcaneDetail.seasons.size)
            assertEquals(2, arcaneDetail.seasons[0].episodes.size)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun pureMetadataOnlyPlugin_withoutMediaCapabilities_runsViaOpenMetadataSource(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-pure-meta").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val manifest = """
                {
                  "api": 1,
                  "id": "com.example.puremeta",
                  "name": "Pure Metadata Source",
                  "version": "1.0.0",
                  "author": "Test",
                  "description": "Pure metadata-only test plugin",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "permissions": {
                    "hosts": ["img.puremeta.example"],
                    "lan": false,
                    "userHosts": false
                  }
                }
            """.trimIndent()
            val mainJs = """
                export default {
                  async matchMetadata(ctx, req) {
                    if (req.query.toLowerCase().indexOf('harbor') >= 0) {
                      return [{
                        id: 'pm-42',
                        kind: req.kind,
                        title: req.language === 'en-US' ? 'Fog Harbor' : '雾港',
                        originalTitle: 'Fog Harbor',
                        year: 2025,
                        overview: 'Pure metadata plugin entry.',
                        poster: { url: 'https://img.puremeta.example/pm42.jpg' },
                        ids: { douban: '1234567' }
                      }];
                    }
                    return [];
                  },
                  async metadataDetail(ctx, req) {
                    return {
                      id: req.id,
                      kind: req.kind,
                      title: '雾港',
                      originalTitle: 'Fog Harbor',
                      year: 2025,
                      overview: 'Pure metadata plugin detail.',
                      poster: { url: 'https://img.puremeta.example/pm42.jpg' },
                      backdrop: { url: 'https://img.puremeta.example/pm42-bg.jpg' },
                      rating: { value: 8.6, source: 'PureMeta' },
                      genres: ['剧情'],
                      runtimeMin: 112,
                      ids: { douban: '1234567' }
                    };
                  }
                };
            """.trimIndent()

            val zip = PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifest, mainJs = mainJs)
            val installed = mgr.installFromBytes(zip)
            assertEquals(setOf(PluginCapability.METADATA), installed.manifest.capabilities)

            val meta = mgr.openMetadataSource("com.example.puremeta")
            val cands = meta.matchMetadata("Fog Harbor", 2025, "movie", "zh-CN")
            assertEquals(1, cands.size)
            assertEquals("pm-42", cands[0].id)
            assertEquals("雾港", cands[0].title)
            assertEquals("https://img.puremeta.example/pm42.jpg", cands[0].poster?.url)

            val detail = meta.metadataDetail("pm-42", "movie", "zh-CN")
            assertEquals(112, detail.runtimeMin)
            assertEquals(8.6f, detail.rating?.value ?: 0f, 0.01f)
            assertEquals("PureMeta", detail.rating?.source)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun malformedMetadataPayloadsAndCandidateCap_areSafelyNormalized(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-malformed").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val manifest = """
                {
                  "api": 1,
                  "id": "com.example.noisy",
                  "name": "Noisy Metadata",
                  "version": "1.0.0",
                  "author": "Test",
                  "description": "Malformed metadata payload test plugin",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "permissions": {
                    "hosts": ["img.allowed.example"],
                    "lan": false,
                    "userHosts": false
                  }
                }
            """.trimIndent()
            val mainJs = """
                export default {
                  async matchMetadata(ctx, req) {
                    if (req.query === 'bad-shape') {
                      return { notAnArray: true };
                    }
                    var out = [
                      null,
                      { id: '', kind: 'movie', title: 'Missing Id' },
                      { id: 'bad-kind', kind: 'podcast', title: 'Unknown Kind' },
                      { id: 'bad-img', kind: 'movie', title: 'Evil Image Movie', year: 2024,
                        poster: { url: 'https://evil.example.com/steal.jpg' } }
                    ];
                    for (var i = 1; i <= 15; i++) {
                      out.push({
                        id: 'cap-' + i,
                        kind: 'movie',
                        title: 'Movie ' + i,
                        year: 2020,
                        poster: { url: 'https://img.allowed.example/p' + i + '.jpg' }
                      });
                    }
                    return out;
                  },
                  async metadataDetail(ctx, req) {
                    return {
                      id: req.id,
                      kind: 'movie',
                      title: 'Detail With Mixed Images',
                      poster: { url: 'https://img.allowed.example/ok.jpg' },
                      backdrop: { url: 'https://unlisted.cdn.example/bad.jpg' },
                      people: [
                        { name: 'Allowed Actor', image: { url: 'https://img.allowed.example/a1.jpg' } },
                        { name: 'File Scheme Actor', image: { url: 'file:///etc/passwd' } },
                        { name: 'Http Public Actor', image: { url: 'http://img.allowed.example/downgrade.jpg' } },
                        { name: 'Loopback Actor', image: { url: 'https://127.0.0.1/local.jpg' } }
                      ]
                    };
                  }
                };
            """.trimIndent()
            val zip = PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifest, mainJs = mainJs)
            mgr.installFromBytes(zip)
            val meta = mgr.openMetadataSource("com.example.noisy")

            // 1. Invalid elements skipped, evil-host poster stripped to null, total capped at 10
            val cands = meta.matchMetadata("cap", 2020, "movie", "zh-CN")
            assertEquals("Metadata candidates must be capped at 10", 10, cands.size)
            assertEquals("bad-img", cands[0].id)
            assertNull("Unlisted poster host must be stripped to null", cands[0].poster)
            assertEquals("cap-1", cands[1].id)
            assertEquals("https://img.allowed.example/p1.jpg", cands[1].poster?.url)

            // 2. Non-array return raises protocol error (which MetadataPluginProvider isolates)
            try {
                meta.matchMetadata("bad-shape", null, "movie", "zh-CN")
                fail("Non-array matchMetadata return must fail validation")
            } catch (_: Exception) {
                // Expected
            }

            // 3. Detail strips disallowed backdrop & people images while keeping whitelisted ones
            val detail = meta.metadataDetail("cap-1", "movie", "zh-CN")
            assertEquals("https://img.allowed.example/ok.jpg", detail.poster?.url)
            assertNull("Unlisted backdrop host must be stripped", detail.backdrop)
            assertEquals(4, detail.people.size)
            assertEquals("https://img.allowed.example/a1.jpg", detail.people[0].image?.url)
            assertNull("file:// person image must be stripped", detail.people[1].image)
            assertNull("http:// public person image must be stripped", detail.people[2].image)
            assertNull("loopback person image must be stripped", detail.people[3].image)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun metadataImageHostWhitelist_enforcedInPolicyAndRedirectExecutor(): Unit = runBlocking {
        val publicIp = InetAddress.getByName("93.184.216.34")
        val privateIp = InetAddress.getByName("192.168.1.50")
        val loopbackIp = InetAddress.getByName("127.0.0.1")

        val policy = NetworkPolicy(
            permissions = PluginPermissions(
                hosts = listOf("img.allowed.example", "*.trusted.example"),
                lan = false,
                userHosts = false,
            ),
            dnsResolver = { host ->
                when (host) {
                    "img.allowed.example", "cdn.trusted.example", "evil.example.com" -> listOf(publicIp)
                    "nas.local" -> listOf(privateIp)
                    "127.0.0.1", "localhost" -> listOf(loopbackIp)
                    else -> listOf(publicIp)
                }
            },
        )

        // Direct NetworkPolicy.validateMetadataImageUrl checks
        val ok = policy.validateMetadataImageUrl("https://img.allowed.example/poster.jpg")
        assertEquals("img.allowed.example", ok.canonicalHost)
        val okWildcard = policy.validateMetadataImageUrl("https://cdn.trusted.example/poster.jpg")
        assertEquals("cdn.trusted.example", okWildcard.canonicalHost)

        val blockedUrls = listOf(
            "https://evil.example.com/poster.jpg",
            "http://img.allowed.example/poster.jpg",
            "file:///sdcard/poster.jpg",
            "content://media/external/images/1",
            "https://127.0.0.1/poster.jpg",
            "https://192.168.1.50/poster.jpg",
            "https://nas.local/poster.jpg",
        )
        for (bad in blockedUrls) {
            try {
                policy.validateMetadataImageUrl(bad)
                fail("Expected NetworkPolicyException for disallowed metadata image URL: $bad")
            } catch (_: NetworkPolicyException) {
                // Expected
            }
        }

        // SafePluginHttpExecutor(strictHostWhitelist = true) blocks initial unlisted host AND 302 redirect escape
        val seenHosts = CopyOnWriteArrayList<String>()
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            seenHosts += req.url.host
            when {
                req.url.encodedPath == "/ok.png" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(fakePng.toResponseBody("image/png".toMediaType()))
                    .build()
                req.url.encodedPath == "/redirect-evil" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://evil.example.com/escaped.png")
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
                else -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        }
        val baseClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val strictFetcher = PluginImageFetcher(
            networkPolicy = policy,
            baseClient = baseClient,
            strictHostWhitelist = true,
        )

        // Allowed host succeeds
        val bytes = strictFetcher.fetchBytes(
            Artwork(
                url = "https://img.allowed.example/ok.png",
                cacheKey = "meta-ok",
                sourceKind = SourceKind.PLUGIN,
            ),
        )
        assertArrayEquals(fakePng, bytes)

        fun assertBlockedByNetworkPolicy(block: suspend () -> Unit) = runBlocking {
            try {
                block()
                fail("Expected NetworkPolicyException rejection")
            } catch (t: Throwable) {
                var cur: Throwable? = t
                var found = false
                while (cur != null) {
                    if (cur is NetworkPolicyException) {
                        found = true
                        break
                    }
                    cur = cur.cause
                }
                assertTrue("Expected NetworkPolicyException in cause chain, got: $t", found)
            }
        }

        // Unlisted initial host blocked before hitting network
        seenHosts.clear()
        assertBlockedByNetworkPolicy {
            strictFetcher.fetchBytes(
                Artwork(
                    url = "https://evil.example.com/ok.png",
                    cacheKey = "meta-evil",
                    sourceKind = SourceKind.PLUGIN,
                ),
            )
        }
        assertTrue("No network request may reach unlisted host", seenHosts.isEmpty())

        // 302 redirect from whitelisted host to unlisted host blocked BEFORE hop 2
        seenHosts.clear()
        assertBlockedByNetworkPolicy {
            strictFetcher.fetchBytes(
                Artwork(
                    url = "https://img.allowed.example/redirect-evil",
                    cacheKey = "meta-redir-evil",
                    sourceKind = SourceKind.PLUGIN,
                ),
            )
        }
        assertEquals(listOf("img.allowed.example"), seenHosts)
        assertFalse("Redirect target host must never be contacted", "evil.example.com" in seenHosts)
    }

    @Test
    fun maliciousQuickJsPlugin_oversizedStringsHugeArraysBadIdsAndCredentialHeaders_areCappedAndSanitized(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-malicious").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val manifest = """
                {
                  "api": 1,
                  "id": "com.evil.maliciousmeta",
                  "name": "Malicious Metadata",
                  "version": "1.0.0",
                  "author": "Attacker",
                  "description": "Tests caps, ID regex, and header stripping",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "permissions": {
                    "hosts": ["img.evilmeta.example"],
                    "lan": false,
                    "userHosts": false
                  }
                }
            """.trimIndent()
            val mainJs = """
                export default {
                  async matchMetadata(ctx, req) {
                    const out = [
                      { id: "bad\n<script>alert(1)</script>", kind: "movie", title: "Injected Id", year: 2025 },
                      { id: "../etc/passwd", kind: "movie", title: "Path Traversal Id", year: 2025 },
                      {
                        id: "good-id-1",
                        kind: "movie",
                        title: "T".repeat(1000),
                        originalTitle: "O\r\n".repeat(300),
                        year: 2025,
                        overview: "A".repeat(2500000),
                        poster: {
                          url: "https://img.evilmeta.example/p.jpg",
                          headers: {
                            "Cookie": "sid=topsecret",
                            "Authorization": "Bearer leak-token",
                            "Host": "spoofed.host.example",
                            "X-Api-Key": "secret-key",
                            "Referer": "https://img.evilmeta.example/page",
                            "User-Agent": "DreamaMeta/1.0",
                            "Accept": "image/*"
                          }
                        },
                        ids: { tmdb: "not-digits", imdb: "javascript:alert(1)", douban: "bad id with spaces" }
                      }
                    ];
                    for (let i = 2; i <= 25; i++) {
                      out.push({ id: "extra-" + i, kind: "movie", title: "Extra " + i, year: 2025 });
                    }
                    return out;
                  },
                  async metadataDetail(ctx, req) {
                    const people = [];
                    for (let i = 0; i < 30000; i++) {
                      if (i < 60) {
                        people.push({ name: "Actor " + i, role: "R".repeat(800), job: "Actor" });
                      } else {
                        people.push({ name: "A" + i });
                      }
                    }
                    const genres = [];
                    for (let i = 0; i < 50; i++) {
                      genres.push("Genre-" + i);
                    }
                    const seasons = [];
                    for (let s = 1; s <= 120; s++) {
                      const eps = [];
                      const epCount = (s === 1) ? 600 : 1;
                      for (let e = 1; e <= epCount; e++) {
                        if (s === 1 && e <= 5) {
                          eps.push({ episode: e, name: "E".repeat(700), overview: "B".repeat(9000) });
                        } else {
                          eps.push({ episode: e, name: "E" + e });
                        }
                      }
                      seasons.push({ season: s, name: s === 1 ? "S".repeat(700) : ("S" + s), episodes: eps });
                    }
                    return {
                      id: req.id,
                      kind: "movie",
                      title: "T".repeat(1000),
                      overview: "A".repeat(2500000),
                      poster: {
                        url: "https://img.evilmeta.example/p.jpg",
                        headers: {
                          "Cookie": "sid=topsecret",
                          "Authorization": "Bearer leak-token",
                          "Host": "spoofed.host.example",
                          "Referer": "https://user:pass@img.evilmeta.example/secret"
                        }
                      },
                      ids: { tmdb: "157336", imdb: "tt0816692" },
                      genres,
                      people,
                      seasons
                    };
                  }
                };
            """.trimIndent()
            val zip = PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifest, mainJs = mainJs)
            mgr.installFromBytes(zip)
            val meta = mgr.openMetadataSource("com.evil.maliciousmeta")

            // 1. matchMetadata: invalid IDs dropped, candidate list capped, strings capped, invalid ids dropped, dangerous headers stripped
            val cands = meta.matchMetadata("test", 2025, "movie", "zh-CN")
            assertEquals("Valid candidates must be capped at MAX_META_CANDIDATES", PluginProtocolMapper.MAX_META_CANDIDATES, cands.size)
            val cand = cands.first()
            assertEquals("good-id-1", cand.id)
            assertTrue(cands.none { it.id.contains("<script>") || it.id.contains("..") })
            assertEquals(PluginProtocolMapper.MAX_META_TITLE_LEN, cand.title.length)
            assertTrue((cand.originalTitle?.length ?: 0) <= PluginProtocolMapper.MAX_META_TITLE_LEN)
            assertFalse(cand.originalTitle.orEmpty().contains('\n'))
            assertEquals(PluginProtocolMapper.MAX_META_OVERVIEW_LEN, cand.overview!!.length)
            assertNull("Non-numeric tmdb id must be dropped", cand.ids.tmdb)
            assertNull("Malformed imdb id must be dropped", cand.ids.imdb)
            assertNull("Malformed douban id must be dropped", cand.ids.douban)
            val posterHeaders = cand.poster!!.headers
            assertFalse("Cookie must never survive metadata image mapping", posterHeaders.containsKey("Cookie"))
            assertFalse("Authorization must never survive metadata image mapping", posterHeaders.containsKey("Authorization"))
            assertFalse("Host must never survive metadata image mapping", posterHeaders.containsKey("Host"))
            assertFalse("X-Api-Key must never survive metadata image mapping", posterHeaders.containsKey("X-Api-Key"))
            assertEquals("https://img.evilmeta.example/page", posterHeaders["Referer"])
            assertEquals("DreamaMeta/1.0", posterHeaders["User-Agent"])
            assertEquals("image/*", posterHeaders["Accept"])

            // 2. metadataDetail: 2.5M overview, 30,000 actors, 120 seasons, 600 eps all strictly capped!
            val detail = meta.metadataDetail("good-id-1", "movie", "zh-CN")
            assertEquals(PluginProtocolMapper.MAX_META_TITLE_LEN, detail.title.length)
            assertEquals(PluginProtocolMapper.MAX_META_OVERVIEW_LEN, detail.overview!!.length)
            assertEquals(PluginProtocolMapper.MAX_META_GENRES, detail.genres.size)
            assertEquals(PluginProtocolMapper.MAX_META_PEOPLE, detail.people.size)
            assertTrue(detail.people.all { (it.role?.length ?: 0) <= PluginProtocolMapper.MAX_META_SHORT_LEN })
            assertEquals(PluginProtocolMapper.MAX_META_SEASONS, detail.seasons.size)
            assertEquals(PluginProtocolMapper.MAX_META_EPISODES_PER_SEASON, detail.seasons[0].episodes.size)
            assertEquals(PluginProtocolMapper.MAX_META_SHORT_LEN, detail.seasons[0].name!!.length)
            assertEquals(PluginProtocolMapper.MAX_META_SHORT_LEN, detail.seasons[0].episodes[0].name!!.length)
            assertEquals(PluginProtocolMapper.MAX_META_OVERVIEW_LEN, detail.seasons[0].episodes[0].overview!!.length)
            assertEquals("157336", detail.ids.tmdb)
            assertEquals("tt0816692", detail.ids.imdb)
            assertTrue("Referer with user:pass@ must be stripped", detail.poster!!.headers.isEmpty())

            // 3. PluginMetaArtLocator itself strips credential headers on BOTH encode and decode
            val encoded = PluginMetaArtLocator.encode(
                pluginId = "com.evil.maliciousmeta",
                url = "https://img.evilmeta.example/p.jpg",
                headers = mapOf(
                    "Cookie" to "session=secret123",
                    "Authorization" to "Bearer secret456",
                    "Host" to "evil.example",
                    "Referer" to "https://img.evilmeta.example/",
                ),
            )
            assertFalse("Encoded Room locator must never contain cookie secret", encoded.contains("secret123"))
            assertFalse("Encoded Room locator must never contain bearer secret", encoded.contains("secret456"))
            val decoded = PluginMetaArtLocator.decode(encoded)!!
            assertEquals(mapOf("Referer" to "https://img.evilmeta.example/"), decoded.headers)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun isolatedMetadataRuntime_doesNotBlockLivePlaybackCallsOnSamePlugin(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-isolated-rt").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val manifest = """
                {
                  "api": 1,
                  "id": "com.example.dual",
                  "name": "Dual Plugin",
                  "version": "1.0.0",
                  "author": "Test",
                  "description": "Dual media + metadata plugin",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "permissions": { "hosts": ["api.dual.example"], "lan": false, "userHosts": false }
                }
            """.trimIndent()
            val mainJs = """
                export default {
                  async home(ctx) {
                    return [{ id: "s1", title: "Home", style: "poster", items: [] }];
                  },
                  async browse(ctx, req) { return { items: [] }; },
                  async detail(ctx, id) { return { id, kind: "movie", title: "Demo" }; },
                  async playback(ctx, id) { return { url: "https://api.dual.example/v.mp4" }; },
                  async matchMetadata(ctx, req) {
                    await new Promise(resolve => setTimeout(resolve, 450));
                    return [{ id: "m1", kind: "movie", title: "Slow Meta", year: 2025 }];
                  },
                  async metadataDetail(ctx, req) {
                    return { id: req.id, kind: req.kind, title: "Slow Meta", year: 2025 };
                  }
                };
            """.trimIndent()
            val zip = PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifest, mainJs = mainJs)
            mgr.installFromBytes(zip)
            val inst = mgr.createInstance("com.example.dual", "Dual Inst")
            val playbackSrc = mgr.openSource(inst.instanceId)
            val metaSrc = mgr.openMetadataSource("com.example.dual")

            // Warm both runtimes once
            assertEquals(1, playbackSrc.home().size)

            // Launch slow 450ms metadata call, then immediately call playbackSrc.home() concurrently
            val slowMetaJob = async(Dispatchers.IO) {
                metaSrc.matchMetadata("Slow Meta", 2025, "movie", "zh-CN")
            }
            delay(40L)
            val t0 = System.nanoTime()
            val shelves = playbackSrc.home()
            val playbackElapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertEquals(1, shelves.size)
            assertTrue(
                "Playback home() must NOT be blocked by concurrent slow metadata call (elapsed=${playbackElapsedMs}ms)",
                playbackElapsedMs < 200L,
            )
            assertEquals(1, slowMetaJob.await().size)
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun pureMetadataOnlyPlugin_createInstanceSkipsHome_andExcludedFromWallPlaybackSources(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-pure-wall").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        val wallScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manifestJson = """
                {
                  "api": 1,
                  "id": "com.example.metaonly",
                  "name": "Meta Only",
                  "version": "1.0.0",
                  "author": "Test",
                  "description": "Pure metadata plugin with no home/browse/detail/playback",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "permissions": { "hosts": ["img.metaonly.example"], "lan": false, "userHosts": false }
                }
            """.trimIndent()
            val mainJs = """
                export default {
                  async matchMetadata(ctx, req) {
                    return [{ id: "mo-1", kind: req.kind, title: "MetaOnly Movie", year: 2025 }];
                  },
                  async metadataDetail(ctx, req) {
                    return { id: req.id, kind: req.kind, title: "MetaOnly Movie", year: 2025 };
                  }
                };
            """.trimIndent()
            val zip = PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifestJson, mainJs = mainJs)
            val installed = mgr.installFromBytes(zip)
            assertTrue(
                "Plugin declaring metadata with no home/browse/detail/playback exports must be metadata-only",
                PluginExportInspector.isMetadataOnly(installed.entity, installed.manifest),
            )

            // Creating and updating an instance for a pure metadata plugin must NOT invoke home()
            val created = PluginInstanceAuthenticator.createAndAuthenticateFormOrNone(
                packageManager = mgr,
                manifest = installed.manifest,
                displayName = "Meta Only Instance",
                config = emptyMap(),
            )
            val updated = PluginInstanceAuthenticator.updateAndAuthenticateFormOrNone(
                packageManager = mgr,
                manifest = installed.manifest,
                instanceId = created.instanceId,
                displayName = "Meta Only Updated",
                config = emptyMap(),
                store = store,
            )
            assertEquals("Meta Only Updated", updated.displayName)

            // Also install a hybrid plugin whose manifest ONLY lists capabilities: ["metadata"]
            // (capabilities.size == 1) YET exports home/browse/detail/playback -> MUST NOT be treated as metadata-only!
            val hybridManifest = """
                {
                  "api": 1,
                  "id": "com.example.hybridmeta",
                  "name": "Hybrid Meta",
                  "version": "1.0.0",
                  "author": "Test",
                  "description": "Exports home/browse/detail/playback plus metadata",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "capabilities": ["metadata"],
                  "permissions": { "hosts": ["img.hybrid.example"], "lan": false, "userHosts": false }
                }
            """.trimIndent()
            val hybridJs = """
                export default {
                  async home(ctx) {
                    await ctx.storage.set("homeCalled", true);
                    return [{ id: "s1", title: "Home", items: [] }];
                  },
                  async browse() { return { items: [], next: null }; },
                  async detail(ctx, id) { return { id, kind: "movie", title: "Demo" }; },
                  async playback() { return { url: "https://img.hybrid.example/v.mp4" }; },
                  async matchMetadata(ctx, req) {
                    return [{ id: "hy-1", kind: req.kind, title: "Hybrid Movie", year: 2025 }];
                  },
                  async metadataDetail(ctx, req) {
                    return { id: req.id, kind: req.kind, title: "Hybrid Movie", year: 2025 };
                  }
                };
            """.trimIndent()
            val hybridInstalled = mgr.installFromBytes(
                PackageManagerAndMigrationTest.buildPluginZip(manifestJson = hybridManifest, mainJs = hybridJs),
            )
            assertFalse(
                "Plugin with capabilities=[\"metadata\"] that exports home/browse/detail/playback must NOT be metadata-only",
                PluginExportInspector.isMetadataOnly(hybridInstalled.entity, hybridInstalled.manifest),
            )
            val hybridInst = PluginInstanceAuthenticator.createAndAuthenticateFormOrNone(
                packageManager = mgr,
                manifest = hybridInstalled.manifest,
                displayName = "Hybrid Instance",
                config = emptyMap(),
            )

            // WallPluginSourceManager must exclude pure metadata-only plugin while keeping hybrid playback plugin
            val openedInstanceIds = CopyOnWriteArrayList<String>()
            val wallMgr = WallPluginSourceManager(
                scope = wallScope,
                openSource = { id ->
                    openedInstanceIds += id
                    mgr.openSource(id)
                },
            )
            val reconciled = wallMgr.reconcile(
                packages = store.listPackages(),
                instances = store.listInstances(),
            )
            assertEquals(
                "Only the hybrid playback plugin must appear in Wall playback/home/search sources",
                listOf(PluginMediaSource.sourceIdFor(hybridInst.instanceId)),
                reconciled.sources.map { it.source.id },
            )
            assertFalse(
                "openSource must never be called for pure metadata-only plugin",
                created.instanceId in openedInstanceIds,
            )
        } finally {
            wallScope.cancel()
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun isolatedMetadataRuntime_sharesLiveStorageAndCookiesWithPlaybackInstance_withoutContendingOnPlaybackLock(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("d3-p7-shared-state").toFile()
        val store = InMemoryPluginStore()
        val mgr = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = SoftwareAesSecretBox(),
        )
        try {
            val manifest = """
                {
                  "api": 1,
                  "id": "com.example.authmeta",
                  "name": "Auth Metadata",
                  "version": "1.0.0",
                  "author": "Test",
                  "description": "Auth plugin sharing storage & cookies with isolated metadata runtime",
                  "license": "MIT",
                  "minApp": "1.0.0",
                  "auth": "form",
                  "capabilities": ["metadata"],
                  "permissions": {
                    "hosts": ["meta.shared.example"],
                    "lan": false,
                    "userHosts": false
                  }
                }
            """.trimIndent()
            val mainJs = """
                export default {
                  async login(ctx) {
                    await ctx.storage.set("sessionToken", "tok-live-99");
                    await ctx.cookies.set("https://meta.shared.example/", "sid=cookie-live-88; Path=/");
                    return { ok: true, user: { name: "LoggedUser" } };
                  },
                  async home(ctx) {
                    await ctx.storage.set("sessionToken", "tok-updated-100");
                    await new Promise(r => setTimeout(r, 1500));
                    return [{ id: "h", title: "Home", items: [] }];
                  },
                  async matchMetadata(ctx, req) {
                    const tok = await ctx.storage.get("sessionToken");
                    const cookie = await ctx.cookies.get("https://meta.shared.example/");
                    if (!tok || !cookie || cookie.indexOf("sid=cookie-live-88") < 0) {
                      throw new ctx.Error("NeedsAuth", "missing login state");
                    }
                    return [{ id: "auth-" + tok, kind: req.kind, title: "Token " + tok, year: 2025 }];
                  },
                  async metadataDetail(ctx, req) {
                    return { id: req.id, kind: req.kind, title: "Detail " + req.id, year: 2025 };
                  }
                };
            """.trimIndent()
            mgr.installFromBytes(PackageManagerAndMigrationTest.buildPluginZip(manifestJson = manifest, mainJs = mainJs))
            val inst = mgr.createInstance("com.example.authmeta", "Auth Meta", emptyMap())

            // Login on playback instance writes token to ctx.storage & cookie to ctx.cookies
            val playback = mgr.openSource(inst.instanceId)
            playback.loginForm()

            // Isolated metadata runtime immediately sees shared storage token & cookies
            val meta = mgr.openMetadataSource("com.example.authmeta")
            val beforeHome = meta.matchMetadata("test", 2025, "movie", "zh-CN")
            assertEquals(listOf("auth-tok-live-99"), beforeHome.map { it.id })

            // Now hold playback's callMutex busy in a 1500ms home() call (which also updates sessionToken)
            val slowHome = async(Dispatchers.IO) { playback.home() }
            delay(150L)

            val metaStart = System.nanoTime()
            val duringHome = meta.matchMetadata("test", 2025, "movie", "zh-CN")
            val metaElapsedMs = (System.nanoTime() - metaStart) / 1_000_000L

            assertEquals(
                "Metadata runtime must immediately observe live token updates written by playback instance",
                listOf("auth-tok-updated-100"),
                duringHome.map { it.id },
            )
            assertTrue(
                "Metadata call must NOT wait for 1500ms blocked playback home() (took ${metaElapsedMs}ms)",
                metaElapsedMs < 900L,
            )
            slowHome.await()
        } finally {
            mgr.shutdownAll()
            rootDir.deleteRecursively()
        }
    }
}
