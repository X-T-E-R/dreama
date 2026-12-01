// Comprehensive end-to-end QuickJS sandbox tests for all 5 public media source plugins:
// 1. plugins/jellyfin (Jellyfin 10.8-12.x & Emby 4.7-4.9+ dual-stack, honest Dreama identity +
//    optional custom User-Agent, lossless audio DirectPlay, MediaSegments / Chapters, 3D tag
//    detection, BoxSets, next-episode)
// 2. plugins/plex (plex.tv PIN/QR + manual token, DirectPlay & Universal Transcode HLS, sidecar subs,
//    Intro/Credits Markers, /:/timeline progress & scrobble)
// 3. plugins/openlist (OpenList/AList v3 auth, strictly lazy fs/list, fs/get driver headers & anti-leak,
//    automatic sibling subtitles, .strm resolution, 3D/4K badges, search & recent history)
// 4. plugins/stremio (Multi-addon bundle: Cinemeta catalog/meta + Debrid HTTP streams + OpenSubtitles,
//    P2P torrent filtering, proxyHeaders, multi-season series, dynamic genre filters)
// 5. plugins/iptv (Remote & pasted M3U/M3U8/.strm, #EXTINF/#EXTGRP/#EXTVLCOPT/#KODIPROP/pipe headers,
//    group shelves, duplicate channel multi-line backup failover, live vs VOD)

import assert from 'node:assert/strict';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { checkPlugin, loadPluginSource } from '../src/check.js';
import { PluginCallError, QuickJsPluginHost } from '../src/runtime.js';
import { validateProtocolType } from '../src/schema.js';
import { PluginStorage } from '../src/storage.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '../../..');
const PLUGINS_DIR = path.join(REPO_ROOT, 'plugins');

function jsonResp(data, status = 200, headers = {}) {
  return {
    status,
    headers: { 'content-type': 'application/json', ...headers },
    setCookies: [],
    body: Buffer.from(JSON.stringify(data), 'utf8'),
  };
}

function textResp(text, status = 200, contentType = 'text/plain; charset=utf-8') {
  return {
    status,
    headers: { 'content-type': contentType },
    setCookies: [],
    body: Buffer.from(text, 'utf8'),
  };
}

/* ========================================================================== */
/* 1. Jellyfin & Emby Dual-Stack Flagship                                     */
/* ========================================================================== */

test('jellyfin v2: Emby 4.8 /emby auto-probe, honest Dreama identity, lossless DirectPlay, MediaSegments/Chapters, 3D & BoxSets', async () => {
  const jfDir = path.join(PLUGINS_DIR, 'jellyfin');
  const loaded = await loadPluginSource(jfDir);

  // --- Part A: Emby 4.8.10 on /emby prefix with default honest Dreama identity ---
  const embyCalls = [];
  const embyAuthHeaders = [];
  const embyUserAgents = [];
  const embyPlaybackBodies = [];

  const embyTransport = async ({ url, method, headers, body }) => {
    const p = url.pathname;
    embyCalls.push(`${method} ${p}`);
    if (p === '/System/Info/Public') {
      // Simulate reverse-proxied Emby mounted only under /emby
      return jsonResp({ message: 'Not Found' }, 404);
    }
    if (p === '/emby/System/Info/Public') {
      return jsonResp({ ProductName: 'Emby Server', Version: '4.8.10.0', ServerName: 'PrivateEmby' });
    }
    if (p === '/emby/Users/AuthenticateByName' && method === 'POST') {
      embyAuthHeaders.push(String(headers.Authorization || ''));
      embyUserAgents.push(String(headers['User-Agent'] || ''));
      return jsonResp({
        AccessToken: 'emby-secret-token-xyz',
        ServerId: 'srv-emby-1',
        User: { Id: 'u-emby-1', Name: 'EmbyVIP' },
      });
    }
    assert.ok(String(headers.Authorization || '').includes('Client="Dreama"'), 'Must report honest Client="Dreama"');
    assert.ok(String(headers['X-Emby-Authorization'] || '').includes('Token="emby-secret-token-xyz"'), 'Must send X-Emby-Authorization on Emby');
    assert.equal(headers['User-Agent'], undefined);

    if (p === '/emby/Users/u-emby-1/Views') {
      return jsonResp({
        Items: [{ Id: 'v-movies', Name: '4K原盘', Type: 'CollectionFolder', CollectionType: 'movies' }],
      });
    }
    if (p === '/emby/Users/u-emby-1/Items/Resume') return jsonResp({ Items: [] });
    if (p === '/emby/Shows/NextUp') return jsonResp({ Items: [] });
    if (p === '/emby/Users/u-emby-1/Items/Latest') {
      return jsonResp([
        {
          Id: 'm-mvc',
          Name: 'Avatar 3D MVC',
          Type: 'Movie',
          ProductionYear: 2009,
          Video3DFormat: 'MVC',
          RunTimeTicks: 97_200_000_000,
          MediaSources: [{
            Id: 'ms-mvc',
            MediaStreams: [
              { Type: 'Video', Index: 0, Codec: 'h264', Width: 1920, Height: 1080 },
              { Type: 'Audio', Index: 1, Codec: 'truehd', Language: 'eng' },
            ],
          }],
        },
      ]);
    }
    if (p === '/emby/Users/u-emby-1/Items') {
      const qs = url.searchParams;
      if (qs.get('Filters') === 'IsFavorite') {
        return jsonResp({
          Items: [{ Id: 'box-1', Name: '漫威宇宙合集', Type: 'BoxSet', ChildCount: 2 }],
          TotalRecordCount: 1,
        });
      }
      if (qs.get('ParentId') === 'box-1') {
        return jsonResp({
          Items: [
            { Id: 'm-sbs', Name: 'Dune 3D HSBS', Type: 'Movie', Video3DFormat: 'HalfSideBySide', RunTimeTicks: 90_000_000_000 },
            { Id: 'm-ou', Name: 'Gravity 3D TAB', Type: 'Movie', Video3DFormat: 'FullTopAndBottom', RunTimeTicks: 54_000_000_000 },
          ],
          TotalRecordCount: 2,
        });
      }
      return jsonResp({ Items: [], TotalRecordCount: 0 });
    }
    if (p === '/emby/Users/u-emby-1/Items/box-1') {
      return jsonResp({ Id: 'box-1', Name: '漫威宇宙合集', Type: 'BoxSet', ChildCount: 2 });
    }
    if (p === '/emby/Users/u-emby-1/Items/m-sbs') {
      return jsonResp({
        Id: 'm-sbs',
        Name: 'Dune 3D HSBS',
        Type: 'Movie',
        Video3DFormat: 'HalfSideBySide',
        RunTimeTicks: 90_000_000_000,
        Chapters: [
          { Name: 'Opening Intro', StartPositionTicks: 0 },
          { Name: 'Part 1', StartPositionTicks: 900_000_000 },
          { Name: 'End Credits', StartPositionTicks: 84_000_000_000 },
        ],
      });
    }
    if (p === '/emby/Items/m-sbs/PlaybackInfo' && method === 'POST') {
      embyPlaybackBodies.push(JSON.parse(body.toString('utf8')));
      return jsonResp({
        PlaySessionId: 'ps-emby-1',
        MediaSources: [{
          Id: 'ms-sbs',
          SupportsDirectPlay: true,
          DirectStreamUrl: 'https://cdn-115.example.net/stream/dune.mkv?ApiKey=leaked',
          RunTimeTicks: 90_000_000_000,
          Video3DFormat: 'HalfSideBySide',
          MediaStreams: [
            { Type: 'Video', Index: 0, Codec: 'hevc', Width: 3840, Height: 2160 },
            { Type: 'Audio', Index: 1, Codec: 'truehd', Language: 'eng', DisplayTitle: 'English TrueHD 7.1' },
          ],
        }],
      });
    }
    return jsonResp({ message: `unhandled: ${p}` }, 404);
  };

  const embyHost = new QuickJsPluginHost({
    manifest: loaded.manifest,
    mainJs: loaded.mainJs,
    locale: loaded.locale,
    storage: new PluginStorage(),
    config: {
      server: 'http://192.168.1.60:8096',
      username: 'vip',
      password: 'pw',
      quality: 'direct',
      serverType: 'auto',
    },
    dnsResolver: async () => ['192.168.1.60'],
    transportOverride: embyTransport,
    logSink: () => {},
  });

  try {
    const login = await embyHost.invoke('login');
    assert.equal(login.ok, true);
    assert.equal(login.user.name, 'EmbyVIP');
    assert.ok(embyCalls.includes('GET /emby/System/Info/Public'));

    const shelves = await embyHost.invoke('home');
    assert.equal(validateProtocolType('HomeResult', shelves).valid, true);
    const favShelf = shelves.find((s) => s.id === 'jf-favorites');
    assert.ok(favShelf && favShelf.items[0].id === 'box-1');
    const latestShelf = shelves.find((s) => s.id === 'jf-latest-v-movies');
    assert.equal(latestShelf.items[0].stereo, '2d', 'MVC must map to 2d, never mvhevc');
    assert.ok(latestShelf.items[0].badges.includes('MVC'));
    assert.ok(latestShelf.items[0].badges.includes('TrueHD'));

    const box = await embyHost.invoke('detail', { itemId: 'box-1' });
    assert.equal(box.episodes.length, 2);
    assert.equal(box.episodes[0].stereo, 'sbs');
    assert.equal(box.episodes[1].stereo, 'ou');

    await embyHost.invoke('detail', { itemId: 'm-sbs' });
    const pb = await embyHost.invoke('playback', { itemId: 'm-sbs' });
    assert.equal(validateProtocolType('PlaybackInfo', pb).valid, true);
    assert.equal(pb.stereo, 'sbs');
    assert.equal(pb.next, 'm-ou', 'BoxSet sibling chaining sets next');
    assert.equal(pb.url, 'https://cdn-115.example.net/stream/dune.mkv', 'ApiKey must be stripped');
    assert.equal(pb.headers.Authorization, undefined, 'Must NEVER leak Emby Authorization to cross-origin CDN');
    assert.equal(pb.headers['User-Agent'], undefined);
    assert.equal(pb.chapters.length, 3);
    assert.equal(pb.chapters[0].kind, 'intro');
    assert.equal(pb.chapters[2].kind, 'credits');

    const audioCodecs = embyPlaybackBodies[0].DeviceProfile.DirectPlayProfiles[0].AudioCodec.split(',');
    for (const lossless of ['truehd', 'dts', 'dtshd', 'mlp', 'flac', 'pcm_s24le', 'alac']) {
      assert.ok(audioCodecs.includes(lossless), `Expected lossless audio codec ${lossless} in DirectPlayProfiles`);
    }
  } finally {
    await embyHost.dispose();
  }

  // --- Part B: Jellyfin 10.10 /MediaSegments/{itemId} IntroSkipper + custom UA ---
  const jf1010Transport = async ({ url, method, headers }) => {
    const p = url.pathname;
    if (p === '/System/Info/Public') return jsonResp({ ProductName: 'Jellyfin Server', Version: '10.10.3' });
    if (p === '/Users/AuthenticateByName' && method === 'POST') {
      assert.equal(headers['User-Agent'], 'MyQuestCinema/2.0');
      assert.ok(String(headers.Authorization || '').includes('Client="Dreama"'));
      return jsonResp({ AccessToken: 'jf10-tok', User: { Id: 'u10', Name: 'JF10' } });
    }
    if (p === '/Items/ep-1/PlaybackInfo') {
      return jsonResp({
        PlaySessionId: 'ps-jf10',
        MediaSources: [{
          Id: 'ms-ep1',
          SupportsDirectPlay: true,
          RunTimeTicks: 14_400_000_000,
          MediaStreams: [{ Type: 'Video', Index: 0, Codec: 'av1', Width: 1920, Height: 1080 }],
        }],
      });
    }
    if (p === '/MediaSegments/ep-1') {
      return jsonResp({
        Items: [
          { Type: 'Intro', StartTicks: 150_000_000, EndTicks: 1_050_000_000 },
          { Type: 'Outro', StartTicks: 13_200_000_000, EndTicks: 14_400_000_000 },
        ],
      });
    }
    return jsonResp({}, 404);
  };

  const jfHost = new QuickJsPluginHost({
    manifest: loaded.manifest,
    mainJs: loaded.mainJs,
    locale: loaded.locale,
    storage: new PluginStorage(),
    config: {
      server: 'http://192.168.1.61:8096',
      username: 'jf',
      password: 'pw',
      customUserAgent: 'MyQuestCinema/2.0',
    },
    dnsResolver: async () => ['192.168.1.61'],
    transportOverride: jf1010Transport,
    logSink: () => {},
  });

  try {
    await jfHost.invoke('login');
    const pb = await jfHost.invoke('playback', { itemId: 'ep-1' });
    assert.equal(validateProtocolType('PlaybackInfo', pb).valid, true);
    assert.equal(pb.chapters.length, 2);
    assert.deepEqual(pb.chapters[0], { title: '片头', startMs: 15000, endMs: 105000, kind: 'intro' });
    assert.deepEqual(pb.chapters[1], { title: '片尾', startMs: 1320000, endMs: 1440000, kind: 'credits' });
    assert.equal(pb.headers['User-Agent'], 'MyQuestCinema/2.0');
  } finally {
    await jfHost.dispose();
  }
});

/* ========================================================================== */
/* 2. Plex Media Server (dev.dreama.plex)                                     */
/* ========================================================================== */

test('plex plugin: PIN/QR OAuth + manual token, checkPlugin, DirectPlay/HLS transcode, Markers, sidecar subs, timeline & scrobble', async () => {
  const plexDir = path.join(PLUGINS_DIR, 'plex');
  const loaded = await loadPluginSource(plexDir);

  let pinStep = 0;
  const timelines = [];
  const scrobbles = [];

  const mockTransport = async ({ url, method, headers }) => {
    const p = url.pathname;
    const qs = url.searchParams;

    if (url.hostname === 'plex.tv') {
      if (p === '/api/v2/pins' && method === 'POST') {
        return jsonResp({ id: 9001, code: 'Q3SV', expiresIn: 900 });
      }
      if (p === '/api/v2/pins/9001') {
        pinStep += 1;
        if (pinStep === 1) return jsonResp({ id: 9001, code: 'Q3SV', authToken: null });
        return jsonResp({ id: 9001, code: 'Q3SV', authToken: 'plex-pin-token-777' });
      }
      if (p === '/api/v2/user') {
        assert.equal(headers['X-Plex-Token'], 'plex-pin-token-777');
        return jsonResp({ username: 'quest_viewer', title: 'Quest Viewer', thumb: 'https://plex.tv/users/avatar.png' });
      }
    }

    const tok = headers['X-Plex-Token'];
    if (tok !== 'plex-pin-token-777' && tok !== 'manual-plex-token') {
      return jsonResp({ error: 'Unauthorized' }, 401);
    }

    if (p === '/hubs/continueWatching') {
      return jsonResp({
        MediaContainer: {
          Metadata: [{
            ratingKey: '101',
            type: 'movie',
            title: 'Blade Runner 2049',
            year: 2017,
            thumb: '/library/metadata/101/thumb/1',
            art: '/library/metadata/101/art/1',
            duration: 9_840_000,
            viewOffset: 1_800_000,
            Media: [{
              width: 3840, height: 2160, videoResolution: '4k', videoCodec: 'hevc', audioCodec: 'truehd', container: 'mkv',
              Part: [{ key: '/library/parts/101/file.mkv', file: '/movies/Blade.Runner.2049.4K.HSBS.mkv' }],
            }],
          }],
        },
      });
    }
    if (p === '/library/sections') {
      return jsonResp({
        MediaContainer: {
          Directory: [
            { key: '1', type: 'movie', title: 'Movies' },
            { key: '2', type: 'show', title: 'TV Shows' },
            { key: '3', type: 'artist', title: 'Music' },
          ],
        },
      });
    }
    if (p === '/library/sections/1/recentlyAdded' || p === '/library/sections/1/all') {
      return jsonResp({
        MediaContainer: {
          totalSize: 1,
          Metadata: [{
            ratingKey: '101',
            type: 'movie',
            title: 'Blade Runner 2049',
            year: 2017,
            audienceRating: 8.1,
            thumb: '/library/metadata/101/thumb/1',
            duration: 9_840_000,
          }],
        },
      });
    }
    if (p === '/library/sections/2/recentlyAdded' || p === '/library/sections/2/all') {
      return jsonResp({
        MediaContainer: {
          totalSize: 1,
          Metadata: [{ ratingKey: '200', type: 'show', title: 'Severance', year: 2022, leafCount: 9 }],
        },
      });
    }
    if (p === '/library/metadata/101') {
      return jsonResp({
        MediaContainer: {
          Metadata: [{
            ratingKey: '101',
            type: 'movie',
            title: 'Blade Runner 2049',
            year: 2017,
            summary: 'A young blade runner discovers a long-buried secret.',
            duration: 9_840_000,
            viewOffset: 1_800_000,
            Genre: [{ tag: 'Sci-Fi' }, { tag: 'Drama' }],
            Director: [{ tag: 'Denis Villeneuve' }],
            Role: [{ tag: 'Ryan Gosling', role: 'K' }],
            Marker: [
              { type: 'intro', startTimeOffset: 5_000, endTimeOffset: 95_000 },
              { type: 'credits', startTimeOffset: 9_300_000, endTimeOffset: 9_840_000 },
            ],
            Media: [{
              width: 3840, height: 2160, videoResolution: '4k', videoCodec: 'hevc', audioCodec: 'truehd', bitrate: 48000, container: 'mkv',
              Part: [{
                key: '/library/parts/101/1700000/file.mkv',
                file: '/movies/Blade.Runner.2049.4K.HSBS.mkv',
                Stream: [
                  { id: '1', streamType: 1, codec: 'hevc', colorTrc: 'smpte2084' },
                  { id: '2', streamType: 2, codec: 'truehd', languageCode: 'eng', displayTitle: 'English TrueHD 7.1' },
                  { id: '3', streamType: 3, codec: 'ass', languageCode: 'zh', displayTitle: '简体特效 ASS', key: '/library/streams/3', default: true },
                ],
              }],
            }],
          }],
        },
      });
    }
    if (p === '/library/metadata/200') {
      return jsonResp({ MediaContainer: { Metadata: [{ ratingKey: '200', type: 'show', title: 'Severance', year: 2022 }] } });
    }
    if (p === '/library/metadata/200/children') {
      return jsonResp({ MediaContainer: { Metadata: [{ ratingKey: '201', type: 'season', title: 'Season 1', index: 1, parentRatingKey: '200' }] } });
    }
    if (p === '/library/metadata/201') {
      return jsonResp({ MediaContainer: { Metadata: [{ ratingKey: '201', type: 'season', title: 'Season 1', index: 1, parentRatingKey: '200' }] } });
    }
    if (p === '/library/metadata/201/children') {
      return jsonResp({
        MediaContainer: {
          Metadata: [
            { ratingKey: '202', type: 'episode', title: 'Good News About Hell', index: 1, parentIndex: 1, grandparentTitle: 'Severance', parentRatingKey: '201', duration: 3_400_000 },
            { ratingKey: '203', type: 'episode', title: 'Half Loop', index: 2, parentIndex: 1, grandparentTitle: 'Severance', parentRatingKey: '201', duration: 3_300_000 },
          ],
        },
      });
    }
    if (p === '/library/metadata/202') {
      return jsonResp({
        MediaContainer: {
          Metadata: [{
            ratingKey: '202', type: 'episode', title: 'Good News About Hell', duration: 3_400_000,
            Media: [{ width: 1920, height: 1080, videoCodec: 'h264', Part: [{ key: '/library/parts/202/ep1.mp4', Stream: [] }] }],
          }],
        },
      });
    }
    if (p === '/hubs/search') {
      return jsonResp({
        MediaContainer: {
          Hub: [{
            Metadata: [
              { ratingKey: '101', type: 'movie', title: 'Blade Runner 2049', year: 2017 },
              { ratingKey: '200', type: 'show', title: 'Severance', year: 2022 },
            ],
          }],
        },
      });
    }
    if (p === '/:/timeline') {
      timelines.push(Object.fromEntries(qs.entries()));
      return textResp('', 200);
    }
    if (p === '/:/scrobble' || p === '/:/unscrobble') {
      scrobbles.push({ path: p, key: qs.get('key') });
      return textResp('', 200);
    }
    return jsonResp({ error: `unhandled: ${p}` }, 404);
  };

  const plexDns = async (h) => {
    if (h === 'plex.tv') return ['99.83.190.102'];
    if (h === '192.168.1.70') return ['192.168.1.70'];
    return ['93.184.216.34'];
  };

  // Run full d3plugin checkPlugin with manual token config
  const chk = await checkPlugin(plexDir, {
    config: { server: 'http://192.168.1.70:32400', token: 'manual-plex-token', quality: 'direct' },
    dnsResolver: plexDns,
    transportOverride: mockTransport,
  });
  assert.equal(chk.ok, true, `plex checkPlugin failed: ${chk.errors.join('; ')}`);

  // Reset PIN counter and test full PIN/QR login + playback + timeline + scrobble flow
  pinStep = 0;
  const host = new QuickJsPluginHost({
    manifest: loaded.manifest,
    mainJs: loaded.mainJs,
    locale: loaded.locale,
    storage: new PluginStorage(),
    config: { server: 'http://192.168.1.70:32400', quality: 'direct' },
    dnsResolver: plexDns,
    transportOverride: mockTransport,
    logSink: () => {},
  });

  try {
    await assert.rejects(() => host.invoke('home'), (e) => e instanceof PluginCallError && e.code === 'NeedsAuth');
    const pin = await host.invoke('loginStart');
    assert.equal(validateProtocolType('DeviceLoginStartResult', pin).valid, true);
    assert.equal(pin.code, 'Q3SV');
    assert.ok(pin.qr.includes('code=Q3SV'));

    assert.equal((await host.invoke('loginPoll', { state: pin.state })).status, 'pending');
    const done = await host.invoke('loginPoll', { state: pin.state });
    assert.equal(done.status, 'done');
    assert.equal(done.user.name, 'Quest Viewer');

    const shelves = await host.invoke('home');
    assert.ok(shelves.some((s) => s.id === 'plex-continue'));
    assert.ok(shelves.some((s) => s.id === 'plex-recent-1'));

    const show = await host.invoke('detail', { itemId: '200' });
    assert.equal(show.seasons.length, 1);
    const season = await host.invoke('detail', { itemId: '201' });
    assert.equal(season.episodes.length, 2);
    const ep1Pb = await host.invoke('playback', { itemId: '202' });
    assert.equal(ep1Pb.next, '203', 'Season episodes must populate next episode');

    // DirectPlay movie with Markers, ASS sidecar sub, 3D stereo, startMs
    const pbDirect = await host.invoke('playback', { itemId: '101' });
    assert.equal(validateProtocolType('PlaybackInfo', pbDirect).valid, true);
    assert.ok(pbDirect.url.endsWith('/library/parts/101/1700000/file.mkv'));
    assert.equal(pbDirect.headers['X-Plex-Token'], 'plex-pin-token-777');
    assert.equal(pbDirect.stereo, 'sbs');
    assert.equal(pbDirect.startMs, 1_800_000);
    assert.equal(pbDirect.subtitles.length, 1);
    assert.equal(pbDirect.subtitles[0].format, 'ass');
    assert.equal(pbDirect.chapters.length, 2);
    assert.equal(pbDirect.chapters[0].kind, 'intro');
    assert.equal(pbDirect.chapters[1].kind, 'credits');

    // Universal Transcode HLS fallback
    const pb720 = await host.invoke('playback', { itemId: '101', quality: '720p' });
    assert.equal(pb720.mime, 'application/x-mpegURL');
    assert.ok(pb720.url.includes('/video/:/transcode/universal/start.m3u8'));
    assert.ok(pb720.url.includes('videoResolution=1280x720'));

    await host.invoke('reportProgress', { itemId: '101', positionMs: 2_000_000, durationMs: 9_840_000, event: 'progress' });
    assert.equal(timelines[0].ratingKey, '101');
    assert.equal(timelines[0].state, 'playing');
    assert.equal(timelines[0].time, '2000000');

    await host.invoke('setPlayed', { itemId: '101', played: true });
    await host.invoke('setPlayed', { itemId: '101', played: false });
    assert.deepEqual(scrobbles, [
      { path: '/:/scrobble', key: '101' },
      { path: '/:/unscrobble', key: '101' },
    ]);
  } finally {
    await host.dispose();
  }
});

/* ========================================================================== */
/* 3. OpenList / AList v3 Cloud-Drive Direct Bridge (dev.dreama.openlist)     */
/* ========================================================================== */

test('openlist plugin: auth, strictly lazy fs/list, per-driver CDN headers without JWT leak, sibling subs, .strm & 3D badges', async () => {
  const olDir = path.join(PLUGINS_DIR, 'openlist');
  const loaded = await loadPluginSource(olDir);

  const listPathsCalled = [];

  const mockTransport = async ({ url, method, headers, body }) => {
    const p = url.pathname;
    if (p === '/api/auth/login' && method === 'POST') {
      const req = JSON.parse(body.toString('utf8'));
      if (req.password === 'wrong') return jsonResp({ code: 401, message: 'bad pass' });
      return jsonResp({ code: 200, data: { token: 'openlist-jwt-secret-999' } });
    }
    if (p === '/d/115/shortcut.strm') {
      return textResp('https://cdn-strm.example.net/movies/matrix.mkv\n');
    }
    if (headers.Authorization !== 'openlist-jwt-secret-999') {
      return jsonResp({ code: 401, message: 'unauthorized' });
    }
    const req = body ? JSON.parse(body.toString('utf8')) : {};
    if (p === '/api/fs/list') {
      listPathsCalled.push(req.path);
      if (req.path === '/') {
        return jsonResp({
          code: 200,
          data: {
            provider: 'Local',
            total: 2,
            content: [
              { name: '夸克影院', is_dir: true },
              { name: '115网盘', is_dir: true },
            ],
          },
        });
      }
      if (req.path === '/夸克影院') {
        return jsonResp({
          code: 200,
          data: {
            provider: 'Quark',
            total: 4,
            content: [
              { name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.mkv', is_dir: false, size: 42_000_000_000 },
              { name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.zh-CN.ass', is_dir: false, size: 120_000, sign: 'sub-sign' },
              { name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.en.srt', is_dir: false, size: 80_000, sign: 'sub-sign-en' },
              { name: 'Oppenheimer.2023.1080p.mkv', is_dir: false, size: 15_000_000_000 },
            ],
          },
        });
      }
      if (req.path === '/115网盘') {
        return jsonResp({
          code: 200,
          data: {
            provider: '115',
            total: 1,
            content: [{ name: 'shortcut.strm', is_dir: false, size: 64 }],
          },
        });
      }
      return jsonResp({ code: 200, data: { total: 0, content: [] } });
    }
    if (p === '/api/fs/get') {
      if (req.path === '/夸克影院' || req.path === '/115网盘') {
        return jsonResp({
          code: 200,
          data: {
            name: req.path.slice(1),
            is_dir: true,
            provider: req.path === '/夸克影院' ? 'Quark' : '115',
          },
        });
      }
      if (req.path === '/夸克影院/Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.mkv') {
        return jsonResp({
          code: 200,
          data: {
            name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.mkv',
            is_dir: false,
            size: 42_000_000_000,
            provider: 'Quark',
            raw_url: 'https://dl-quark.example.net/v/interstellar.mkv',
            header: {
              Cookie: ['__puus=quark_cookie_1'],
              Referer: 'https://pan.quark.cn/',
              'User-Agent': 'Mozilla/5.0 QuarkCloud',
            },
          },
        });
      }
      if (req.path.endsWith('.ass')) {
        return jsonResp({
          code: 200,
          data: {
            name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.zh-CN.ass',
            is_dir: false,
            raw_url: 'https://dl-quark.example.net/s/zh.ass',
            header: { Referer: 'https://pan.quark.cn/' },
          },
        });
      }
      if (req.path.endsWith('.srt')) {
        return jsonResp({
          code: 200,
          data: {
            name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.en.srt',
            is_dir: false,
            raw_url: 'https://dl-quark.example.net/s/en.srt',
            header: { Referer: 'https://pan.quark.cn/' },
          },
        });
      }
      if (req.path === '/115网盘/shortcut.strm') {
        return jsonResp({
          code: 200,
          data: {
            name: 'shortcut.strm',
            is_dir: false,
            raw_url: '/d/115/shortcut.strm',
          },
        });
      }
      return jsonResp({ code: 404, message: 'not found' });
    }
    if (p === '/api/fs/search') {
      return jsonResp({
        code: 200,
        data: {
          total: 1,
          content: [{ parent: '/夸克影院', name: 'Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.mkv', is_dir: false, size: 42_000_000_000 }],
        },
      });
    }
    return jsonResp({ code: 404, message: `unhandled ${p}` });
  };

  const olDns = async (h) => (h === '192.168.1.80' ? ['192.168.1.80'] : ['93.184.216.34']);

  const chk = await checkPlugin(olDir, {
    config: { server: 'http://192.168.1.80:5244', token: 'openlist-jwt-secret-999' },
    dnsResolver: olDns,
    transportOverride: mockTransport,
  });
  assert.equal(chk.ok, true, `openlist checkPlugin failed: ${chk.errors.join('; ')}`);

  listPathsCalled.length = 0;
  const host = new QuickJsPluginHost({
    manifest: loaded.manifest,
    mainJs: loaded.mainJs,
    locale: loaded.locale,
    storage: new PluginStorage(),
    config: { server: 'http://192.168.1.80:5244', username: 'admin', password: 'ok' },
    dnsResolver: olDns,
    transportOverride: mockTransport,
    logSink: () => {},
  });

  try {
    const login = await host.invoke('login');
    assert.equal(login.ok, true);

    const shelves = await host.invoke('home');
    assert.equal(validateProtocolType('HomeResult', shelves).valid, true);
    // Anti-ban invariant: home() MUST ONLY list '/', NEVER recursively crawl '/夸克影院' or '/115网盘'!
    assert.deepEqual(listPathsCalled, ['/']);

    const qDir = await host.invoke('browse', { categoryId: 'd:/夸克影院' });
    assert.equal(qDir.items.length, 2, 'Subtitle files must be cached, not listed as video cards');
    assert.equal(qDir.items[0].stereo, 'sbs');
    assert.equal(qDir.items[0].year, 2014);
    assert.ok(qDir.items[0].badges.includes('4K'));
    assert.ok(qDir.items[0].badges.includes('HDR'));

    const pb = await host.invoke('playback', { itemId: 'f:/夸克影院/Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.mkv' });
    assert.equal(validateProtocolType('PlaybackInfo', pb).valid, true);
    assert.equal(pb.url, 'https://dl-quark.example.net/v/interstellar.mkv');
    assert.equal(pb.headers.Cookie, '__puus=quark_cookie_1');
    assert.equal(pb.headers.Referer, 'https://pan.quark.cn/');
    assert.equal(pb.headers['User-Agent'], 'Mozilla/5.0 QuarkCloud');
    assert.equal(pb.headers.Authorization, undefined, 'OpenList JWT MUST NOT leak to Quark CDN');
    assert.equal(pb.subtitles.length, 2);
    assert.equal(pb.subtitles[0].format, 'ass');
    assert.equal(pb.subtitles[0].lang, 'zh-CN');
    assert.equal(pb.subtitles[0].headers.Referer, 'https://pan.quark.cn/');
    assert.equal(pb.next, 'f:/夸克影院/Oppenheimer.2023.1080p.mkv');

    // .strm shortcut resolution
    const strmPb = await host.invoke('playback', { itemId: 'f:/115网盘/shortcut.strm' });
    assert.equal(strmPb.url, 'https://cdn-strm.example.net/movies/matrix.mkv');
    assert.equal(strmPb.headers.Authorization, undefined);

    // Recent watch history surfaces on Home
    await host.invoke('reportProgress', {
      itemId: 'f:/夸克影院/Interstellar.2014.2160p.HDR.HEVC.Atmos.HSBS.mkv',
      positionMs: 600_000,
      durationMs: 10_140_000,
    });
    const shelvesAfter = await host.invoke('home');
    assert.equal(shelvesAfter[0].id, 'ol-recent');
    assert.equal(shelvesAfter[0].items[0].progressMs, 600_000);

    const sr = await host.invoke('search', { query: 'Interstellar' });
    assert.equal(sr.items.length, 1);
  } finally {
    await host.dispose();
  }
});

/* ========================================================================== */
/* 4. Stremio v3 Addon Ecosystem Bridge (dev.dreama.stremio)                  */
/* ========================================================================== */

test('stremio plugin: multi-addon bundle (Cinemeta + Debrid stream + OpenSubtitles), series seasons/episodes, proxyHeaders, torrent filter', async () => {
  const stDir = path.join(PLUGINS_DIR, 'stremio');
  const loaded = await loadPluginSource(stDir);

  const mockTransport = async ({ url }) => {
    const h = url.hostname;
    const p = url.pathname;

    if (h === 'v3-cinemeta.strem.io') {
      if (p === '/manifest.json') {
        return jsonResp({
          id: 'com.linvo.cinemeta',
          name: 'Cinemeta',
          version: '3.0.0',
          resources: ['catalog', 'meta'],
          types: ['movie', 'series'],
          idPrefixes: ['tt'],
          catalogs: [
            {
              type: 'movie',
              id: 'top',
              name: 'Popular Movies',
              extra: [{ name: 'genre', options: ['Sci-Fi', 'Action'] }, { name: 'search' }, { name: 'skip' }],
            },
            {
              type: 'series',
              id: 'top',
              name: 'Popular Series',
              extra: [{ name: 'search' }],
            },
          ],
        });
      }
      if (p.startsWith('/catalog/movie/top')) {
        return jsonResp({
          metas: [{
            id: 'tt0816692',
            type: 'movie',
            name: 'Interstellar',
            releaseInfo: '2014',
            imdbRating: '8.7',
            genres: ['Sci-Fi', 'Adventure'],
            poster: 'https://images.metahub.space/poster/medium/tt0816692/img',
          }],
        });
      }
      if (p.startsWith('/catalog/series/top')) {
        return jsonResp({
          metas: [{
            id: 'tt0944947',
            type: 'series',
            name: 'Game of Thrones',
            releaseInfo: '2011-2019',
            imdbRating: '9.2',
          }],
        });
      }
      if (p === '/meta/movie/tt0816692.json') {
        return jsonResp({
          meta: {
            id: 'tt0816692',
            type: 'movie',
            name: 'Interstellar',
            releaseInfo: '2014',
            runtime: '169 min',
            imdbRating: '8.7',
            genres: ['Sci-Fi'],
            director: ['Christopher Nolan'],
            cast: ['Matthew McConaughey'],
            description: 'Explorers travel through a wormhole.',
          },
        });
      }
      if (p === '/meta/series/tt0944947.json') {
        return jsonResp({
          meta: {
            id: 'tt0944947',
            type: 'series',
            name: 'Game of Thrones',
            videos: [
              { id: 'tt0944947:1:1', season: 1, episode: 1, title: 'Winter Is Coming' },
              { id: 'tt0944947:1:2', season: 1, episode: 2, title: 'The Kingsroad' },
              { id: 'tt0944947:2:1', season: 2, episode: 1, title: 'The North Remembers' },
            ],
          },
        });
      }
    }

    if (h === 'debrid-addon.example.com') {
      if (p === '/manifest.json') {
        return jsonResp({
          id: 'org.debrid.streams',
          name: 'DebridBridge',
          version: '1.0.0',
          resources: [{ name: 'stream', types: ['movie', 'series'], idPrefixes: ['tt'] }],
          types: ['movie', 'series'],
          catalogs: [],
        });
      }
      if (p === '/stream/movie/tt0816692.json') {
        return jsonResp({
          streams: [
            { name: 'P2P Only', title: 'Torrent magnet', infoHash: 'deadbeef1234567890' },
            {
              name: 'RD+ 4K HDR',
              title: 'Interstellar.2014.2160p.REMUX.HSBS.mkv',
              url: 'https://rd-cdn.example.net/d/interstellar.mkv',
              behaviorHints: {
                proxyHeaders: { request: { 'User-Agent': 'Dreama-Debrid/1.0', Referer: 'https://debrid-addon.example.com/' } },
              },
            },
            {
              name: 'RD+ 1080P HLS',
              title: 'Interstellar.1080p',
              url: 'https://rd-cdn.example.net/hls/master.m3u8',
            },
          ],
        });
      }
      if (p === '/stream/series/tt0944947%3A1%3A1.json') {
        return jsonResp({
          streams: [{ name: 'RD+ 4K', url: 'https://rd-cdn.example.net/got/s01e01.mkv' }],
        });
      }
      if (p === '/stream/series/tt0944947%3A2%3A1.json') {
        return jsonResp({
          streams: [{ name: 'TorrentOnly', infoHash: 'abcdef0123456789' }],
        });
      }
    }

    if (h === 'opensubtitles-v3.strem.io') {
      if (p === '/manifest.json') {
        return jsonResp({
          id: 'org.stremio.opensubtitlesv3',
          name: 'OpenSubtitles v3',
          version: '1.0.0',
          resources: ['subtitles'],
          types: ['movie', 'series'],
          catalogs: [],
        });
      }
      if (p.startsWith('/subtitles/')) {
        return jsonResp({
          subtitles: [
            { id: 'os-zh', lang: 'zho', url: 'https://subs.opensubtitles.org/zh/interstellar.srt' },
            { id: 'os-en', lang: 'eng', url: 'https://subs.opensubtitles.org/en/interstellar.vtt' },
          ],
        });
      }
    }

    return jsonResp({ error: `unhandled ${h}${p}` }, 404);
  };

  const config = {
    manifestUrl: 'https://v3-cinemeta.strem.io/manifest.json',
    streamAddonUrl: 'https://debrid-addon.example.com/manifest.json',
    subtitleAddonUrl: 'https://opensubtitles-v3.strem.io/manifest.json',
  };

  const chk = await checkPlugin(stDir, {
    config,
    dnsResolver: async () => ['104.16.0.1'],
    transportOverride: mockTransport,
  });
  assert.equal(chk.ok, true, `stremio checkPlugin failed: ${chk.errors.join('; ')}`);

  const host = new QuickJsPluginHost({
    manifest: loaded.manifest,
    mainJs: loaded.mainJs,
    locale: loaded.locale,
    config,
    dnsResolver: async () => ['104.16.0.1'],
    transportOverride: mockTransport,
    logSink: () => {},
  });

  try {
    const fl = await host.invoke('filters', { categoryId: 'cat:0:movie:top' });
    assert.ok(fl.filters[0].options.some((o) => o.value === 'Sci-Fi'));

    const ser = await host.invoke('detail', { itemId: 'm:series:tt0944947' });
    assert.equal(ser.seasons.length, 2);
    assert.equal(ser.seasons[0].episodes.length, 2);

    const ep1Pb = await host.invoke('playback', { itemId: 'e:series:tt0944947|tt0944947:1:1' });
    assert.equal(ep1Pb.url, 'https://rd-cdn.example.net/got/s01e01.mkv');
    assert.equal(ep1Pb.next, 'e:series:tt0944947|tt0944947:1:2');

    // Torrent-only stream must throw Unsupported cleanly
    await assert.rejects(
      () => host.invoke('playback', { itemId: 'e:series:tt0944947|tt0944947:2:1' }),
      (e) => e instanceof PluginCallError && e.code === 'Unsupported',
    );

    // Movie playback skips P2P infoHash, preserves proxyHeaders, attaches subtitles, switches quality
    const pb0 = await host.invoke('playback', { itemId: 'm:movie:tt0816692' });
    assert.equal(validateProtocolType('PlaybackInfo', pb0).valid, true);
    assert.equal(pb0.url, 'https://rd-cdn.example.net/d/interstellar.mkv');
    assert.equal(pb0.headers['User-Agent'], 'Dreama-Debrid/1.0');
    assert.equal(pb0.stereo, 'sbs');
    assert.equal(pb0.qualities.length, 2, 'Bare P2P torrent must be filtered out');
    assert.equal(pb0.subtitles.length, 2);
    assert.equal(pb0.subtitles[0].format, 'srt');
    assert.equal(pb0.subtitles[1].format, 'vtt');

    const pb1 = await host.invoke('playback', { itemId: 'm:movie:tt0816692', quality: 's1' });
    assert.equal(pb1.url, 'https://rd-cdn.example.net/hls/master.m3u8');
    assert.equal(pb1.mime, 'application/x-mpegURL');
    assert.equal(pb1.qualities[1].selected, true);
  } finally {
    await host.dispose();
  }
});

/* ========================================================================== */
/* 5. IPTV M3U / M3U8 / .strm Live & VOD Channels (dev.dreama.iptv)           */
/* ========================================================================== */

test('iptv plugin: M3U/M3U8/.strm parsing, group shelves, multi-line backup qualities, #EXTVLCOPT/#KODIPROP/pipe headers & VOD', async () => {
  const iptvDir = path.join(PLUGINS_DIR, 'iptv');
  const loaded = await loadPluginSource(iptvDir);

  const sampleM3u = [
    '#EXTM3U',
    '#EXTINF:-1 tvg-id="cctv1" tvg-name="CCTV-1" tvg-logo="https://img.example.net/cctv1.png" group-title="央视频道",CCTV-1 综合',
    '#EXTVLCOPT:http-user-agent=VLC-Custom/3.0',
    '#EXTVLCOPT:http-referrer=https://tv.example.net/',
    'https://live1.example.net/cctv1/4k/index.m3u8',
    '#EXTINF:-1 tvg-id="cctv1" group-title="央视频道",CCTV-1 综合',
    'https://live2.example.net/backup/cctv1.flv|User-Agent=BackupUA/1.0&Referer=https://backup.example.net/',
    '#EXTINF:-1 group-title="体育赛事",CCTV-5, 体育频道',
    '#KODIPROP:inputstream.adaptive.manifest_type=hls',
    '#KODIPROP:inputstream.adaptive.stream_headers=User-Agent=KodiUA&Origin=https://sports.example.net',
    'https://sports.example.net/live/cctv5',
    '#EXTINF:7200 group-title="精选点播",NASA 4K Earth Documentary',
    'https://vod.example.net/nasa_4k.mp4',
  ].join('\n');

  const mockTransport = async ({ url }) => {
    if (url.pathname === '/channels.m3u8') {
      return textResp(sampleM3u, 200, 'application/vnd.apple.mpegurl');
    }
    return textResp('not found', 404);
  };

  const config = {
    playlistUrl: 'https://iptv.example.com/channels.m3u8',
    m3uText: 'https://strm.example.net/movies/Dune_Part_Two.mkv',
    userAgent: 'GlobalIPTV/1.0',
  };

  const chk = await checkPlugin(iptvDir, {
    config,
    dnsResolver: async () => ['93.184.216.34'],
    transportOverride: mockTransport,
  });
  assert.equal(chk.ok, true, `iptv checkPlugin failed: ${chk.errors.join('; ')}`);

  const host = new QuickJsPluginHost({
    manifest: loaded.manifest,
    mainJs: loaded.mainJs,
    locale: loaded.locale,
    config,
    dnsResolver: async () => ['93.184.216.34'],
    transportOverride: mockTransport,
    logSink: () => {},
  });

  try {
    const shelves = await host.invoke('home');
    assert.equal(validateProtocolType('HomeResult', shelves).valid, true);
    assert.equal(shelves.length, 4, '央视频道 + 体育赛事 + 精选点播 + 未分组频道 (.strm)');

    // Duplicate CCTV-1 merged into 1 channel with 2 backup lines
    const cctvGroup = await host.invoke('browse', { categoryId: 'grp:央视频道' });
    assert.equal(cctvGroup.items.length, 1);
    const cctv1 = cctvGroup.items[0];
    assert.equal(cctv1.kind, 'live');
    assert.ok(cctv1.badges.includes('2线'));

    // Line 1 (#EXTVLCOPT headers)
    const pb0 = await host.invoke('playback', { itemId: cctv1.id });
    assert.equal(validateProtocolType('PlaybackInfo', pb0).valid, true);
    assert.equal(pb0.live, true);
    assert.equal(pb0.mime, 'application/x-mpegURL');
    assert.equal(pb0.headers['User-Agent'], 'VLC-Custom/3.0');
    assert.equal(pb0.headers.Referer, 'https://tv.example.net/');
    assert.equal(pb0.qualities.length, 2);
    assert.equal(pb0.qualities[0].selected, true);

    // Failover to Line 2 (pipe headers)
    const pb1 = await host.invoke('playback', { itemId: cctv1.id, quality: 'line-1' });
    assert.equal(pb1.url, 'https://live2.example.net/backup/cctv1.flv');
    assert.equal(pb1.headers['User-Agent'], 'BackupUA/1.0');
    assert.equal(pb1.headers.Referer, 'https://backup.example.net/');
    assert.equal(pb1.qualities[1].selected, true);

    // #KODIPROP HLS + stream_headers + comma-bearing EXTINF title preservation
    const sports = await host.invoke('search', { query: 'CCTV-5' });
    assert.equal(sports.items.length, 1);
    assert.equal(sports.items[0].title, 'CCTV-5, 体育频道');
    const pbSports = await host.invoke('playback', { itemId: sports.items[0].id });
    assert.equal(pbSports.mime, 'application/x-mpegURL');
    assert.equal(pbSports.headers['User-Agent'], 'KodiUA');
    assert.equal(pbSports.headers.Origin, 'https://sports.example.net');

    // VOD item (positive duration + global UA fallback)
    const vodSearch = await host.invoke('search', { query: 'NASA', kind: 'video' });
    assert.equal(vodSearch.items.length, 1);
    assert.equal(vodSearch.items[0].kind, 'video');
    assert.equal(vodSearch.items[0].durationMs, 7_200_000);
    const pbVod = await host.invoke('playback', { itemId: vodSearch.items[0].id });
    assert.equal(pbVod.live, undefined);
    assert.equal(pbVod.headers['User-Agent'], 'GlobalIPTV/1.0');

    // Pasted .strm bare URL item
    const strmSearch = await host.invoke('search', { query: 'Dune' });
    assert.equal(strmSearch.items.length, 1);
    assert.equal(strmSearch.items[0].title, 'Dune_Part_Two');
  } finally {
    await host.dispose();
  }
});

/* ========================================================================== */

test('jellyfin, plex, openlist, stremio, iptv v1.1 filters/sort/query/detail-action & IPTV pipe-header regression', async () => {
  // --- A. Jellyfin dynamic facets cache, 8 sorts, mutually-exclusive resolution, browse query & filtered search ---
  const jfLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'jellyfin'));
  let jfFilterCalls = 0;
  const jfRequests = [];
  const jfTransport = async ({ url, method }) => {
    const p = url.pathname;
    const qs = Object.fromEntries(url.searchParams.entries());
    jfRequests.push({ path: p, qs });
    if (p === '/System/Info/Public') return jsonResp({ ProductName: 'Jellyfin Server', Version: '10.10.3' });
    if (p === '/Users/AuthenticateByName' && method === 'POST') {
      return jsonResp({ AccessToken: 'tok', User: { Id: 'u1', Name: 'Tester' } });
    }
    if (p === '/Items/Filters') {
      jfFilterCalls++;
      return jsonResp({ Genres: ['Sci-Fi', 'Animation', 'Documentary'], Years: [2025, 2024, 2010] });
    }
    if (p === '/Items' || p === '/Users/u1/Items') {
      const start = Number(qs.StartIndex || 0);
      const is4k = qs.Is4K === 'true';
      return jsonResp({
        TotalRecordCount: 2,
        Items: start === 0
          ? [{
              Id: is4k ? 'jf-4k-1' : 'jf-sdr-1',
              Name: is4k ? 'Sintel 4K HDR' : 'Big Buck Bunny 1080p',
              Type: 'Movie',
              ProductionYear: 2025,
              MediaSources: [{ MediaStreams: [{ Type: 'Video', VideoRange: is4k ? 'HDR' : 'SDR' }] }],
            }]
          : [{
              Id: is4k ? 'jf-4k-2' : 'jf-hdr-2',
              Name: 'Tears of Steel HDR',
              Type: 'Movie',
              ProductionYear: 2024,
              MediaSources: [{ MediaStreams: [{ Type: 'Video', VideoRange: 'HDR' }] }],
            }],
      });
    }
    if (p === '/Items/jf-4k-1' || p === '/Users/u1/Items/jf-4k-1') {
      return jsonResp({
        Id: 'jf-4k-1',
        Name: 'Sintel 4K HDR',
        Type: 'Movie',
        Genres: ['Sci-Fi', 'Animation'],
        People: [{ Id: 'p1', Name: 'Colin Levy', Type: 'Director' }],
      });
    }
    if (p === '/Items/jf-4k-1/Similar') return jsonResp({ Items: [] });
    return jsonResp({ Items: [] });
  };
  const jfHost = new QuickJsPluginHost({
    manifest: jfLoaded.manifest,
    mainJs: jfLoaded.mainJs,
    locale: jfLoaded.locale,
    storage: new PluginStorage(),
    config: { server: 'http://192.168.1.62:8096', username: 'u', password: 'p' },
    dnsResolver: async () => ['192.168.1.62'],
    transportOverride: jfTransport,
    logSink: () => {},
  });
  try {
    await jfHost.invoke('login');
    const fl1 = await jfHost.invoke('filters', { categoryId: 'lib-1' });
    const fl2 = await jfHost.invoke('filters', { categoryId: 'lib-1' });
    assert.equal(validateProtocolType('FiltersResult', fl1).valid, true);
    assert.equal(jfFilterCalls, 1, 'Dynamic /Items/Filters must be cached per instance+categoryId');
    assert.equal(fl1.sorts.length, 8);
    assert.equal(fl1.supportsBrowseQuery, true);
    assert.equal(fl1.supportsSearchWithFilters, true);
    assert.deepEqual(fl1.filters.find((g) => g.key === 'genre').options.map((o) => o.value), ['Sci-Fi', 'Animation', 'Documentary']);
    assert.equal(fl2.filters.find((g) => g.key === 'year').allowMonth, false);

    const jfP1 = await jfHost.invoke('browse', {
      categoryId: 'lib-1',
      sort: 'year_asc',
      query: 'Sintel',
      filters: { status: ['IsUnplayed', 'IsFavorite'], genre: ['Sci-Fi', 'Animation'], resolution: '4k', year: '2025' },
    });
    assert.deepEqual(jfP1.items.map((i) => i.id), ['jf-4k-1']);
    assert.equal(jfP1.next, '1');
    const jfReq1 = jfRequests[jfRequests.length - 1].qs;
    assert.equal(jfReq1.Is4K, 'true');
    assert.equal(jfReq1.IsHD, undefined, 'Must NEVER send Is4K=true together with IsHD=true');
    assert.equal(jfReq1.Genres, 'Sci-Fi|Animation');
    assert.equal(jfReq1.Filters, 'IsUnplayed,IsFavorite');
    assert.equal(jfReq1.Years, '2025');
    assert.equal(jfReq1.SearchTerm, 'Sintel');
    assert.equal(jfReq1.SortOrder, 'Ascending');

    const jfP2 = await jfHost.invoke('browse', {
      categoryId: 'lib-1',
      cursor: jfP1.next,
      sort: 'year_asc',
      filters: { resolution: '4k' },
    });
    assert.deepEqual(jfP2.items.map((i) => i.id), ['jf-4k-2']);

    // Mutually-exclusive 1080p sends ONLY IsHD=true (never Is4K)
    await jfHost.invoke('browse', { categoryId: 'lib-1', filters: { resolution: '1080p' } });
    const jfReq1080 = jfRequests[jfRequests.length - 1].qs;
    assert.equal(jfReq1080.IsHD, 'true');
    assert.equal(jfReq1080.Is4K, undefined);

    // Filtered search passes sort + genre + resolution
    const jfSr = await jfHost.invoke('search', {
      query: 'Sintel',
      sort: 'rating_desc',
      filters: { genre: ['Sci-Fi'], resolution: '4k' },
    });
    assert.deepEqual(jfSr.items.map((i) => i.id), ['jf-4k-1']);
    const jfSrReq = jfRequests[jfRequests.length - 1].qs;
    assert.equal(jfSrReq.SortBy, 'CommunityRating');
    assert.equal(jfSrReq.Genres, 'Sci-Fi');

    // Detail tags & people carry explicit actions
    const jfDet = await jfHost.invoke('detail', { itemId: 'jf-4k-1' });
    assert.equal(jfDet.tags[0].action.kind, 'browse');
    assert.deepEqual(jfDet.tags[0].action.filters, { genre: ['Sci-Fi'] });
    assert.equal(jfDet.people[0].action.kind, 'search');
    assert.equal(jfDet.people[0].action.query, 'Colin Levy');
  } finally {
    await jfHost.dispose();
  }

  // --- B. Plex dynamic section genre/year, 8 sorts, in-section title query & detail actions ---
  const plexLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'plex'));
  const plexReqs = [];
  const plexTransport = async ({ url }) => {
    const p = url.pathname;
    const qs = Object.fromEntries(url.searchParams.entries());
    plexReqs.push({ path: p, qs });
    if (p === '/library/sections/1/genre') {
      return jsonResp({ MediaContainer: { Directory: [{ key: '10', title: 'Sci-Fi' }, { key: '20', title: 'Animation' }] } });
    }
    if (p === '/library/sections/1/year') {
      return jsonResp({ MediaContainer: { Directory: [{ key: '2024', title: '2024' }, { key: '2017', title: '2017' }] } });
    }
    if (p === '/library/sections/1/all') {
      const start = Number(qs['X-Plex-Container-Start'] || 0);
      return jsonResp({
        MediaContainer: {
          totalSize: 2,
          Metadata: [{ ratingKey: start === 0 ? 'p101' : 'p102', type: 'movie', title: start === 0 ? 'Sintel' : 'Spring', year: 2017 }],
        },
      });
    }
    if (p === '/library/metadata/p101') {
      return jsonResp({
        MediaContainer: {
          Metadata: [{
            ratingKey: 'p101',
            librarySectionID: 1,
            type: 'movie',
            title: 'Sintel',
            Genre: [{ id: 10, tag: 'Sci-Fi' }],
            Director: [{ tag: 'Colin Levy' }],
          }],
        },
      });
    }
    return jsonResp({ MediaContainer: {} });
  };
  const plexHost = new QuickJsPluginHost({
    manifest: plexLoaded.manifest,
    mainJs: plexLoaded.mainJs,
    locale: plexLoaded.locale,
    config: { server: 'http://192.168.1.71:32400', token: 'tok' },
    dnsResolver: async () => ['192.168.1.71'],
    transportOverride: plexTransport,
    logSink: () => {},
  });
  try {
    const pfl = await plexHost.invoke('filters', { categoryId: '1' });
    assert.equal(validateProtocolType('FiltersResult', pfl).valid, true);
    assert.equal(pfl.sorts.length, 8);
    assert.equal(pfl.supportsBrowseQuery, true);
    assert.deepEqual(pfl.filters.find((g) => g.key === 'genre').options.map((o) => o.value), ['10', '20']);

    const pp1 = await plexHost.invoke('browse', {
      categoryId: '1',
      query: 'Sintel',
      sort: 'year_asc',
      filters: { genre: ['10', '20'], year: '2017', spec: '4k', status: 'unwatched' },
    });
    assert.deepEqual(pp1.items.map((i) => i.id), ['p101']);
    assert.equal(pp1.next, '1');
    const preq = plexReqs[plexReqs.length - 1].qs;
    assert.equal(preq.title, 'Sintel');
    assert.equal(preq.genre, '10,20');
    assert.equal(preq.year, '2017');
    assert.equal(preq.resolution, '4k');
    assert.equal(preq.unwatched, '1');
    assert.equal(preq.sort, 'year:asc');

    const pdet = await plexHost.invoke('detail', { itemId: 'p101' });
    assert.deepEqual(pdet.tags[0].action, { kind: 'browse', categoryId: '1', title: 'Sci-Fi', filters: { genre: ['10'] } });
    assert.equal(pdet.people[0].action.kind, 'search');
  } finally {
    await plexHost.dispose();
  }

  // --- C. OpenList filters capability, sizeBytes/modifiedAtMs, single-page non-recursive query & sort ---
  const olLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'openlist'));
  const olListCalls = [];
  const olHost = new QuickJsPluginHost({
    manifest: olLoaded.manifest,
    mainJs: olLoaded.mainJs,
    locale: olLoaded.locale,
    config: { server: 'http://192.168.1.81:5244', token: 'ol-tok' },
    dnsResolver: async () => ['192.168.1.81'],
    transportOverride: async ({ url, body }) => {
      const req = body ? JSON.parse(body.toString('utf8')) : {};
      if (url.pathname === '/api/fs/list') {
        olListCalls.push(req.path);
        return jsonResp({
          code: 200,
          data: {
            provider: 'Quark',
            total: 4,
            content: [
              { name: 'SubFolder', is_dir: true, modified: '2025-01-01T00:00:00Z' },
              { name: 'Sintel.2160p.HSBS.mkv', is_dir: false, size: 8_000_000_000, modified: '2025-11-10T00:00:00Z' },
              { name: 'Spring.1080p.mkv', is_dir: false, size: 2_000_000_000, modified: '2025-05-01T00:00:00Z' },
              { name: 'UnknownSize.mp4', is_dir: false, size: 0, modified: '' },
            ],
          },
        });
      }
      return jsonResp({ code: 404 });
    },
    logSink: () => {},
  });
  try {
    assert.ok(olLoaded.manifest.capabilities.includes('filters'));
    const ofl = await olHost.invoke('filters', { categoryId: 'd:/movies' });
    assert.equal(validateProtocolType('FiltersResult', ofl).valid, true);
    assert.equal(ofl.supportsBrowseQuery, true);

    const obSize = await olHost.invoke('browse', { categoryId: 'd:/movies', sort: 'size_asc' });
    assert.deepEqual(olListCalls, ['/movies'], 'OpenList MUST NEVER recursively crawl subdirectories');
    assert.deepEqual(obSize.items.map((i) => i.id), [
      'd:/movies/SubFolder',
      'f:/movies/Spring.1080p.mkv',
      'f:/movies/Sintel.2160p.HSBS.mkv',
      'f:/movies/UnknownSize.mp4',
    ]);
    assert.equal(obSize.items[2].sizeBytes, 8_000_000_000);
    assert.equal(obSize.items[2].modifiedAtMs, Date.parse('2025-11-10T00:00:00Z'));

    const obQuery = await olHost.invoke('browse', { categoryId: 'd:/movies', query: 'sintel', filters: { spec: '4k' } });
    assert.deepEqual(obQuery.items.map((i) => i.id), ['f:/movies/Sintel.2160p.HSBS.mkv']);
  } finally {
    await olHost.dispose();
  }

  // --- D. Stremio catalog genre + supportsBrowseQuery + detail actions ---
  const stLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'stremio'));
  const stHost = new QuickJsPluginHost({
    manifest: stLoaded.manifest,
    mainJs: stLoaded.mainJs,
    locale: stLoaded.locale,
    config: { manifestUrl: 'https://v3-cinemeta.strem.io/manifest.json' },
    dnsResolver: async () => ['104.16.0.1'],
    transportOverride: async ({ url }) => {
      if (url.pathname === '/manifest.json') {
        return jsonResp({
          id: 'cinemeta',
          name: 'Cinemeta',
          version: '3.0.0',
          resources: ['catalog', 'meta'],
          types: ['movie'],
          catalogs: [{ type: 'movie', id: 'top', name: 'Movies', extra: [{ name: 'genre', options: ['Sci-Fi', 'Comedy'] }, { name: 'search' }] }],
        });
      }
      if (url.pathname.includes('/catalog/movie/top')) {
        return jsonResp({
          metas: [
            { id: 'tt1', type: 'movie', name: 'Sintel', releaseInfo: '2010', imdbRating: '8.5' },
            { id: 'tt2', type: 'movie', name: 'Tears of Steel', releaseInfo: '2012', imdbRating: '9.1' },
          ],
        });
      }
      if (url.pathname === '/meta/movie/tt1.json') {
        return jsonResp({ meta: { id: 'tt1', type: 'movie', name: 'Sintel', genres: ['Sci-Fi'], director: ['Colin Levy'] } });
      }
      return jsonResp({}, 404);
    },
    logSink: () => {},
  });
  try {
    const sfl = await stHost.invoke('filters', { categoryId: 'cat:0:movie:top' });
    assert.equal(validateProtocolType('FiltersResult', sfl).valid, true);
    assert.equal(sfl.supportsBrowseQuery, true);

    const sb = await stHost.invoke('browse', {
      categoryId: 'cat:0:movie:top',
      filters: { genre: 'Sci-Fi' },
      query: 'steel',
      sort: 'rating_desc',
    });
    assert.deepEqual(sb.items.map((i) => i.id), ['m:movie:tt2']);

    const sdet = await stHost.invoke('detail', { itemId: 'm:movie:tt1' });
    assert.equal(sdet.tags[0].action.kind, 'search');
    assert.equal(sdet.people[0].action.kind, 'search');
  } finally {
    await stHost.dispose();
  }

  // --- E. IPTV P2-4 regression (group MUST NOT overwrite kind) + instant browse query ---
  const iptvLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'iptv'));
  const mixedM3u = [
    '#EXTM3U',
    '#EXTINF:-1 group-title="混合分组",CCTV-4K 直播',
    'https://live.example.net/cctv4k/index.m3u8',
    '#EXTINF:3600 group-title="混合分组",纪录片点播 4K',
    'https://vod.example.net/doc4k.mp4',
    '#EXTINF:-1 group-title="体育频道",体育台 1080p',
    'https://live.example.net/sports/index.m3u8',
  ].join('\n');
  const iptvHost = new QuickJsPluginHost({
    manifest: iptvLoaded.manifest,
    mainJs: iptvLoaded.mainJs,
    locale: iptvLoaded.locale,
    config: { m3uText: mixedM3u },
    dnsResolver: async () => ['93.184.216.34'],
    transportOverride: async () => textResp('no outbound expected', 500),
    logSink: () => {},
  });
  try {
    const ifl = await iptvHost.invoke('filters', { categoryId: 'grp:混合分组' });
    assert.equal(validateProtocolType('FiltersResult', ifl).valid, true);
    assert.equal(ifl.supportsBrowseQuery, true);
    assert.equal(ifl.supportsHideWatched, false);
    assert.deepEqual(ifl.presetFilters, { group: '混合分组' });

    // Regression ratchet for P2-4: selecting BOTH group="混合分组" and kind="video" MUST chain filters!
    const chained = await iptvHost.invoke('browse', {
      categoryId: 'grp:体育频道',
      filters: { group: '混合分组', kind: 'video' },
    });
    assert.equal(chained.items.length, 1, 'filters.group MUST NOT overwrite filters.kind (P2-4 regression)');
    assert.equal(chained.items[0].kind, 'video');
    assert.equal(chained.items[0].title, '纪录片点播 4K');

    // Instant browse query across root channels
    const qMatch = await iptvHost.invoke('browse', { categoryId: '', query: '体育' });
    assert.equal(qMatch.items.length, 1);
    assert.equal(qMatch.items[0].title, '体育台 1080p');
  } finally {
    await iptvHost.dispose();
  }
});

test('OpenList video_preview transcode qualities & Jellyfin HLS transcode X-Emby-Token auth', async () => {
  // 1. OpenList /api/fs/other (video_preview) merges raw + finished transcodes and respects quality selection
  const olLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'openlist'));
  const olHost = new QuickJsPluginHost({
    manifest: olLoaded.manifest,
    mainJs: olLoaded.mainJs,
    locale: olLoaded.locale,
    storage: new PluginStorage(),
    config: { server: 'http://192.168.1.80:5244', token: 'openlist-jwt-secret-7d' },
    dnsResolver: async () => ['192.168.1.80'],
    transportOverride: async ({ url, body }) => {
      const req = body ? JSON.parse(body.toString('utf8')) : {};
      if (url.pathname === '/api/fs/get') {
        return jsonResp({
          code: 200,
          data: {
            name: 'Sintel.2160p.mkv',
            is_dir: false,
            raw_url: 'https://cdn-drive.example.net/raw/sintel.mkv',
            header: {
              Referer: 'https://pan.example.net/',
              Cookie: 'drive_sid=secret-cookie',
              Authorization: 'Bearer drive-secret',
            },
          },
        });
      }
      if (url.pathname === '/api/fs/other' && req.method === 'video_preview') {
        return jsonResp({
          code: 200,
          data: {
            video_preview_play_info: {
              live_transcoding_task_list: [
                { template_id: 'HD', status: 'finished', url: 'https://cdn-transcode.example.net/720p/index.m3u8' },
                { template_id: 'FHD', status: 'finished', url: 'https://cdn-transcode.example.net/1080p/index.m3u8' },
                { template_id: 'SD', status: 'running', url: 'https://cdn-transcode.example.net/480p/index.m3u8' },
              ],
            },
          },
        });
      }
      return jsonResp({ code: 404, message: 'not found' }, 404);
    },
    logSink: () => {},
  });
  try {
    const rawPb = await olHost.invoke('playback', { itemId: 'f:/Movies/Sintel.2160p.mkv' });
    assert.equal(validateProtocolType('PlaybackInfo', rawPb).valid, true);
    assert.equal(rawPb.url, 'https://cdn-drive.example.net/raw/sintel.mkv');
    assert.deepEqual(
      rawPb.qualities.map((q) => [q.id, q.label, !!q.selected]),
      [['raw', '原画直连', true], ['1080p', '1080P', false], ['720p', '720P', false]],
    );
    assert.equal(rawPb.headers.Authorization, 'Bearer drive-secret');

    const q720 = await olHost.invoke('playback', { itemId: 'f:/Movies/Sintel.2160p.mkv', quality: '720p' });
    assert.equal(validateProtocolType('PlaybackInfo', q720).valid, true);
    assert.equal(q720.url, 'https://cdn-transcode.example.net/720p/index.m3u8');
    assert.equal(q720.mime, 'application/x-mpegURL');
    assert.equal(q720.qualities.find((q) => q.id === '720p').selected, true);
    // Cross-origin transcode CDN MUST NOT inherit Cookie/Authorization from raw driver headers
    assert.equal(q720.headers.Authorization, undefined, 'Never leak raw driver Authorization to cross-origin transcode CDN');
    assert.equal(q720.headers.Cookie, undefined, 'Never leak raw driver Cookie to cross-origin transcode CDN');
    assert.equal(q720.headers.Referer, 'https://pan.example.net/', 'Keep safe playback Referer header');
  } finally {
    await olHost.dispose();
  }

  // 401 on optional /api/fs/other video_preview MUST NOT evict stored OpenList session
  const ol401Storage = new PluginStorage();
  await ol401Storage.set('session', { token: 'persisted-openlist-session', username: 'alice' });
  const ol401Host = new QuickJsPluginHost({
    manifest: olLoaded.manifest,
    mainJs: olLoaded.mainJs,
    locale: olLoaded.locale,
    storage: ol401Storage,
    config: { server: 'http://192.168.1.80:5244' },
    dnsResolver: async () => ['192.168.1.80'],
    transportOverride: async ({ url }) => {
      if (url.pathname === '/api/fs/get') {
        return jsonResp({
          code: 200,
          data: { name: 'Clip.mkv', is_dir: false, raw_url: 'https://cdn-drive.example.net/clip.mkv' },
        });
      }
      if (url.pathname === '/api/fs/other') {
        return jsonResp({ code: 401, message: 'unauthorized for video_preview' }, 401);
      }
      return jsonResp({ code: 404, message: 'not found' }, 404);
    },
    logSink: () => {},
  });
  try {
    const pb = await ol401Host.invoke('playback', { itemId: 'f:/Movies/Clip.mkv' });
    assert.equal(pb.url, 'https://cdn-drive.example.net/clip.mkv');
    const stillLoggedIn = await ol401Storage.get('session');
    assert.equal(stillLoggedIn?.token, 'persisted-openlist-session', 'Optional video_preview 401 must preserve session');
  } finally {
    await ol401Host.dispose();
  }

  // 2. Jellyfin 720p/1080p HLS transcode carries Authorization + X-Emby-Token without URL api_key leak
  const jfLoaded = await loadPluginSource(path.join(PLUGINS_DIR, 'jellyfin'));
  const jfHost = new QuickJsPluginHost({
    manifest: jfLoaded.manifest,
    mainJs: jfLoaded.mainJs,
    locale: jfLoaded.locale,
    storage: new PluginStorage(),
    config: { server: 'http://192.168.1.60:8096', username: 'u', password: 'p', quality: 'direct' },
    dnsResolver: async () => ['192.168.1.60'],
    transportOverride: async ({ url, method }) => {
      if (url.pathname === '/System/Info/Public') {
        return jsonResp({ ProductName: 'Jellyfin Server', Version: '10.10.3' });
      }
      if (url.pathname === '/Users/AuthenticateByName' && method === 'POST') {
        return jsonResp({ AccessToken: 'jf-secret-7d', User: { Id: 'u7d', Name: 'Tester' } });
      }
      if (url.pathname === '/Items/m-7d/PlaybackInfo') {
        return jsonResp({
          PlaySessionId: 'ps-7d',
          MediaSources: [{
            Id: 'ms-7d',
            SupportsDirectPlay: true,
            TranscodingUrl: '/videos/m-7d/master.m3u8?MediaSourceId=ms-7d&PlaySessionId=ps-7d&api_key=jf-secret-7d',
            MediaStreams: [{ Type: 'Video', Index: 0, Codec: 'hevc', Width: 3840, Height: 2160 }],
          }],
        });
      }
      return jsonResp({}, 404);
    },
    logSink: () => {},
  });
  try {
    await jfHost.invoke('login');
    const pb720 = await jfHost.invoke('playback', { itemId: 'm-7d', quality: '720p' });
    assert.equal(validateProtocolType('PlaybackInfo', pb720).valid, true);
    assert.equal(pb720.mime, 'application/x-mpegURL');
    assert.ok(!pb720.url.toLowerCase().includes('api_key'), 'S10: must not embed api_key in URL');
    assert.ok(String(pb720.headers.Authorization || '').includes('Token="jf-secret-7d"'));
    assert.equal(pb720.headers['X-Emby-Token'], 'jf-secret-7d', 'Must include X-Emby-Token for stereo-server HLS proxy');
    assert.equal(pb720.qualities.find((q) => q.id === '720p').selected, true);
  } finally {
    await jfHost.dispose();
  }
});
