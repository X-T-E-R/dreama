// depth3d Jellyfin & Emby Dual-Stack Plugin (Jellyfin 10.8–12.x & Emby 4.7–4.9+ REST API)
// Supports automatic server type & version probing (/System/Info/Public vs /emby/System/Info/Public),
// honest Dreama client identity with optional custom User-Agent, full lossless audio Direct Play
// (TrueHD / DTS-HD / FLAC / PCM / ALAC), MediaSegments IntroSkipper & Chapters extraction, 3D tag
// detection (SBS / OU / MVC), parallel fault-tolerant home shelves (Resume / NextUp / Favorites /
// Latest per library), BoxSet collections, series/seasons/episodes with next-episode chaining,
// search & hints, progress reporting with PlayMethod, favorites, played status, and external subtitles.
//
// Security & protocol §11 compliance (S10):
// - Maps depth3d codec names ('avc' -> 'h264') for Jellyfin/Emby DeviceProfile
// - Never maps H.264 MVC to mvhevc (maps MVC to '2d' + 'MVC'/'3D' badges)
// - Never embeds api_key / ApiKey in image, stream, or subtitle URLs (uses Authorization header)
// - Never attaches Authorization header to cross-origin DeliveryUrl / TranscodingUrl
// - Keeps MediaSourceId + PlayMethod per PlaySessionId in a bounded 64-entry LRU cache
// - Awaits all async ctx.storage.* calls and only persists ['deviceId', 'session']

const TICKS_PER_MS = 10_000;
const PAGE_LIMIT = 40;
const MAX_PLAYBACK_META_CACHE = 64;
const MAX_AUX_CACHE = 64;

const DIRECT_PLAY_AUDIO_CODECS =
  'aac,ac3,eac3,mp3,opus,flac,truehd,dts,dca,dtshd,mlp,pcm,pcm_s16le,pcm_s24le,alac,vorbis';
const DIRECT_PLAY_CONTAINERS = 'mp4,m4v,mkv,webm,mov,ts,m2ts,avi,flv';

const QUALITY_PROFILES = {
  direct: { id: 'direct', label: '原画直连', bitrate: 0, maxWidth: 0, maxHeight: 0 },
  '1080p': { id: '1080p', label: '1080P (8 Mbps)', bitrate: 8_000_000, maxWidth: 1920, maxHeight: 1080 },
  '720p': { id: '720p', label: '720P (4 Mbps)', bitrate: 4_000_000, maxWidth: 1280, maxHeight: 720 },
  '480p': { id: '480p', label: '480P (1.5 Mbps)', bitrate: 1_500_000, maxWidth: 854, maxHeight: 480 },
};

// Bounded in-memory LRU maps (never pollute ctx.storage)
const playbackMetaCache = new Map();
const chaptersCache = new Map();
const nextEpisodeCache = new Map();
const filtersFacetsCache = new Map();
const MAX_FACETS_CACHE = 24;
let fallbackSessionSeq = 0;

const JELLYFIN_FALLBACK_GENRES = [
  'Action', 'Adventure', 'Animation', 'Comedy', 'Crime', 'Documentary',
  'Drama', 'Family', 'Fantasy', 'History', 'Horror', 'Music',
  'Mystery', 'Romance', 'Sci-Fi', 'Thriller', 'War', 'Western',
];

const JELLYFIN_VALID_STATUSES = new Set(['IsUnplayed', 'IsPlayed', 'IsFavorite', 'IsResumable']);

const JELLYFIN_SORT_MAP = {
  date_desc: { SortBy: 'DateCreated', SortOrder: 'Descending' },
  date_asc: { SortBy: 'DateCreated', SortOrder: 'Ascending' },
  year_desc: { SortBy: 'PremiereDate,ProductionYear', SortOrder: 'Descending' },
  year_asc: { SortBy: 'PremiereDate,ProductionYear', SortOrder: 'Ascending' },
  rating_desc: { SortBy: 'CommunityRating', SortOrder: 'Descending' },
  rating_asc: { SortBy: 'CommunityRating', SortOrder: 'Ascending' },
  name_asc: { SortBy: 'SortName', SortOrder: 'Ascending' },
  name_desc: { SortBy: 'SortName', SortOrder: 'Descending' },
};

function normalizeStringList(raw) {
  if (Array.isArray(raw)) {
    const out = [];
    const seen = new Set();
    for (const v of raw) {
      const s = String(v || '').trim();
      if (s && !seen.has(s)) {
        seen.add(s);
        out.push(s);
      }
    }
    return out;
  }
  const s = String(raw || '').trim();
  return s ? [s] : [];
}

function isHdrItem(raw) {
  const streams = raw?.MediaSources?.[0]?.MediaStreams || raw?.MediaStreams || [];
  const video = streams.find((s) => s && s.Type === 'Video');
  if (!video) return false;
  const vr = String(video.VideoRange || '').trim().toUpperCase();
  const vrt = String(video.VideoRangeType || '').trim().toUpperCase();
  if (vr && vr !== 'SDR' && vr !== 'UNKNOWN') return true;
  if (vrt && vrt !== 'SDR' && vrt !== 'UNKNOWN') return true;
  return false;
}

function applyJellyfinSortAndFilters(query, { sort = null, filters = null, searchTerm = '' } = {}) {
  const sortSpec = JELLYFIN_SORT_MAP[String(sort || '').trim()] || JELLYFIN_SORT_MAP.name_asc;
  query.SortBy = sortSpec.SortBy;
  query.SortOrder = sortSpec.SortOrder;

  let clientFilterHdr = false;
  if (searchTerm) {
    query.SearchTerm = searchTerm;
    query.Recursive = 'true';
  }
  if (filters && typeof filters === 'object') {
    const statuses = normalizeStringList(filters.status).filter((s) => JELLYFIN_VALID_STATUSES.has(s));
    if (statuses.length > 0) {
      query.Filters = statuses.join(',');
    }
    const genres = normalizeStringList(filters.genre || filters.genres);
    if (genres.length > 0) {
      query.Genres = genres.join('|');
    }
    const res = String(filters.resolution || '').trim().toLowerCase();
    // Mutually exclusive resolution flag: Jellyfin treats Is4K+IsHD as UNION, never emit both
    if (res === '4k') {
      query.Is4K = 'true';
    } else if (res === '1080p') {
      query.IsHD = 'true';
    } else if (res === '3d') {
      query.Is3D = 'true';
    } else if (res === 'hdr') {
      clientFilterHdr = true;
    }
    const rawYears = normalizeStringList(filters.year || filters.years);
    const parsedYears = [];
    for (const y of rawYears) {
      const m = /^(\d{4})(?:-\d{2})?$/.exec(y);
      if (m && !parsedYears.includes(m[1])) parsedYears.push(m[1]);
    }
    if (parsedYears.length > 0) {
      query.Years = parsedYears.join(',');
    }
    if (typeof filters.type === 'string' && filters.type.trim()) {
      query.IncludeItemTypes = filters.type.trim();
    }
  }
  return { clientFilterHdr };
}

async function fetchLibraryFilterFacets(ctx, categoryId) {
  const { base, session, serverInfo } = await requireSession(ctx);
  const cacheKey = `${base}|${session.userId}|${categoryId}`;
  if (filtersFacetsCache.has(cacheKey)) {
    return filtersFacetsCache.get(cacheKey);
  }
  const baseQuery = { UserId: session.userId };
  if (categoryId) baseQuery.ParentId = categoryId;

  const genres = [];
  const seenGenres = new Set();
  const years = [];
  const seenYears = new Set();

  const collect = (data) => {
    if (!data || typeof data !== 'object') return;
    if (Array.isArray(data.Genres)) {
      for (const g of data.Genres) {
        const name = typeof g === 'string' ? g.trim() : String(g?.Name || '').trim();
        if (name && !seenGenres.has(name)) {
          seenGenres.add(name);
          genres.push(name);
        }
      }
    }
    if (Array.isArray(data.Years)) {
      for (const y of data.Years) {
        const num = parseInt(String(y), 10);
        if (Number.isFinite(num) && num >= 1800 && num <= 3000 && !seenYears.has(num)) {
          seenYears.add(num);
          years.push(num);
        }
      }
    }
  };

  try {
    const f1 = await apiRequest(ctx, '/Items/Filters', { query: baseQuery, serverInfo });
    collect(f1);
  } catch {
    // Graceful fallback below
  }
  if (!serverInfo.isEmby && genres.length === 0) {
    try {
      const f2 = await apiRequest(ctx, '/Items/Filters2', { query: baseQuery, serverInfo });
      collect(f2);
    } catch {
      // Optional on 10.8 / Emby
    }
  }

  years.sort((a, b) => b - a);
  const facets = { genres, years };
  lruSet(filtersFacetsCache, cacheKey, facets, MAX_FACETS_CACHE);
  return facets;
}

// Per-runtime cached server detection info keyed by normalized server base + mode
let cachedServerInfo = null;

function lruSet(map, key, value, maxSize) {
  const k = String(key);
  if (map.has(k)) map.delete(k);
  map.set(k, value);
  if (map.size > maxSize) {
    const oldest = map.keys().next().value;
    map.delete(oldest);
  }
}

function rememberPlaybackMeta(playSessionId, itemId, mediaSourceId, playMethod) {
  if (!playSessionId || !itemId || !mediaSourceId) return;
  const key = String(playSessionId);
  const prev = playbackMetaCache.get(key);
  if (prev) playbackMetaCache.delete(key);
  playbackMetaCache.set(key, {
    itemId: String(itemId),
    mediaSourceId: String(mediaSourceId),
    playMethod: playMethod === 'Transcode' ? 'Transcode' : 'DirectPlay',
    started: prev ? prev.started : false,
  });
  if (playbackMetaCache.size > MAX_PLAYBACK_META_CACHE) {
    const oldest = playbackMetaCache.keys().next().value;
    playbackMetaCache.delete(oldest);
  }
}

function playbackMetaFor(session, itemId) {
  if (session) {
    const m = playbackMetaCache.get(String(session));
    if (m) return m;
  }
  let latest = null;
  let latestStarted = null;
  for (const m of playbackMetaCache.values()) {
    if (m.itemId !== String(itemId)) continue;
    latest = m;
    if (m.started) latestStarted = m;
  }
  return latestStarted || latest;
}

function hasStartedSibling(itemId, session) {
  for (const [key, m] of playbackMetaCache) {
    if (key !== String(session) && m.itemId === String(itemId) && m.started) return true;
  }
  return false;
}

function getServerBase(ctx) {
  const raw = (ctx.config.server || '').trim().replace(/\/+$/, '');
  if (!raw) {
    throw new ctx.Error('NeedsSetup', ctx.t('err_no_server'));
  }
  return raw;
}

function getClientIdentity(ctx) {
  const customUa = String(ctx.config.customUserAgent || '').trim();
  return {
    client: 'Dreama',
    device: ctx.device?.model || 'Dreama XR',
    version: ctx.device?.appVersion || '1.0.0',
    userAgent: customUa || null,
  };
}

function extractOrigin(rawUrl) {
  const s = String(rawUrl || '').trim();
  const m = /^(https?):\/\/(\[[^\]]+\]|[^/:?#]+)(?::(\d+))?(?:[/?#]|$)/i.exec(s);
  if (!m) return null;
  const scheme = m[1].toLowerCase();
  const host = m[2].toLowerCase();
  const port = m[3] ? Number(m[3]) : (scheme === 'https' ? 443 : 80);
  return `${scheme}://${host}:${port}`;
}

function isSameOrigin(urlA, urlB) {
  const oa = extractOrigin(urlA);
  const ob = extractOrigin(urlB);
  return oa !== null && ob !== null && oa === ob;
}

function parseServerVersion(rawVersion) {
  const m = /^(\d+)\.(\d+)(?:\.(\d+))?/.exec(String(rawVersion || '').trim());
  if (!m) return null;
  return {
    major: Number(m[1]),
    minor: Number(m[2]),
    patch: Number(m[3] || 0),
    raw: String(rawVersion).trim(),
  };
}

function detectEmbyFromInfo(info, parsed, hintEmby) {
  const prod = String(info?.ProductName || '').toLowerCase();
  if (prod.includes('emby')) return true;
  if (prod.includes('jellyfin')) return false;
  if (hintEmby) return true;
  // Emby servers are 4.x (4.6–4.9+); Jellyfin servers are >= 10.x
  if (parsed && parsed.major >= 4 && parsed.major < 10) return true;
  return false;
}

async function probePublicInfo(ctx, url, userAgent) {
  const headers = { Accept: 'application/json' };
  if (userAgent) headers['User-Agent'] = userAgent;
  const resp = await ctx.fetch(url, { method: 'GET', headers });
  let info = null;
  if (resp.status >= 200 && resp.status < 300) {
    try {
      const bodyText = resp.text();
      info = bodyText ? JSON.parse(bodyText) : null;
    } catch {
      info = null;
    }
  }
  return { status: resp.status, info };
}

async function ensureServerVersion(ctx) {
  const rawBase = getServerBase(ctx);
  const mode = String(ctx.config.serverType || 'auto').trim().toLowerCase();
  const cacheKey = `${rawBase}|${mode}`;
  if (cachedServerInfo && cachedServerInfo.cacheKey === cacheKey) {
    return cachedServerInfo;
  }

  const identity = getClientIdentity(ctx);
  const hasExplicitEmbySuffix = /\/emby$/i.test(rawBase);
  const rootBase = hasExplicitEmbySuffix ? rawBase.replace(/\/emby$/i, '') : rawBase;

  const probePlan = [];
  if (mode === 'emby' || hasExplicitEmbySuffix) {
    probePlan.push({ prefix: '/emby', url: `${rootBase}/emby/System/Info/Public`, hintEmby: true });
    if (!hasExplicitEmbySuffix) {
      probePlan.push({ prefix: '', url: `${rootBase}/System/Info/Public`, hintEmby: true });
    }
  } else if (mode === 'jellyfin') {
    probePlan.push({ prefix: '', url: `${rootBase}/System/Info/Public`, hintEmby: false });
  } else {
    probePlan.push({ prefix: '', url: `${rootBase}/System/Info/Public`, hintEmby: false });
    probePlan.push({ prefix: '/emby', url: `${rootBase}/emby/System/Info/Public`, hintEmby: true });
  }

  let matched = null;
  let lastStatus = 0;
  let hadNetworkError = false;

  for (const step of probePlan) {
    let res;
    try {
      res = await probePublicInfo(ctx, step.url, identity.userAgent);
    } catch (err) {
      hadNetworkError = true;
      ctx.log.warn(`Media server version probe failed (${step.url}): ${err.message || err}`);
      continue;
    }
    lastStatus = res.status;
    if (res.status >= 500) {
      throw new ctx.Error('Unavailable', 'Jellyfin / Emby 服务器暂时不可用，请稍后重试。');
    }
    if (res.status >= 200 && res.status < 300) {
      // If info is a valid JSON object (or non-empty success on primary probe), accept it
      if (res.info && typeof res.info === 'object') {
        matched = { prefix: step.prefix, info: res.info, hintEmby: step.hintEmby };
        break;
      }
      if (step === probePlan[probePlan.length - 1]) {
        matched = { prefix: step.prefix, info: null, hintEmby: step.hintEmby };
        break;
      }
    }
  }

  if (!matched) {
    if (lastStatus >= 500) {
      throw new ctx.Error('Unavailable', 'Jellyfin / Emby 服务器暂时不可用，请稍后重试。');
    }
    if (hadNetworkError || lastStatus < 200 || lastStatus >= 300) {
      throw new ctx.Error('Unavailable', ctx.t('err_connect'));
    }
  }

  const parsed = parseServerVersion(matched.info?.Version);
  const isEmby = mode === 'emby'
    ? true
    : (mode === 'jellyfin' ? false : detectEmbyFromInfo(matched.info, parsed, matched.hintEmby));
  const apiBase = `${rootBase}${matched.prefix}`;

  if (parsed) {
    if (isEmby) {
      if (parsed.major < 4 || (parsed.major === 4 && parsed.minor < 6)) {
        throw new ctx.Error(
          'Unsupported',
          `当前 Emby 服务器版本（${parsed.raw}）过低，请升级至 4.7 或更高版本。`,
        );
      }
      cachedServerInfo = {
        cacheKey,
        base: apiBase,
        rootBase,
        apiPrefix: matched.prefix,
        version: parsed.raw,
        isEmby: true,
        isLegacy108: true, // Emby uses /Users/{uid}/... routes
      };
      return cachedServerInfo;
    }
    if (parsed.major < 10 || (parsed.major === 10 && parsed.minor < 8)) {
      throw new ctx.Error(
        'Unsupported',
        `当前 Jellyfin 服务器版本（${parsed.raw}）过低，请升级至 10.8 或更高版本。`,
      );
    }
    const isLegacy108 = parsed.major === 10 && parsed.minor === 8;
    cachedServerInfo = {
      cacheKey,
      base: apiBase,
      rootBase,
      apiPrefix: matched.prefix,
      version: parsed.raw,
      isEmby: false,
      isLegacy108,
    };
    return cachedServerInfo;
  }

  cachedServerInfo = {
    cacheKey,
    base: apiBase,
    rootBase,
    apiPrefix: matched.prefix,
    version: 'unknown',
    isEmby,
    isLegacy108: isEmby,
  };
  return cachedServerInfo;
}

function buildRoutes(serverInfo, userId) {
  const uid = encodeURIComponent(userId);
  if (serverInfo?.isLegacy108 || serverInfo?.isEmby) {
    return {
      userViews: () => ({ path: `/Users/${uid}/Views`, query: {} }),
      resume: (q) => ({ path: `/Users/${uid}/Items/Resume`, query: q }),
      latest: (q) => ({ path: `/Users/${uid}/Items/Latest`, query: q }),
      items: (q) => ({ path: `/Users/${uid}/Items`, query: q }),
      itemDetail: (id, q) => ({ path: `/Users/${uid}/Items/${encodeURIComponent(id)}`, query: q }),
      favorite: (id) => ({ path: `/Users/${uid}/FavoriteItems/${encodeURIComponent(id)}`, query: {} }),
      played: (id) => ({ path: `/Users/${uid}/PlayedItems/${encodeURIComponent(id)}`, query: {} }),
    };
  }
  return {
    userViews: () => ({ path: '/UserViews', query: { userId } }),
    resume: (q) => ({ path: '/UserItems/Resume', query: { userId, ...q } }),
    latest: (q) => ({ path: '/Items/Latest', query: { userId, ...q } }),
    items: (q) => ({ path: '/Items', query: { userId, ...q } }),
    itemDetail: (id, q) => ({ path: `/Items/${encodeURIComponent(id)}`, query: { userId, ...q } }),
    favorite: (id) => ({ path: `/UserFavoriteItems/${encodeURIComponent(id)}`, query: { userId } }),
    played: (id) => ({ path: `/UserPlayedItems/${encodeURIComponent(id)}`, query: { userId } }),
  };
}

async function getDeviceId(ctx) {
  let id = await ctx.storage.get('deviceId');
  if (!id) {
    id = `depth3d-${ctx.crypto.sha256(ctx.instanceId).slice(0, 16)}`;
    await ctx.storage.set('deviceId', id);
  }
  return id;
}

async function buildAuthHeader(ctx, token) {
  const identity = getClientIdentity(ctx);
  const client = encodeURIComponent(identity.client);
  const device = encodeURIComponent(identity.device);
  const version = encodeURIComponent(identity.version);
  const deviceId = encodeURIComponent(await getDeviceId(ctx));
  let header = `MediaBrowser Client="${client}", Device="${device}", DeviceId="${deviceId}", Version="${version}"`;
  if (token) header += `, Token="${token}"`;
  return header;
}

function buildSameOriginHeaders(authHeader, identity, serverInfo, accessToken = '') {
  const headers = { Authorization: authHeader };
  if (accessToken) {
    headers['X-Emby-Token'] = accessToken;
  }
  if (serverInfo?.isEmby) {
    headers['X-Emby-Authorization'] = authHeader;
  }
  if (identity?.userAgent) {
    headers['User-Agent'] = identity.userAgent;
  }
  return headers;
}

async function requireSession(ctx) {
  getServerBase(ctx);
  const session = await ctx.storage.get('session');
  if (!session || !session.accessToken || !session.userId) {
    throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
  }
  const serverInfo = await ensureServerVersion(ctx);
  const routes = buildRoutes(serverInfo, session.userId);
  const authHeader = await buildAuthHeader(ctx, session.accessToken);
  const identity = getClientIdentity(ctx);
  const sameOriginHeaders = buildSameOriginHeaders(authHeader, identity, serverInfo, session.accessToken);
  return { base: serverInfo.base, session, authHeader, sameOriginHeaders, identity, serverInfo, routes };
}

function stripApiKeyFromUrl(rawUrl) {
  const qIdx = rawUrl.indexOf('?');
  if (qIdx < 0) return rawUrl;
  const pathPart = rawUrl.slice(0, qIdx);
  const queryPart = rawUrl.slice(qIdx + 1);
  const kept = queryPart
    .split('&')
    .filter((pair) => {
      if (!pair) return false;
      const eq = pair.indexOf('=');
      const key = (eq >= 0 ? pair.slice(0, eq) : pair).toLowerCase();
      return key !== 'api_key' && key !== 'apikey';
    });
  return kept.length > 0 ? `${pathPart}?${kept.join('&')}` : pathPart;
}

function resolveServerUrl(base, serverInfo, rawPath) {
  const s = String(rawPath || '').trim();
  if (/^https?:\/\//i.test(s)) return s;
  const norm = s.startsWith('/') ? s : `/${s}`;
  if (serverInfo?.apiPrefix && norm.toLowerCase().startsWith(`${serverInfo.apiPrefix.toLowerCase()}/`)) {
    return `${serverInfo.rootBase}${norm}`;
  }
  return `${base}${norm}`;
}

function normalizeCodecName(raw) {
  const c = String(raw || '').trim().toLowerCase();
  if (!c) return '';
  if (c === 'avc' || c === 'avc1' || c === 'h264' || c === 'x264') return 'h264';
  if (c === 'hevc' || c === 'h265' || c === 'hvc1' || c === 'hev1' || c === 'x265') return 'hevc';
  if (c === 'av1' || c === 'av01') return 'av1';
  return c;
}

function mapDeviceCodecsForJellyfin(codecs) {
  const list = Array.isArray(codecs) && codecs.length > 0 ? codecs : ['avc', 'hevc'];
  const mapped = [];
  for (const raw of list) {
    const jf = normalizeCodecName(raw);
    if (jf && !mapped.includes(jf)) mapped.push(jf);
  }
  return mapped.length > 0 ? mapped : ['h264', 'hevc'];
}

function canDeviceDirectPlayVideo(videoStream, ctx, jfCodecs) {
  if (!videoStream) return true;
  const maxWidth = Number(ctx.device?.maxWidth) || 3840;
  const maxHeight = Number(ctx.device?.maxHeight) || 2160;
  const width = Number(videoStream.Width) || 0;
  const height = Number(videoStream.Height) || 0;
  if ((width > 0 && width > maxWidth) || (height > 0 && height > maxHeight)) {
    return false;
  }
  const codec = normalizeCodecName(videoStream.Codec);
  if (codec && !jfCodecs.includes(codec)) {
    return false;
  }
  return true;
}

async function apiRequest(
  ctx,
  path,
  { method = 'GET', query = null, body = null, requireAuth = true, serverInfo = null } = {},
) {
  const effectiveInfo = serverInfo || cachedServerInfo || { base: getServerBase(ctx), isEmby: false };
  const base = effectiveInfo.base;
  let session;
  if (requireAuth) {
    session = await ctx.storage.get('session');
    if (!session || !session.accessToken || !session.userId) {
      throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
    }
  } else {
    session = await ctx.storage.get('session');
  }
  let url = `${base}${path.startsWith('/') ? path : `/${path}`}`;
  if (query) {
    const qs = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) {
      if (v !== undefined && v !== null && v !== '') qs.set(k, String(v));
    }
    const qStr = qs.toString();
    if (qStr) url += (url.includes('?') ? '&' : '?') + qStr;
  }

  const identity = getClientIdentity(ctx);
  const authHeader = await buildAuthHeader(ctx, session?.accessToken);
  const headers = {
    Accept: 'application/json',
    Authorization: authHeader,
  };
  if (effectiveInfo.isEmby) {
    headers['X-Emby-Authorization'] = authHeader;
  }
  if (identity.userAgent) {
    headers['User-Agent'] = identity.userAgent;
  }

  let resp;
  try {
    resp = await ctx.fetch(url, {
      method,
      headers,
      body: body !== null ? body : undefined,
    });
  } catch (err) {
    ctx.log.warn(`Jellyfin/Emby request failed (${method} ${path}): ${err.message || err}`);
    throw new ctx.Error('Unavailable', ctx.t('err_connect'));
  }

  if (resp.status === 401) {
    if (requireAuth) {
      await ctx.storage.remove('session');
      throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
    }
    throw new ctx.Error('AuthFailed', ctx.t('err_auth_failed'));
  }
  if (resp.status === 403) {
    throw new ctx.Error('Forbidden', '当前服务器账号没有访问此内容的权限。');
  }
  if (resp.status === 404) {
    throw new ctx.Error('NotFound', '服务器上已找不到这个内容。');
  }
  if (resp.status === 429) {
    const retry = parseInt(resp.headers['retry-after'] || '10', 10);
    throw new ctx.Error('RateLimited', '服务器限流，请稍后再试。', {
      retryAfterSec: Number.isFinite(retry) ? retry : 10,
    });
  }
  if (resp.status >= 500) {
    throw new ctx.Error('Unavailable', 'Jellyfin / Emby 服务器暂时不可用，请稍后重试。');
  }
  if (resp.status < 200 || resp.status >= 300) {
    throw new ctx.Error('Internal', `服务器返回了意外状态（${resp.status}）。`);
  }

  if (resp.status === 204) return null;
  const text = resp.text();
  if (!text) return null;
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
}

function buildImage(base, sameOriginHeaders, itemId, imageType, tag, blurHashMap, maxWidth) {
  if (!tag) return undefined;
  // S10: Never embed api_key in URL; authenticate image loads via Authorization header
  const url = `${base}/Items/${encodeURIComponent(itemId)}/Images/${imageType}?tag=${encodeURIComponent(tag)}&maxWidth=${maxWidth}&quality=90`;
  const blurhash = blurHashMap?.[imageType]?.[tag];
  const img = { url, headers: sameOriginHeaders };
  if (blurhash) img.blurhash = blurhash;
  return img;
}

function mapKind(jfType) {
  switch (jfType) {
    case 'Movie': return 'movie';
    case 'Series': return 'series';
    case 'Season': return 'season';
    case 'Episode': return 'episode';
    case 'BoxSet': return 'collection';
    case 'Folder':
    case 'CollectionFolder':
    case 'UserView':
      return 'folder';
    case 'TvChannel':
    case 'LiveTvChannel':
      return 'live';
    case 'Person': return 'person';
    default: return 'video';
  }
}

function inferStereoFromFilename(text) {
  const s = String(text || '');
  if (!s) return undefined;
  if (/(?:^|[\s._\-\[\(])(?:vr180|180x180|lr180|180_sbs|sbs180)(?:$|[\s._\-\]\)])/i.test(s)) return '180';
  if (/(?:^|[\s._\-\[\(])(?:vr360|360x180|360deg|360_ou|360_sbs)(?:$|[\s._\-\]\)])/i.test(s)) return '360';
  if (/(?:^|[\s._\-\[\(])(?:h-?sbs|f-?sbs|full-?sbs|half-?sbs|3d[.\-_ ]?sbs|sbs)(?:$|[\s._\-\]\)])/i.test(s)) return 'sbs';
  if (/(?:^|[\s._\-\[\(])(?:h-?tab|f-?tab|h-?ou|f-?ou|half-?ou|full-?ou|top-?bottom|3d[.\-_ ]?(?:ou|tab))(?:$|[\s._\-\]\)])/i.test(s)) return 'ou';
  return undefined;
}

function mapStereo(video3DFormat, pathHint = '') {
  // S10: Never map H.264 MVC to mvhevc — map MVC to '2d' (badge conveys 'MVC')
  switch (video3DFormat) {
    case 'HalfSideBySide':
    case 'FullSideBySide':
      return 'sbs';
    case 'HalfTopAndBottom':
    case 'FullTopAndBottom':
      return 'ou';
    case 'MVC':
      return '2d';
    default:
      return inferStereoFromFilename(pathHint);
  }
}

function classifyChapterKind(name) {
  const s = String(name || '').trim().toLowerCase();
  if (!s) return 'chapter';
  if (/^(?:intro|opening|op\b|片头|片头曲|序幕)/.test(s) || /\bintro\b|\bopening\b|片头/.test(s)) {
    return 'intro';
  }
  if (/^(?:outro|credits|ending|ed\b|片尾|片尾曲|演职员)/.test(s) || /\boutro\b|\bcredits\b|\bending\b|片尾/.test(s)) {
    return 'credits';
  }
  if (/recap|前情提要/.test(s)) return 'recap';
  if (/preview|下集预告|预告/.test(s)) return 'preview';
  if (/commercial|ad\b|sponsor|广告/.test(s)) return 'commercial';
  return 'chapter';
}

function normalizeChaptersFromRaw(rawChapters, durationMs = 0) {
  if (!Array.isArray(rawChapters) || rawChapters.length === 0) return [];
  const out = [];
  for (let i = 0; i < rawChapters.length; i++) {
    const ch = rawChapters[i];
    if (!ch || typeof ch.StartPositionTicks !== 'number') continue;
    const startMs = Math.max(0, Math.floor(ch.StartPositionTicks / TICKS_PER_MS));
    const nextStart = i + 1 < rawChapters.length && typeof rawChapters[i + 1]?.StartPositionTicks === 'number'
      ? Math.floor(rawChapters[i + 1].StartPositionTicks / TICKS_PER_MS)
      : (durationMs > startMs ? durationMs : undefined);
    const title = String(ch.Name || `章节 ${i + 1}`).trim() || `章节 ${i + 1}`;
    const entry = {
      title,
      startMs,
      kind: classifyChapterKind(title),
    };
    if (typeof nextStart === 'number' && nextStart > startMs) {
      entry.endMs = nextStart;
    }
    out.push(entry);
  }
  return out;
}

function mapMediaSegmentType(type) {
  switch (String(type || '').toLowerCase()) {
    case 'intro': return { kind: 'intro', title: '片头' };
    case 'outro': return { kind: 'credits', title: '片尾' };
    case 'recap': return { kind: 'recap', title: '前情提要' };
    case 'preview': return { kind: 'preview', title: '预告' };
    case 'commercial': return { kind: 'commercial', title: '广告' };
    default: return { kind: 'chapter', title: String(type || '章节') };
  }
}

async function fetchMediaSegments(ctx, itemId, serverInfo) {
  try {
    const data = await apiRequest(ctx, `/MediaSegments/${encodeURIComponent(itemId)}`, {
      method: 'GET',
      serverInfo,
    });
    const list = Array.isArray(data?.Items) ? data.Items : (Array.isArray(data) ? data : []);
    const out = [];
    for (const seg of list) {
      if (!seg || typeof seg.StartTicks !== 'number') continue;
      const startMs = Math.max(0, Math.floor(seg.StartTicks / TICKS_PER_MS));
      const endMs = typeof seg.EndTicks === 'number'
        ? Math.max(startMs, Math.floor(seg.EndTicks / TICKS_PER_MS))
        : undefined;
      const mapped = mapMediaSegmentType(seg.Type);
      const entry = {
        title: String(seg.Name || mapped.title),
        startMs,
        kind: mapped.kind,
      };
      if (typeof endMs === 'number' && endMs > startMs) {
        entry.endMs = endMs;
      }
      out.push(entry);
    }
    return out;
  } catch {
    // /MediaSegments is Jellyfin 10.10+ only; gracefully fall back to item.Chapters
    return [];
  }
}

function formatSubtitleLine(raw) {
  const parts = [];
  if (raw.Type === 'Episode') {
    if (raw.SeriesName) parts.push(raw.SeriesName);
    if (raw.ParentIndexNumber != null && raw.IndexNumber != null) {
      parts.push(`S${raw.ParentIndexNumber}E${raw.IndexNumber}`);
    } else if (raw.IndexNumber != null) {
      parts.push(`第 ${raw.IndexNumber} 集`);
    }
  } else {
    if (raw.ProductionYear) parts.push(String(raw.ProductionYear));
    if (Array.isArray(raw.Genres) && raw.Genres.length > 0) {
      parts.push(raw.Genres.slice(0, 2).join(' / '));
    }
  }
  return parts.length > 0 ? parts.join(' · ') : undefined;
}

function extractBadges(raw) {
  const badges = [];
  const streams = raw.MediaSources?.[0]?.MediaStreams || raw.MediaStreams || [];
  const video = streams.find((s) => s.Type === 'Video');
  if (video) {
    if (video.Width >= 3800 || video.Height >= 2100) badges.push('4K');
    else if (video.Width >= 1900 || video.Height >= 1000) badges.push('1080P');
    if (video.VideoRange && video.VideoRange !== 'SDR' && video.VideoRange !== 'Unknown') {
      badges.push(String(video.VideoRange));
    }
    if (video.Codec) badges.push(String(video.Codec).toUpperCase());
  }
  const audio = streams.find((s) => s.Type === 'Audio');
  if (audio?.Codec) {
    const ac = String(audio.Codec).toLowerCase();
    if (ac === 'truehd' || ac === 'mlp') badges.push('TrueHD');
    else if (ac === 'dtshd' || ac === 'dts' || ac === 'dca') badges.push('DTS');
  }
  if (raw.Video3DFormat === 'MVC') {
    badges.push('MVC', '3D');
  } else if (raw.Video3DFormat) {
    badges.push('3D');
  } else {
    const inferred = inferStereoFromFilename(raw.MediaSources?.[0]?.Path || raw.Path || raw.Name);
    if (inferred) badges.push(inferred.toUpperCase());
  }
  return badges.length > 0 ? badges : undefined;
}

function mapItem(raw, base, sameOriginHeaders, includeFullDetails = false) {
  const id = String(raw.Id);
  const kind = mapKind(raw.Type);
  const tags = raw.ImageTags || {};
  const blur = raw.ImageBlurHashes || {};

  const poster = buildImage(base, sameOriginHeaders, id, 'Primary', tags.Primary, blur, 600);
  const thumb = buildImage(base, sameOriginHeaders, id, 'Thumb', tags.Thumb, blur, 960)
    || (kind === 'episode' ? buildImage(base, sameOriginHeaders, id, 'Primary', tags.Primary, blur, 960) : undefined);

  let backdrop;
  if (Array.isArray(raw.BackdropImageTags) && raw.BackdropImageTags.length > 0) {
    backdrop = buildImage(base, sameOriginHeaders, id, 'Backdrop', raw.BackdropImageTags[0], blur, 1440);
  } else if (raw.ParentBackdropItemId && Array.isArray(raw.ParentBackdropImageTags) && raw.ParentBackdropImageTags.length > 0) {
    backdrop = buildImage(base, sameOriginHeaders, raw.ParentBackdropItemId, 'Backdrop', raw.ParentBackdropImageTags[0], blur, 1440);
  }

  const item = {
    id,
    kind,
    title: raw.Name || id,
  };

  const sub = formatSubtitleLine(raw);
  if (sub) item.subtitle = sub;
  if (poster) item.poster = poster;
  if (thumb) item.thumb = thumb;
  if (backdrop) item.backdrop = backdrop;
  if (typeof raw.ProductionYear === 'number' && raw.ProductionYear >= 1800 && raw.ProductionYear <= 3000) {
    item.year = raw.ProductionYear;
  }
  if (raw.Overview) item.overview = String(raw.Overview);
  if (typeof raw.CommunityRating === 'number' && raw.CommunityRating >= 0 && raw.CommunityRating <= 10) {
    item.rating = Math.round(raw.CommunityRating * 10) / 10;
  }
  const durationMs = typeof raw.RunTimeTicks === 'number' && raw.RunTimeTicks > 0
    ? Math.floor(raw.RunTimeTicks / TICKS_PER_MS)
    : 0;
  if (durationMs > 0) {
    item.durationMs = durationMs;
  }
  if (raw.UserData) {
    if (typeof raw.UserData.PlaybackPositionTicks === 'number' && raw.UserData.PlaybackPositionTicks > 0) {
      item.progressMs = Math.floor(raw.UserData.PlaybackPositionTicks / TICKS_PER_MS);
    }
    if (typeof raw.UserData.Played === 'boolean') item.played = raw.UserData.Played;
    if (typeof raw.UserData.IsFavorite === 'boolean') item.favorite = raw.UserData.IsFavorite;
  }
  const pathHint = raw.MediaSources?.[0]?.Path || raw.Path || raw.Name || '';
  const stereo = mapStereo(raw.Video3DFormat, pathHint);
  if (stereo) item.stereo = stereo;
  if (raw.ParentId || raw.SeasonId || raw.SeriesId) {
    item.parentId = String(raw.SeasonId || raw.ParentId || raw.SeriesId);
  }
  if (typeof raw.IndexNumber === 'number' && raw.IndexNumber >= 0) {
    item.index = raw.IndexNumber;
  }
  if (typeof raw.ChildCount === 'number' && raw.ChildCount >= 0) {
    item.childCount = raw.ChildCount;
  }

  const badges = extractBadges(raw);
  if (badges) item.badges = badges;

  if (Array.isArray(raw.Chapters) && raw.Chapters.length > 0) {
    const ch = normalizeChaptersFromRaw(raw.Chapters, durationMs);
    if (ch.length > 0) lruSet(chaptersCache, id, ch, MAX_AUX_CACHE);
  }

  if (includeFullDetails) {
    if (Array.isArray(raw.Genres) && raw.Genres.length > 0) {
      const cleanGenres = raw.Genres.filter(Boolean).map(String);
      item.genres = cleanGenres;
      item.tags = cleanGenres.map((g) => ({
        label: g,
        value: g,
        action: {
          kind: 'browse',
          categoryId: '',
          title: g,
          filters: { genre: [g] },
        },
      }));
    }
    if (Array.isArray(raw.People) && raw.People.length > 0) {
      item.people = raw.People.slice(0, 16)
        .filter((p) => p && p.Name)
        .map((p) => {
          const personName = String(p.Name);
          const person = {
            name: personName,
            action: {
              kind: 'search',
              query: personName,
              title: personName,
            },
          };
          if (p.Role || p.Type) person.role = String(p.Role || p.Type);
          if (p.Id) person.id = String(p.Id);
          if (p.Id && p.PrimaryImageTag) {
            person.image = buildImage(base, sameOriginHeaders, p.Id, 'Primary', p.PrimaryImageTag, null, 300);
          }
          return person;
        });
    }
    const extra = [];
    if (Array.isArray(raw.Studios) && raw.Studios.length > 0) {
      extra.push({ label: '出品', value: raw.Studios.map((s) => s.Name).filter(Boolean).join(' / ') });
    }
    const ms = raw.MediaSources?.[0];
    if (ms?.Container) extra.push({ label: '容器', value: String(ms.Container).toUpperCase() });
    if (ms?.Bitrate) extra.push({ label: '码率', value: `${(ms.Bitrate / 1_000_000).toFixed(1)} Mbps` });
    if (raw.Video3DFormat) extra.push({ label: '3D 格式', value: String(raw.Video3DFormat) });
    if (extra.length > 0) item.extra = extra;
  }

  return item;
}

function mapSubtitleFormat(codec) {
  const c = String(codec || '').toLowerCase();
  if (c === 'srt' || c === 'subrip') return 'srt';
  if (c === 'vtt' || c === 'webvtt') return 'vtt';
  if (c === 'ass' || c === 'ssa') return 'ass';
  return null;
}

function collectionIcon(collectionType) {
  switch (String(collectionType || '').toLowerCase()) {
    case 'movies': return 'movie';
    case 'tvshows': return 'tv';
    case 'boxsets': return 'collection';
    case 'livetv': return 'live';
    default: return 'folder';
  }
}

export default {
  async login(ctx) {
    getServerBase(ctx);
    const username = (ctx.config.username || '').trim();
    if (!username) {
      throw new ctx.Error('NeedsSetup', ctx.t('err_no_user'));
    }
    const password = ctx.config.password || '';
    const serverInfo = await ensureServerVersion(ctx);

    const data = await apiRequest(ctx, '/Users/AuthenticateByName', {
      method: 'POST',
      body: { Username: username, Pw: password },
      requireAuth: false,
      serverInfo,
    });
    if (!data || !data.AccessToken || !data.User?.Id) {
      throw new ctx.Error('AuthFailed', ctx.t('err_auth_failed'));
    }

    const session = {
      accessToken: data.AccessToken,
      userId: data.User.Id,
      userName: data.User.Name || username,
      serverId: data.ServerId || '',
    };
    await ctx.storage.set('session', session);

    const identity = getClientIdentity(ctx);
    const authHeader = await buildAuthHeader(ctx, session.accessToken);
    const sameOriginHeaders = buildSameOriginHeaders(authHeader, identity, serverInfo, session.accessToken);
    const user = { name: session.userName };
    if (data.User.PrimaryImageTag) {
      user.avatar = {
        url: `${serverInfo.base}/Users/${encodeURIComponent(session.userId)}/Images/Primary?tag=${encodeURIComponent(data.User.PrimaryImageTag)}`,
        headers: sameOriginHeaders,
      };
    }
    return { ok: true, user };
  },

  async logout(ctx) {
    try {
      const serverInfo = await ensureServerVersion(ctx);
      await apiRequest(ctx, '/Sessions/Logout', { method: 'POST', requireAuth: true, serverInfo });
    } catch {
      // Ignore network errors when signing out locally
    }
    filtersFacetsCache.clear();
    await ctx.storage.remove('session');
  },

  async home(ctx) {
    const { base, session, sameOriginHeaders, serverInfo, routes } = await requireSession(ctx);
    const shelves = [];

    const resumeReq = routes.resume({
      Limit: 12,
      Recursive: 'true',
      MediaTypes: 'Video',
      Fields: 'Overview,Genres,MediaSources,UserData',
    });
    const viewsReq = routes.userViews();
    const favReq = routes.items({
      Filters: 'IsFavorite',
      Recursive: 'true',
      IncludeItemTypes: 'Movie,Series,Episode,BoxSet',
      Limit: 12,
      SortBy: 'DateCreated',
      SortOrder: 'Descending',
      Fields: 'Overview,Genres,MediaSources,UserData',
    });

    const [resumeRes, nextUpRes, viewsRes, favRes] = await Promise.allSettled([
      apiRequest(ctx, resumeReq.path, { query: resumeReq.query, serverInfo }),
      apiRequest(ctx, '/Shows/NextUp', {
        query: {
          userId: session.userId,
          Limit: 12,
          Fields: 'Overview,UserData',
        },
        serverInfo,
      }),
      apiRequest(ctx, viewsReq.path, { query: viewsReq.query, serverInfo }),
      apiRequest(ctx, favReq.path, { query: favReq.query, serverInfo }),
    ]);

    for (const r of [resumeRes, nextUpRes, viewsRes, favRes]) {
      if (r.status === 'rejected' && r.reason?.code === 'NeedsAuth') {
        throw r.reason;
      }
    }
    if (resumeRes.status === 'rejected' && nextUpRes.status === 'rejected' && viewsRes.status === 'rejected') {
      throw resumeRes.reason;
    }

    if (resumeRes.status === 'fulfilled') {
      const resume = resumeRes.value;
      if (Array.isArray(resume?.Items) && resume.Items.length > 0) {
        shelves.push({
          id: 'jf-resume',
          title: ctx.t('shelf_resume'),
          style: 'continue',
          items: resume.Items.map((it) => mapItem(it, base, sameOriginHeaders)),
        });
      }
    } else {
      ctx.log.warn(`Jellyfin/Emby home resume shelf failed: ${resumeRes.reason?.message || resumeRes.reason}`);
    }

    if (nextUpRes.status === 'fulfilled') {
      const nextUp = nextUpRes.value;
      if (Array.isArray(nextUp?.Items) && nextUp.Items.length > 0) {
        shelves.push({
          id: 'jf-nextup',
          title: ctx.t('shelf_next_up'),
          style: 'thumb',
          items: nextUp.Items.map((it) => mapItem(it, base, sameOriginHeaders)),
        });
      }
    } else {
      ctx.log.warn(`Jellyfin/Emby home nextUp shelf failed: ${nextUpRes.reason?.message || nextUpRes.reason}`);
    }

    if (favRes.status === 'fulfilled') {
      const favs = favRes.value;
      if (Array.isArray(favs?.Items) && favs.Items.length > 0) {
        shelves.push({
          id: 'jf-favorites',
          title: ctx.t('shelf_favorites'),
          style: 'poster',
          items: favs.Items.map((it) => mapItem(it, base, sameOriginHeaders)),
        });
      }
    }

    if (viewsRes.status === 'fulfilled') {
      const views = viewsRes.value;
      const videoViews = (views?.Items || [])
        .filter((v) => !['music', 'books', 'photos'].includes(String(v.CollectionType || '').toLowerCase()))
        .slice(0, 4);

      const latestResults = await Promise.allSettled(
        videoViews.map((view) => {
          const req = routes.latest({
            ParentId: view.Id,
            Limit: 16,
            Fields: 'Overview,Genres,UserData,MediaSources',
          });
          return apiRequest(ctx, req.path, { query: req.query, serverInfo }).then((latest) => ({ view, latest }));
        }),
      );

      for (const r of latestResults) {
        if (r.status === 'rejected') {
          if (r.reason?.code === 'NeedsAuth') throw r.reason;
          ctx.log.warn(`Jellyfin/Emby home latest shelf failed: ${r.reason?.message || r.reason}`);
          continue;
        }
        const { view, latest } = r.value;
        if (Array.isArray(latest) && latest.length > 0) {
          shelves.push({
            id: `jf-latest-${view.Id}`,
            title: ctx.t('shelf_latest', { name: view.Name }),
            style: 'poster',
            more: String(view.Id),
            items: latest.map((it) => mapItem(it, base, sameOriginHeaders)),
          });
        }
      }
    } else {
      ctx.log.warn(`Jellyfin/Emby home views failed: ${viewsRes.reason?.message || viewsRes.reason}`);
    }

    return shelves;
  },

  async categories(ctx) {
    const { serverInfo, routes } = await requireSession(ctx);
    const req = routes.userViews();
    const views = await apiRequest(ctx, req.path, { query: req.query, serverInfo });
    return (views?.Items || [])
      .filter((v) => !['music', 'books', 'photos'].includes(String(v.CollectionType || '').toLowerCase()))
      .map((v) => ({
        id: String(v.Id),
        title: String(v.Name || v.Id),
        icon: collectionIcon(v.CollectionType),
      }));
  },

  async browse(ctx, { categoryId = '', cursor = null, sort = null, filters = null, query = null } = {}) {
    const { base, sameOriginHeaders, serverInfo, routes } = await requireSession(ctx);
    const searchTerm = String(query || '').trim();
    const hasFilterCriteria = Boolean(
      searchTerm ||
      (typeof sort === 'string' && sort.trim().length > 0) ||
      (filters && typeof filters === 'object' && Object.keys(filters).length > 0),
    );

    if (!categoryId && !hasFilterCriteria) {
      const req = routes.userViews();
      const views = await apiRequest(ctx, req.path, { query: req.query, serverInfo });
      const items = (views?.Items || [])
        .filter((v) => !['music', 'books', 'photos'].includes(String(v.CollectionType || '').toLowerCase()))
        .map((v) => mapItem(v, base, sameOriginHeaders));
      return { items, next: null };
    }

    const startIndex = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const itemQuery = {
      StartIndex: startIndex,
      Limit: PAGE_LIMIT,
      Fields: 'Overview,Genres,MediaSources,MediaStreams,UserData,ChildCount',
    };
    if (categoryId) {
      itemQuery.ParentId = categoryId;
      if (hasFilterCriteria) itemQuery.Recursive = 'true';
    } else {
      itemQuery.Recursive = 'true';
      itemQuery.IncludeItemTypes = 'Movie,Series,BoxSet,Video';
    }

    const { clientFilterHdr } = applyJellyfinSortAndFilters(itemQuery, {
      sort,
      filters,
      searchTerm,
    });

    const req = routes.items(itemQuery);
    const data = await apiRequest(ctx, req.path, { query: req.query, serverInfo });
    const rawItems = Array.isArray(data?.Items) ? data.Items : [];
    const filteredRaw = clientFilterHdr ? rawItems.filter(isHdrItem) : rawItems;
    const total = Number(data?.TotalRecordCount ?? rawItems.length);
    const nextIdx = startIndex + rawItems.length;
    return {
      items: filteredRaw.map((it) => mapItem(it, base, sameOriginHeaders)),
      next: rawItems.length > 0 && nextIdx < total ? String(nextIdx) : null,
    };
  },

  async filters(ctx, { categoryId = '' } = {}) {
    let dynamicGenres = [];
    let dynamicYears = [];
    const cat = String(categoryId || '').trim();
    if (cat) {
      try {
        const facets = await fetchLibraryFilterFacets(ctx, cat);
        dynamicGenres = facets.genres || [];
        dynamicYears = facets.years || [];
      } catch {
        // Fallback to static options when unauthenticated or endpoint unavailable
      }
    }
    const genreList = dynamicGenres.length > 0 ? dynamicGenres : JELLYFIN_FALLBACK_GENRES;
    const yearOptions = dynamicYears.slice(0, 30).map((y) => ({ value: String(y), label: `${y} 年` }));
    const minYear = dynamicYears.length > 0 ? Math.min(1950, dynamicYears[dynamicYears.length - 1]) : 1950;
    const maxYear = dynamicYears.length > 0 ? Math.max(2026, dynamicYears[0]) : 2026;

    return {
      sorts: [
        { value: 'date_desc', label: '最近添加' },
        { value: 'date_asc', label: '最早添加' },
        { value: 'year_desc', label: '最新上映' },
        { value: 'year_asc', label: '最早上映' },
        { value: 'rating_desc', label: '评分最高' },
        { value: 'rating_asc', label: '评分最低' },
        { value: 'name_asc', label: '名称 A-Z' },
        { value: 'name_desc', label: '名称 Z-A' },
      ],
      filters: [
        {
          key: 'status',
          label: '观看状态',
          kind: 'multi',
          options: [
            { value: 'IsUnplayed', label: '未观看' },
            { value: 'IsPlayed', label: '已观看' },
            { value: 'IsFavorite', label: '已收藏' },
            { value: 'IsResumable', label: '继续观看' },
          ],
        },
        {
          key: 'genre',
          label: '流派',
          kind: 'multi',
          searchable: true,
          options: genreList.map((g) => ({ value: g, label: g })),
        },
        {
          key: 'resolution',
          label: '画质与规格',
          kind: 'select',
          options: [
            { value: '', label: '全部画质' },
            { value: '4k', label: '4K 超清' },
            { value: '1080p', label: '1080p 高清' },
            { value: '3d', label: '3D 立体' },
            { value: 'hdr', label: 'HDR / 杜比视界' },
          ],
        },
        {
          key: 'year',
          label: '年份',
          kind: 'year_month',
          allowMonth: false,
          yearRange: { min: minYear, max: maxYear },
          options: yearOptions,
        },
        {
          key: 'type',
          label: '内容类型',
          kind: 'select',
          options: [
            { value: '', label: '全部类型' },
            { value: 'Movie', label: '电影' },
            { value: 'Series', label: '剧集' },
            { value: 'BoxSet', label: '合集' },
          ],
        },
      ],
      defaultSort: 'date_desc',
      supportsBrowseQuery: true,
      supportsSearchWithFilters: true,
      supportsHideWatched: true,
    };
  },

  async detail(ctx, { itemId }) {
    const { base, session, sameOriginHeaders, serverInfo, routes } = await requireSession(ctx);
    const detailReq = routes.itemDetail(itemId, {
      Fields: 'Overview,Genres,People,MediaSources,MediaStreams,Studios,ChildCount,UserData,Chapters',
    });
    const raw = await apiRequest(ctx, detailReq.path, { query: detailReq.query, serverInfo });
    const item = mapItem(raw, base, sameOriginHeaders, true);

    if (raw.Type === 'Series') {
      const seasonsResp = await apiRequest(ctx, `/Shows/${encodeURIComponent(itemId)}/Seasons`, {
        query: { userId: session.userId, Fields: 'Overview,ChildCount,UserData' },
        serverInfo,
      });
      item.seasons = (seasonsResp?.Items || []).map((s) => mapItem(s, base, sameOriginHeaders));
    } else if (raw.Type === 'Season' && raw.SeriesId) {
      const epsResp = await apiRequest(ctx, `/Shows/${encodeURIComponent(raw.SeriesId)}/Episodes`, {
        query: {
          SeasonId: itemId,
          userId: session.userId,
          Fields: 'Overview,UserData,MediaSources,Chapters',
        },
        serverInfo,
      });
      const eps = (epsResp?.Items || []).map((e) => mapItem(e, base, sameOriginHeaders));
      for (let i = 0; i + 1 < eps.length; i++) {
        lruSet(nextEpisodeCache, eps[i].id, eps[i + 1].id, MAX_AUX_CACHE);
      }
      item.episodes = eps;
    } else if (raw.Type === 'BoxSet') {
      const boxReq = routes.items({
        ParentId: itemId,
        SortBy: 'PremiereDate,SortName',
        SortOrder: 'Ascending',
        Fields: 'Overview,Genres,MediaSources,UserData,ChildCount',
      });
      const boxResp = await apiRequest(ctx, boxReq.path, { query: boxReq.query, serverInfo });
      const children = (boxResp?.Items || []).map((c) => mapItem(c, base, sameOriginHeaders));
      if (children.length > 0) {
        item.episodes = children;
        item.childCount = children.length;
        for (let i = 0; i + 1 < children.length; i++) {
          lruSet(nextEpisodeCache, children[i].id, children[i + 1].id, MAX_AUX_CACHE);
        }
      }
    }

    if (raw.Type === 'Movie' || raw.Type === 'Series') {
      try {
        const similar = await apiRequest(ctx, `/Items/${encodeURIComponent(itemId)}/Similar`, {
          query: { userId: session.userId, Limit: 8, Fields: 'UserData' },
          serverInfo,
        });
        if (Array.isArray(similar?.Items) && similar.Items.length > 0) {
          item.related = similar.Items.map((r) => mapItem(r, base, sameOriginHeaders));
        }
      } catch {
        // Similar items are optional
      }
    }

    return item;
  },

  async playback(ctx, { itemId, quality = null, audio = null }) {
    const { base, session, sameOriginHeaders, identity, serverInfo } = await requireSession(ctx);
    const selectedQuality = quality && QUALITY_PROFILES[quality]
      ? quality
      : (QUALITY_PROFILES[ctx.config.quality] ? ctx.config.quality : 'direct');
    const profile = QUALITY_PROFILES[selectedQuality];
    const jfCodecs = mapDeviceCodecsForJellyfin(ctx.device.codecs);
    const wantTranscodeProfile = selectedQuality !== 'direct';
    const maxBitrate = profile.bitrate > 0 ? profile.bitrate : 120_000_000;
    const deviceMaxWidth = Number(ctx.device?.maxWidth) || 3840;
    const deviceMaxHeight = Number(ctx.device?.maxHeight) || 2160;
    const effectiveMaxWidth = profile.maxWidth > 0 ? Math.min(profile.maxWidth, deviceMaxWidth) : deviceMaxWidth;
    const effectiveMaxHeight = profile.maxHeight > 0 ? Math.min(profile.maxHeight, deviceMaxHeight) : deviceMaxHeight;

    const codecConditions = [
      {
        Condition: 'LessThanEqual',
        Property: 'Width',
        Value: String(effectiveMaxWidth),
        IsRequired: false,
      },
      {
        Condition: 'LessThanEqual',
        Property: 'Height',
        Value: String(effectiveMaxHeight),
        IsRequired: false,
      },
    ];

    const body = {
      UserId: session.userId,
      MaxStreamingBitrate: maxBitrate,
      AutoOpenLiveStream: true,
      DeviceProfile: {
        Name: identity.client,
        MaxStreamingBitrate: maxBitrate,
        DirectPlayProfiles: wantTranscodeProfile
          ? []
          : [
              {
                Container: DIRECT_PLAY_CONTAINERS,
                Type: 'Video',
                VideoCodec: jfCodecs.join(','),
                AudioCodec: DIRECT_PLAY_AUDIO_CODECS,
              },
            ],
        TranscodingProfiles: [
          {
            Container: 'ts',
            Type: 'Video',
            Protocol: 'hls',
            VideoCodec: jfCodecs.includes('hevc') ? 'h264,hevc' : 'h264',
            AudioCodec: 'aac',
            Context: 'Streaming',
          },
        ],
        CodecProfiles: [
          {
            Type: 'Video',
            Conditions: codecConditions,
          },
        ],
        SubtitleProfiles: [
          { Format: 'srt', Method: 'External' },
          { Format: 'vtt', Method: 'External' },
          { Format: 'ass', Method: 'External' },
          { Format: 'ssa', Method: 'External' },
        ],
      },
    };
    if (audio !== null && audio !== undefined && String(audio).trim() !== '') {
      const audioIdx = parseInt(String(audio), 10);
      if (Number.isFinite(audioIdx)) body.AudioStreamIndex = audioIdx;
    }

    const pbResp = await apiRequest(ctx, `/Items/${encodeURIComponent(itemId)}/PlaybackInfo`, {
      method: 'POST',
      query: { userId: session.userId },
      body,
      serverInfo,
    });

    const source = pbResp?.MediaSources?.[0];
    if (!source) {
      throw new ctx.Error('Unsupported', '服务器未返回可用的媒体流，无法播放。');
    }

    const mediaSourceId = source.Id || itemId;
    const playSessionId = pbResp.PlaySessionId || `jf-${Date.now()}-${++fallbackSessionSeq}`;
    const deviceId = await getDeviceId(ctx);

    const streams = Array.isArray(source.MediaStreams) ? source.MediaStreams : [];
    const primaryVideoStream = streams.find((s) => s.Type === 'Video') || null;
    const audios = streams
      .filter((s) => s.Type === 'Audio')
      .map((s) => ({
        id: String(s.Index),
        label: s.DisplayTitle || s.Title || s.Language || `音轨 ${s.Index}`,
        ...(s.Language ? { lang: String(s.Language) } : {}),
      }));

    const subtitles = [];
    for (const s of streams) {
      if (s.Type !== 'Subtitle') continue;
      const fmt = mapSubtitleFormat(s.Codec);
      if (!fmt) continue;
      const rawSubUrl = s.DeliveryUrl
        ? resolveServerUrl(base, serverInfo, s.DeliveryUrl)
        : `${base}/Videos/${encodeURIComponent(itemId)}/${encodeURIComponent(mediaSourceId)}/Subtitles/${s.Index}/0/Stream.${fmt}`;
      const cleanSubUrl = stripApiKeyFromUrl(rawSubUrl);
      const subEntry = {
        id: String(s.Index),
        label: s.DisplayTitle || s.Title || s.Language || `字幕 ${s.Index}`,
        ...(s.Language ? { lang: String(s.Language) } : {}),
        url: cleanSubUrl,
        format: fmt,
        ...(s.IsDefault ? { default: true } : {}),
      };
      // Only send Authorization to subtitles hosted on the same origin
      if (isSameOrigin(cleanSubUrl, base)) {
        subEntry.headers = sameOriginHeaders;
      }
      subtitles.push(subEntry);
    }

    let url;
    let mime;
    const deviceCanDirectPlay = canDeviceDirectPlayVideo(primaryVideoStream, ctx, jfCodecs);
    const useTranscode = wantTranscodeProfile || source.SupportsDirectPlay === false || !deviceCanDirectPlay;
    const playMethod = useTranscode ? 'Transcode' : 'DirectPlay';

    if (!useTranscode) {
      if (source.DirectStreamUrl) {
        url = stripApiKeyFromUrl(resolveServerUrl(base, serverInfo, source.DirectStreamUrl));
      } else {
        const qs = new URLSearchParams({
          Static: 'true',
          MediaSourceId: mediaSourceId,
          PlaySessionId: playSessionId,
          DeviceId: deviceId,
        });
        url = `${base}/Videos/${encodeURIComponent(itemId)}/stream?${qs.toString()}`;
      }
    } else if (source.TranscodingUrl) {
      const fullTranscodeUrl = resolveServerUrl(base, serverInfo, source.TranscodingUrl);
      url = stripApiKeyFromUrl(fullTranscodeUrl);
      mime = 'application/x-mpegURL';
    } else {
      const qs = new URLSearchParams({
        MediaSourceId: mediaSourceId,
        PlaySessionId: playSessionId,
        DeviceId: deviceId,
        VideoCodec: jfCodecs.includes('hevc') ? 'h264,hevc' : 'h264',
        AudioCodec: 'aac',
        VideoBitrate: String(profile.bitrate || 8_000_000),
        MaxWidth: String(effectiveMaxWidth),
        MaxHeight: String(effectiveMaxHeight),
      });
      if (audio) qs.set('AudioStreamIndex', String(audio));
      url = `${base}/Videos/${encodeURIComponent(itemId)}/master.m3u8?${qs.toString()}`;
      mime = 'application/x-mpegURL';
    }

    const qualities = Object.values(QUALITY_PROFILES).map((q) => ({
      id: q.id,
      label: q.label,
      selected: q.id === selectedQuality,
    }));

    // Never attach Authorization header when stream URL points to a different origin (e.g. 302/CDN)
    let streamHeaders = {};
    if (isSameOrigin(url, base)) {
      streamHeaders = sameOriginHeaders;
    } else if (identity.userAgent) {
      streamHeaders = { 'User-Agent': identity.userAgent };
    }

    const durationMs = typeof source.RunTimeTicks === 'number' && source.RunTimeTicks > 0
      ? Math.floor(source.RunTimeTicks / TICKS_PER_MS)
      : 0;

    // Fetch Jellyfin 10.10+ MediaSegments (Intro/Outro/Recap), falling back to item.Chapters
    let chapters = [];
    if (!serverInfo.isEmby) {
      chapters = await fetchMediaSegments(ctx, itemId, serverInfo);
    }
    if (chapters.length === 0) {
      if (Array.isArray(source.Chapters) && source.Chapters.length > 0) {
        chapters = normalizeChaptersFromRaw(source.Chapters, durationMs);
      } else if (chaptersCache.has(String(itemId))) {
        chapters = chaptersCache.get(String(itemId));
      }
    }

    const result = {
      url,
      headers: streamHeaders,
      qualities,
      session: playSessionId,
    };
    if (durationMs > 0) result.durationMs = durationMs;
    if (mime) result.mime = mime;
    if (subtitles.length > 0) result.subtitles = subtitles;
    if (audios.length > 0) result.audios = audios;
    if (source.IsInfiniteStream) result.live = true;
    const stereo = mapStereo(source.Video3DFormat, source.Path || source.Name || '');
    if (stereo) result.stereo = stereo;
    if (chapters.length > 0) result.chapters = chapters;
    const nextId = nextEpisodeCache.get(String(itemId));
    if (nextId) result.next = nextId;

    rememberPlaybackMeta(playSessionId, itemId, mediaSourceId, playMethod);
    return result;
  },

  async search(ctx, { query = '', cursor = null, kind = null, sort = null, filters = null } = {}) {
    const term = String(query ?? '').trim();
    if (!term) {
      return { items: [], next: null };
    }
    const { base, sameOriginHeaders, serverInfo, routes } = await requireSession(ctx);
    const startIndex = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const typeMap = {
      movie: 'Movie',
      series: 'Series,Episode',
      episode: 'Episode',
      collection: 'BoxSet',
      video: 'Video',
    };
    const itemQuery = {
      SearchTerm: term,
      Recursive: 'true',
      IncludeItemTypes: (kind && typeMap[kind]) || 'Movie,Series,Episode,Video,BoxSet',
      StartIndex: startIndex,
      Limit: 30,
      Fields: 'Overview,Genres,MediaSources,MediaStreams,UserData,ChildCount',
    };
    let clientFilterHdr = false;
    if (sort || (filters && typeof filters === 'object' && Object.keys(filters).length > 0)) {
      const res = applyJellyfinSortAndFilters(itemQuery, { sort, filters });
      clientFilterHdr = res.clientFilterHdr;
      if (kind && typeMap[kind]) {
        itemQuery.IncludeItemTypes = typeMap[kind];
      }
    }
    const req = routes.items(itemQuery);
    const data = await apiRequest(ctx, req.path, { query: req.query, serverInfo });
    const rawItems = Array.isArray(data?.Items) ? data.Items : [];
    const filteredRaw = clientFilterHdr ? rawItems.filter(isHdrItem) : rawItems;
    const total = Number(data?.TotalRecordCount ?? rawItems.length);
    const nextIdx = startIndex + rawItems.length;
    return {
      items: filteredRaw.map((it) => mapItem(it, base, sameOriginHeaders)),
      next: rawItems.length > 0 && nextIdx < total ? String(nextIdx) : null,
    };
  },

  async suggest(ctx, { query = '' } = {}) {
    const term = String(query ?? '').trim();
    if (!term) return [];
    const { session, serverInfo } = await requireSession(ctx);
    const data = await apiRequest(ctx, '/Search/Hints', {
      query: { searchTerm: term, userId: session.userId, limit: 8 },
      serverInfo,
    });
    const seen = new Set();
    const out = [];
    for (const h of data?.SearchHints || []) {
      const name = h?.Name ? String(h.Name).trim() : '';
      if (!name) continue;
      const key = name.toLowerCase();
      if (!seen.has(key)) {
        seen.add(key);
        out.push(name);
      }
    }
    return out;
  },

  async reportProgress(ctx, { itemId, positionMs = 0, durationMs = 0, event = 'progress', session = null }) {
    const { serverInfo } = await requireSession(ctx);
    const ticks = Math.max(0, Math.floor(Number(positionMs) * TICKS_PER_MS));
    const meta = playbackMetaFor(session, itemId);
    const mediaSourceId = meta?.mediaSourceId || itemId;
    const playMethod = meta?.playMethod || 'DirectPlay';
    const payload = {
      ItemId: itemId,
      MediaSourceId: mediaSourceId,
      PositionTicks: ticks,
      IsPaused: event === 'pause',
      PlayMethod: playMethod,
      PlaySessionId: session || undefined,
    };
    if (event === 'start') {
      await apiRequest(ctx, '/Sessions/Playing', { method: 'POST', body: payload, serverInfo });
      if (meta) meta.started = true;
    } else if (event === 'stop' || event === 'finish') {
      if (meta && session && !meta.started && hasStartedSibling(itemId, session)) {
        if (meta.playMethod === 'Transcode') {
          await apiRequest(ctx, '/Videos/ActiveEncodings', {
            method: 'DELETE',
            query: { deviceId: await getDeviceId(ctx), playSessionId: String(session) },
            serverInfo,
          });
        }
        return;
      }
      await apiRequest(ctx, '/Sessions/Playing/Stopped', { method: 'POST', body: payload, serverInfo });
    } else {
      await apiRequest(ctx, '/Sessions/Playing/Progress', { method: 'POST', body: payload, serverInfo });
    }
  },

  async setFavorite(ctx, { itemId, favorite }) {
    const { serverInfo, routes } = await requireSession(ctx);
    const req = routes.favorite(itemId);
    await apiRequest(ctx, req.path, {
      method: favorite ? 'POST' : 'DELETE',
      query: req.query,
      serverInfo,
    });
  },

  async setPlayed(ctx, { itemId, played }) {
    const { serverInfo, routes } = await requireSession(ctx);
    const req = routes.played(itemId);
    await apiRequest(ctx, req.path, {
      method: played ? 'POST' : 'DELETE',
      query: req.query,
      serverInfo,
    });
  },
};
