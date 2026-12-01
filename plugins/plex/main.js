// depth3d Plex Media Server Plugin (v1.0)
// Supports both manual X-Plex-Token and plex.tv/api/v2/pins PIN/QR OAuth login,
// Continue Watching / On Deck + per-section Recently Added shelves, movie/show/season/episode
// browsing with sorting/filtering/pagination, hub search, Direct Play + Universal Transcode HLS
// fallback, sidecar/embedded text subtitles, Intro/Credits Marker & Chapter extraction,
// 3D filename stereo inference, scrobble/unscrobble, and /:/timeline progress sync.

const PLEX_TV = 'https://plex.tv';
const PAGE_LIMIT = 40;
const MAX_CACHE = 64;

const QUALITY_PROFILES = {
  direct: { id: 'direct', label: '原画直连', bitrateKbps: 0, resolution: '', maxWidth: 0, maxHeight: 0 },
  '1080p': { id: '1080p', label: '1080P (10 Mbps)', bitrateKbps: 10000, resolution: '1920x1080', maxWidth: 1920, maxHeight: 1080 },
  '720p': { id: '720p', label: '720P (4 Mbps)', bitrateKbps: 4000, resolution: '1280x720', maxWidth: 1280, maxHeight: 720 },
  '480p': { id: '480p', label: '480P (1.5 Mbps)', bitrateKbps: 1500, resolution: '854x480', maxWidth: 854, maxHeight: 480 },
};

const nextEpisodeCache = new Map();
let sessionSeq = 0;

function lruSet(map, key, val) {
  const k = String(key);
  if (map.has(k)) map.delete(k);
  map.set(k, val);
  if (map.size > MAX_CACHE) {
    map.delete(map.keys().next().value);
  }
}

function getServerBase(ctx) {
  const raw = String(ctx.config.server || '').trim().replace(/\/+$/, '');
  if (!raw) {
    throw new ctx.Error('NeedsSetup', ctx.t('err_no_server'));
  }
  return raw;
}

function extractOrigin(rawUrl) {
  const m = /^(https?):\/\/(\[[^\]]+\]|[^/:?#]+)(?::(\d+))?(?:[/?#]|$)/i.exec(String(rawUrl || '').trim());
  if (!m) return null;
  const scheme = m[1].toLowerCase();
  const host = m[2].toLowerCase();
  const port = m[3] ? Number(m[3]) : (scheme === 'https' ? 443 : 80);
  return `${scheme}://${host}:${port}`;
}

function isSameOrigin(a, b) {
  const oa = extractOrigin(a);
  const ob = extractOrigin(b);
  return oa !== null && ob !== null && oa === ob;
}

async function getClientId(ctx) {
  let id = await ctx.storage.get('clientId');
  if (!id) {
    id = `dreama-plex-${ctx.crypto.sha256(ctx.instanceId).slice(0, 16)}`;
    await ctx.storage.set('clientId', id);
  }
  return id;
}

async function buildPlexHeaders(ctx, token) {
  const clientId = await getClientId(ctx);
  const headers = {
    Accept: 'application/json',
    'X-Plex-Product': 'Dreama',
    'X-Plex-Version': String(ctx.device?.appVersion || '1.0.0'),
    'X-Plex-Client-Identifier': clientId,
    'X-Plex-Platform': 'Android',
    'X-Plex-Device': String(ctx.device?.model || 'Quest 3S'),
    'X-Plex-Device-Name': String(ctx.device?.model || 'Dreama'),
  };
  if (token) headers['X-Plex-Token'] = token;
  return headers;
}

async function resolveToken(ctx) {
  const session = await ctx.storage.get('session');
  if (session && session.token) return String(session.token);
  const manual = String(ctx.config.token || '').trim();
  if (manual) return manual;
  throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
}

async function pmsRequest(ctx, path, { method = 'GET', query = null } = {}) {
  const base = getServerBase(ctx);
  const token = await resolveToken(ctx);
  let url = `${base}${path.startsWith('/') ? path : `/${path}`}`;
  if (query) {
    const qs = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) {
      if (v !== undefined && v !== null && v !== '') qs.set(k, String(v));
    }
    const qStr = qs.toString();
    if (qStr) url += (url.includes('?') ? '&' : '?') + qStr;
  }

  const headers = await buildPlexHeaders(ctx, token);
  let resp;
  try {
    resp = await ctx.fetch(url, { method, headers });
  } catch (err) {
    ctx.log.warn(`Plex request failed (${method} ${path}): ${err.message || err}`);
    throw new ctx.Error('Unavailable', ctx.t('err_connect'));
  }

  if (resp.status === 401) {
    const stored = await ctx.storage.get('session');
    if (stored) await ctx.storage.remove('session');
    throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
  }
  if (resp.status === 403) {
    throw new ctx.Error('Forbidden', '当前 Plex 账号无权访问此媒体库内容。');
  }
  if (resp.status === 404) {
    throw new ctx.Error('NotFound', ctx.t('err_not_found'));
  }
  if (resp.status === 429) {
    const retry = parseInt(resp.headers['retry-after'] || '10', 10);
    throw new ctx.Error('RateLimited', 'Plex 请求过于频繁，请稍后再试。', {
      retryAfterSec: Number.isFinite(retry) ? retry : 10,
    });
  }
  if (resp.status >= 500) {
    throw new ctx.Error('Unavailable', 'Plex 服务器暂时不可用，请稍后重试。');
  }
  if (resp.status < 200 || resp.status >= 300) {
    throw new ctx.Error('Internal', `Plex 返回了意外状态（${resp.status}）。`);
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

async function plexTvRequest(ctx, path, { method = 'GET', token = null, query = null } = {}) {
  let url = `${PLEX_TV}${path.startsWith('/') ? path : `/${path}`}`;
  if (query) {
    const qs = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) {
      if (v !== undefined && v !== null && v !== '') qs.set(k, String(v));
    }
    const qStr = qs.toString();
    if (qStr) url += (url.includes('?') ? '&' : '?') + qStr;
  }
  const headers = await buildPlexHeaders(ctx, token);
  let resp;
  try {
    resp = await ctx.fetch(url, { method, headers });
  } catch (err) {
    ctx.log.warn(`plex.tv request failed (${method} ${path}): ${err.message || err}`);
    throw new ctx.Error('Unavailable', '无法连接 plex.tv 认证服务，请检查网络。');
  }
  if (resp.status === 401 || resp.status === 403) {
    throw new ctx.Error('AuthFailed', ctx.t('err_auth_failed'));
  }
  if (resp.status === 404) {
    return { _notFound: true };
  }
  if (resp.status >= 500) {
    throw new ctx.Error('Unavailable', 'plex.tv 认证服务暂时不可用。');
  }
  if (resp.status < 200 || resp.status >= 300) {
    throw new ctx.Error('Internal', `plex.tv 返回了意外状态（${resp.status}）。`);
  }
  const text = resp.text();
  return text ? JSON.parse(text) : {};
}

function buildImage(base, tokenHeader, relPath, width) {
  if (!relPath) return undefined;
  const raw = String(relPath).trim();
  if (/^https?:\/\//i.test(raw)) {
    return isSameOrigin(raw, base) ? { url: raw, headers: tokenHeader } : { url: raw };
  }
  const url = `${base}/photo/:/transcode?width=${width}&height=${Math.round(width * 1.5)}&minSize=1&upscale=1&url=${encodeURIComponent(raw)}`;
  return { url, headers: tokenHeader };
}

function inferStereo(text) {
  const s = String(text || '');
  if (!s) return undefined;
  if (/(?:^|[\s._\-\[\(])(?:vr180|180x180|lr180|180_sbs|sbs180)(?:$|[\s._\-\]\)])/i.test(s)) return '180';
  if (/(?:^|[\s._\-\[\(])(?:vr360|360x180|360deg)(?:$|[\s._\-\]\)])/i.test(s)) return '360';
  if (/(?:^|[\s._\-\[\(])(?:h-?sbs|f-?sbs|full-?sbs|half-?sbs|3d[.\-_ ]?sbs|sbs)(?:$|[\s._\-\]\)])/i.test(s)) return 'sbs';
  if (/(?:^|[\s._\-\[\(])(?:h-?tab|f-?tab|h-?ou|f-?ou|half-?ou|full-?ou|top-?bottom|3d[.\-_ ]?(?:ou|tab))(?:$|[\s._\-\]\)])/i.test(s)) return 'ou';
  return undefined;
}

function mapKind(plexType) {
  switch (String(plexType || '').toLowerCase()) {
    case 'movie': return 'movie';
    case 'show': return 'series';
    case 'season': return 'season';
    case 'episode': return 'episode';
    case 'collection': return 'collection';
    default: return 'video';
  }
}

function normalizeCodec(raw) {
  const c = String(raw || '').trim().toLowerCase();
  if (!c) return '';
  if (c === 'avc' || c === 'avc1' || c === 'h264' || c === 'x264') return 'h264';
  if (c === 'hevc' || c === 'h265' || c === 'hvc1' || c === 'hev1') return 'hevc';
  if (c === 'av1' || c === 'av01') return 'av1';
  return c;
}

function canDeviceDirectPlay(media, ctx) {
  if (!media) return true;
  const maxWidth = Number(ctx.device?.maxWidth) || 3840;
  const maxHeight = Number(ctx.device?.maxHeight) || 2160;
  const w = Number(media.width) || 0;
  const h = Number(media.height) || 0;
  if ((w > 0 && w > maxWidth) || (h > 0 && h > maxHeight)) return false;

  const deviceCodecs = (Array.isArray(ctx.device?.codecs) && ctx.device.codecs.length > 0
    ? ctx.device.codecs
    : ['avc', 'hevc']
  ).map(normalizeCodec);
  const videoCodec = normalizeCodec(media.videoCodec);
  if (videoCodec && !deviceCodecs.includes(videoCodec)) return false;
  return true;
}

function mapSubtitleFormat(codec) {
  const c = String(codec || '').trim().toLowerCase();
  if (c === 'srt' || c === 'subrip') return 'srt';
  if (c === 'vtt' || c === 'webvtt') return 'vtt';
  if (c === 'ass' || c === 'ssa') return 'ass';
  return null;
}

function extractBadges(raw) {
  const badges = [];
  const media = Array.isArray(raw.Media) ? raw.Media[0] : null;
  if (media) {
    const res = String(media.videoResolution || '').toLowerCase();
    if (res === '4k' || Number(media.height) >= 2100) badges.push('4K');
    else if (res === '1080' || Number(media.height) >= 1000) badges.push('1080P');
    if (media.videoCodec) badges.push(String(media.videoCodec).toUpperCase());
    const audioCodec = String(media.audioCodec || '').toLowerCase();
    if (audioCodec === 'truehd') badges.push('TrueHD');
    else if (audioCodec === 'dca' || audioCodec === 'dts' || audioCodec.includes('dts')) badges.push('DTS');
  }
  const part = media?.Part?.[0];
  const videoStream = Array.isArray(part?.Stream) ? part.Stream.find((s) => s.streamType === 1) : null;
  if (videoStream?.DOVIPresent) badges.push('DV');
  else if (videoStream?.colorTrc && /smpte2084|arib-std-b67/i.test(String(videoStream.colorTrc))) badges.push('HDR');
  const stereo = inferStereo(part?.file || raw.title);
  if (stereo) badges.push(stereo.toUpperCase());
  return badges.length > 0 ? badges : undefined;
}

function mapMetadataItem(raw, base, tokenHeader, full = false) {
  const id = String(raw.ratingKey);
  const kind = mapKind(raw.type);
  const item = {
    id,
    kind,
    title: String(raw.title || id),
  };

  const subParts = [];
  if (kind === 'episode') {
    if (raw.grandparentTitle) subParts.push(String(raw.grandparentTitle));
    if (raw.parentIndex != null && raw.index != null) {
      subParts.push(`S${raw.parentIndex}E${raw.index}`);
    } else if (raw.index != null) {
      subParts.push(`第 ${raw.index} 集`);
    }
  } else {
    if (raw.year) subParts.push(String(raw.year));
    if (Array.isArray(raw.Genre) && raw.Genre.length > 0) {
      subParts.push(raw.Genre.slice(0, 2).map((g) => g.tag).filter(Boolean).join(' / '));
    }
  }
  if (subParts.length > 0) item.subtitle = subParts.join(' · ');

  const posterPath = kind === 'episode' ? (raw.grandparentThumb || raw.parentThumb || raw.thumb) : raw.thumb;
  const poster = buildImage(base, tokenHeader, posterPath, 600);
  const thumb = buildImage(base, tokenHeader, raw.thumb, 960);
  const backdrop = buildImage(base, tokenHeader, raw.art || raw.grandparentArt || raw.parentArt, 1440);
  if (poster) item.poster = poster;
  if (thumb) item.thumb = thumb;
  if (backdrop) item.backdrop = backdrop;

  if (typeof raw.year === 'number' && raw.year >= 1800 && raw.year <= 3000) item.year = raw.year;
  if (raw.summary) item.overview = String(raw.summary);
  const ratingVal = Number(raw.audienceRating ?? raw.rating);
  if (Number.isFinite(ratingVal) && ratingVal > 0 && ratingVal <= 10) {
    item.rating = Math.round(ratingVal * 10) / 10;
  }
  if (typeof raw.duration === 'number' && raw.duration > 0) {
    item.durationMs = Math.floor(raw.duration);
  }
  if (typeof raw.viewOffset === 'number' && raw.viewOffset > 0) {
    item.progressMs = Math.floor(raw.viewOffset);
  }
  if (typeof raw.viewCount === 'number' && raw.viewCount > 0) {
    item.played = true;
  } else if (kind === 'movie' || kind === 'episode') {
    item.played = false;
  }
  if (raw.parentRatingKey) item.parentId = String(raw.parentRatingKey);
  if (typeof raw.index === 'number' && raw.index >= 0) item.index = raw.index;
  if (typeof raw.leafCount === 'number' && raw.leafCount >= 0) item.childCount = raw.leafCount;
  else if (typeof raw.childCount === 'number' && raw.childCount >= 0) item.childCount = raw.childCount;

  const partFile = raw.Media?.[0]?.Part?.[0]?.file || '';
  const stereo = inferStereo(partFile || raw.title);
  if (stereo) item.stereo = stereo;

  const badges = extractBadges(raw);
  if (badges) item.badges = badges;

  if (full) {
    if (Array.isArray(raw.Genre) && raw.Genre.length > 0) {
      const genres = [];
      const tags = [];
      const sectionId = raw.librarySectionID != null ? String(raw.librarySectionID) : '';
      for (const g of raw.Genre) {
        if (!g || !g.tag) continue;
        const label = String(g.tag);
        genres.push(label);
        const genreId = g.id != null ? String(g.id) : '';
        tags.push({
          label,
          value: genreId || label,
          action: sectionId && genreId
            ? {
                kind: 'browse',
                categoryId: sectionId,
                title: label,
                filters: { genre: [genreId] },
              }
            : {
                kind: 'search',
                query: label,
                title: label,
              },
        });
      }
      if (genres.length > 0) item.genres = genres;
      if (tags.length > 0) item.tags = tags;
    }
    const people = [];
    for (const d of raw.Director || []) {
      if (d?.tag) {
        const name = String(d.tag);
        people.push({
          name,
          role: '导演',
          ...(d.thumb ? { image: buildImage(base, tokenHeader, d.thumb, 300) } : {}),
          action: { kind: 'search', query: name, title: name },
        });
      }
    }
    for (const r of (raw.Role || []).slice(0, 14)) {
      if (r?.tag) {
        const name = String(r.tag);
        people.push({
          name,
          ...(r.role ? { role: String(r.role) } : {}),
          ...(r.thumb ? { image: buildImage(base, tokenHeader, r.thumb, 300) } : {}),
          action: { kind: 'search', query: name, title: name },
        });
      }
    }
    if (people.length > 0) item.people = people;

    const extra = [];
    if (raw.studio) extra.push({ label: '出品', value: String(raw.studio) });
    const media = raw.Media?.[0];
    if (media?.container) extra.push({ label: '容器', value: String(media.container).toUpperCase() });
    if (media?.bitrate) extra.push({ label: '码率', value: `${(Number(media.bitrate) / 1000).toFixed(1)} Mbps` });
    if (extra.length > 0) item.extra = extra;
  }

  return item;
}

function extractChaptersAndMarkers(raw) {
  const out = [];
  if (Array.isArray(raw.Marker)) {
    for (const m of raw.Marker) {
      const startMs = Number(m?.startTimeOffset);
      const endMs = Number(m?.endTimeOffset);
      if (!Number.isFinite(startMs)) continue;
      const t = String(m.type || '').toLowerCase();
      const kind = t === 'intro' ? 'intro' : (t === 'credits' ? 'credits' : 'chapter');
      const title = kind === 'intro' ? '片头' : (kind === 'credits' ? '片尾' : String(m.type || '标记'));
      const entry = { title, startMs: Math.max(0, Math.floor(startMs)), kind };
      if (Number.isFinite(endMs) && endMs > startMs) entry.endMs = Math.floor(endMs);
      out.push(entry);
    }
  }
  if (Array.isArray(raw.Chapter)) {
    for (let i = 0; i < raw.Chapter.length; i++) {
      const c = raw.Chapter[i];
      const startMs = Number(c?.startTimeOffset);
      const endMs = Number(c?.endTimeOffset);
      if (!Number.isFinite(startMs)) continue;
      const title = String(c.tag || `章节 ${i + 1}`);
      const kind = /intro|opening|片头/i.test(title)
        ? 'intro'
        : (/outro|credits|ending|片尾/i.test(title) ? 'credits' : 'chapter');
      const entry = { title, startMs: Math.max(0, Math.floor(startMs)), kind };
      if (Number.isFinite(endMs) && endMs > startMs) entry.endMs = Math.floor(endMs);
      out.push(entry);
    }
  }
  out.sort((a, b) => a.startMs - b.startMs);
  return out;
}

function uniqueById(items) {
  const seen = new Set();
  const out = [];
  for (const it of items) {
    if (!it || !it.id || seen.has(it.id)) continue;
    seen.add(it.id);
    out.push(it);
  }
  return out;
}

const sectionFacetsCache = new Map();

function normalizePlexList(raw) {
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

async function fetchPlexSectionFacets(ctx, sectionId) {
  const base = getServerBase(ctx);
  const cacheKey = `${base}|${sectionId}`;
  if (sectionFacetsCache.has(cacheKey)) return sectionFacetsCache.get(cacheKey);
  const genres = [];
  const years = [];
  const [genreRes, yearRes] = await Promise.allSettled([
    pmsRequest(ctx, `/library/sections/${encodeURIComponent(sectionId)}/genre`),
    pmsRequest(ctx, `/library/sections/${encodeURIComponent(sectionId)}/year`),
  ]);
  if (genreRes.status === 'fulfilled') {
    const dirs = genreRes.value?.MediaContainer?.Directory || [];
    const seen = new Set();
    for (const d of dirs) {
      const val = String(d?.key || '').trim();
      const label = String(d?.title || val).trim();
      if (val && label && !seen.has(val)) {
        seen.add(val);
        genres.push({ value: val, label });
      }
    }
  }
  if (yearRes.status === 'fulfilled') {
    const dirs = yearRes.value?.MediaContainer?.Directory || [];
    const seen = new Set();
    for (const d of dirs) {
      const val = String(d?.key || d?.title || '').trim();
      if (/^\d{4}$/.test(val) && !seen.has(val)) {
        seen.add(val);
        years.push(Number(val));
      }
    }
    years.sort((a, b) => b - a);
  }
  const facets = { genres, years };
  if (sectionFacetsCache.size >= 24) {
    const oldest = sectionFacetsCache.keys().next().value;
    if (oldest !== undefined) sectionFacetsCache.delete(oldest);
  }
  sectionFacetsCache.set(cacheKey, facets);
  return facets;
}

export default {
  async loginStart(ctx) {
    const clientId = await getClientId(ctx);
    const pin = await plexTvRequest(ctx, '/api/v2/pins', {
      method: 'POST',
      query: { strong: 'true' },
    });
    if (!pin || !pin.id || !pin.code) {
      throw new ctx.Error('Unavailable', '无法向 plex.tv 申请授权 PIN 码。');
    }
    const authUrl =
      `https://app.plex.tv/auth#?clientID=${encodeURIComponent(clientId)}` +
      `&code=${encodeURIComponent(pin.code)}` +
      `&context%5Bdevice%5D%5Bproduct%5D=Dreama`;
    return {
      url: 'https://plex.tv/link',
      code: String(pin.code),
      qr: authUrl,
      expiresInSec: Number(pin.expiresIn) || 600,
      state: String(pin.id),
    };
  },

  async loginPoll(ctx, { state } = {}) {
    const pinId = String(state || '').trim();
    if (!pinId) throw new ctx.Error('AuthFailed', ctx.t('err_auth_failed'));
    const pin = await plexTvRequest(ctx, `/api/v2/pins/${encodeURIComponent(pinId)}`);
    if (pin._notFound) return { status: 'expired' };
    if (pin.authToken) {
      const token = String(pin.authToken);
      let user = { name: 'Plex 用户' };
      try {
        const u = await plexTvRequest(ctx, '/api/v2/user', { token });
        if (u && (u.username || u.title || u.email)) {
          user = { name: String(u.title || u.username || u.email) };
          if (u.thumb && /^https?:\/\//i.test(u.thumb)) {
            user.avatar = { url: String(u.thumb) };
          }
        }
      } catch {
        // Profile fetch is optional
      }
      await ctx.storage.set('session', { token, userName: user.name, savedAt: Date.now() });
      return { status: 'done', user };
    }
    if (pin.expiresAt && Date.parse(pin.expiresAt) < Date.now()) {
      return { status: 'expired' };
    }
    return { status: 'pending' };
  },

  async logout(ctx) {
    sectionFacetsCache.clear();
    await ctx.storage.remove('session');
  },

  async home(ctx) {
    const base = getServerBase(ctx);
    const token = await resolveToken(ctx);
    const tokenHeader = { 'X-Plex-Token': token };

    const [cwRes, sectionsRes] = await Promise.allSettled([
      pmsRequest(ctx, '/hubs/continueWatching', { query: { count: 12 } })
        .catch(() => pmsRequest(ctx, '/library/onDeck', { query: { 'X-Plex-Container-Start': 0, 'X-Plex-Container-Size': 12 } })),
      pmsRequest(ctx, '/library/sections'),
    ]);

    for (const r of [cwRes, sectionsRes]) {
      if (r.status === 'rejected' && r.reason?.code === 'NeedsAuth') throw r.reason;
    }
    if (cwRes.status === 'rejected' && sectionsRes.status === 'rejected') {
      throw cwRes.reason;
    }

    const shelves = [];
    if (cwRes.status === 'fulfilled') {
      const mc = cwRes.value?.MediaContainer || {};
      const rawCw = Array.isArray(mc.Metadata)
        ? mc.Metadata
        : (Array.isArray(mc.Hub?.[0]?.Metadata) ? mc.Hub[0].Metadata : []);
      if (rawCw.length > 0) {
        shelves.push({
          id: 'plex-continue',
          title: ctx.t('shelf_continue'),
          style: 'continue',
          items: uniqueById(rawCw.map((m) => mapMetadataItem(m, base, tokenHeader))),
        });
      }
    }

    if (sectionsRes.status === 'fulfilled') {
      const dirs = (sectionsRes.value?.MediaContainer?.Directory || [])
        .filter((d) => d.type === 'movie' || d.type === 'show')
        .slice(0, 4);

      const recentResults = await Promise.allSettled(
        dirs.map((dir) =>
          pmsRequest(ctx, `/library/sections/${encodeURIComponent(dir.key)}/recentlyAdded`, {
            query: { 'X-Plex-Container-Start': 0, 'X-Plex-Container-Size': 16 },
          }).then((data) => ({ dir, data })),
        ),
      );

      for (const r of recentResults) {
        if (r.status === 'rejected') {
          if (r.reason?.code === 'NeedsAuth') throw r.reason;
          ctx.log.warn(`Plex recent shelf failed: ${r.reason?.message || r.reason}`);
          continue;
        }
        const { dir, data } = r.value;
        const list = data?.MediaContainer?.Metadata || [];
        if (list.length > 0) {
          shelves.push({
            id: `plex-recent-${dir.key}`,
            title: ctx.t('shelf_recent', { name: dir.title }),
            style: 'poster',
            more: String(dir.key),
            items: uniqueById(list.map((m) => mapMetadataItem(m, base, tokenHeader))),
          });
        }
      }
    }

    return shelves;
  },

  async categories(ctx) {
    const data = await pmsRequest(ctx, '/library/sections');
    return (data?.MediaContainer?.Directory || [])
      .filter((d) => d.type === 'movie' || d.type === 'show')
      .map((d) => ({
        id: String(d.key),
        title: String(d.title || d.key),
        icon: d.type === 'movie' ? 'movie' : 'tv',
      }));
  },

  async browse(ctx, { categoryId = '', cursor = null, sort = null, filters = null, query = null } = {}) {
    const base = getServerBase(ctx);
    const token = await resolveToken(ctx);
    const tokenHeader = { 'X-Plex-Token': token };

    if (!categoryId) {
      const data = await pmsRequest(ctx, '/library/sections');
      const items = (data?.MediaContainer?.Directory || [])
        .filter((d) => d.type === 'movie' || d.type === 'show')
        .map((d) => ({
          id: String(d.key),
          kind: 'folder',
          title: String(d.title || d.key),
          subtitle: d.type === 'movie' ? '电影库' : '剧集库',
        }));
      return { items, next: null };
    }

    const start = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const sortMap = {
      added_desc: 'addedAt:desc',
      added_asc: 'addedAt:asc',
      title_asc: 'titleSort:asc',
      title_desc: 'titleSort:desc',
      year_desc: 'year:desc',
      year_asc: 'year:asc',
      rating_desc: 'audienceRating:desc',
      rating_asc: 'audienceRating:asc',
    };
    const reqQuery = {
      'X-Plex-Container-Start': start,
      'X-Plex-Container-Size': PAGE_LIMIT,
      sort: sortMap[sort] || 'addedAt:desc',
    };
    const searchTerm = String(query || '').trim();
    if (searchTerm) reqQuery.title = searchTerm;

    if (filters && typeof filters === 'object') {
      if (filters.status === 'unwatched') reqQuery.unwatched = '1';
      else if (filters.status === 'watched') reqQuery.unwatched = '0';
      if (filters.type === 'movie') reqQuery.type = '1';
      else if (filters.type === 'show') reqQuery.type = '2';

      const genres = normalizePlexList(filters.genre);
      if (genres.length > 0) reqQuery.genre = genres.join(',');

      const yearMatch = /^(\d{4})(?:-\d{2})?$/.exec(String(filters.year || '').trim());
      if (yearMatch) reqQuery.year = yearMatch[1];

      const spec = String(filters.spec || '').trim().toLowerCase();
      if (spec === '4k') reqQuery.resolution = '4k';
      else if (spec === '1080') reqQuery.resolution = '1080';
      else if (spec === 'hdr') reqQuery.hdr = '1';
    }

    const data = await pmsRequest(ctx, `/library/sections/${encodeURIComponent(categoryId)}/all`, { query: reqQuery });
    const mc = data?.MediaContainer || {};
    const list = Array.isArray(mc.Metadata) ? mc.Metadata : [];
    const total = Number(mc.totalSize ?? (start + list.length));
    const nextStart = start + list.length;
    return {
      items: uniqueById(list.map((m) => mapMetadataItem(m, base, tokenHeader))),
      next: list.length > 0 && nextStart < total ? String(nextStart) : null,
    };
  },

  async filters(ctx, { categoryId = '' } = {}) {
    const secId = String(categoryId || '').trim();
    let dynamicGenres = [];
    let dynamicYears = [];
    if (secId) {
      try {
        const facets = await fetchPlexSectionFacets(ctx, secId);
        dynamicGenres = facets.genres || [];
        dynamicYears = facets.years || [];
      } catch {
        // Fallback cleanly when offline or unauthenticated
      }
    }

    const filterGroups = [];
    if (dynamicGenres.length > 0) {
      filterGroups.push({
        key: 'genre',
        label: '流派',
        kind: 'multi',
        searchable: true,
        options: dynamicGenres,
      });
    }
    filterGroups.push(
      {
        key: 'status',
        label: '观看状态',
        kind: 'select',
        options: [
          { value: '', label: '全部状态' },
          { value: 'unwatched', label: '未观看' },
          { value: 'watched', label: '已观看' },
        ],
      },
      {
        key: 'year',
        label: '上映年份',
        kind: 'year_month',
        allowMonth: false,
        yearRange: {
          min: dynamicYears.length > 0 ? Math.min(1950, dynamicYears[dynamicYears.length - 1]) : 1950,
          max: dynamicYears.length > 0 ? Math.max(2026, dynamicYears[0]) : 2026,
        },
        options: dynamicYears.slice(0, 30).map((y) => ({ value: String(y), label: `${y} 年` })),
      },
      {
        key: 'spec',
        label: '画质规格',
        kind: 'select',
        options: [
          { value: '', label: '全部画质' },
          { value: '4k', label: '4K' },
          { value: '1080', label: '1080P' },
          { value: 'hdr', label: 'HDR' },
        ],
      },
      {
        key: 'type',
        label: '内容类型',
        kind: 'select',
        options: [
          { value: '', label: '全部类型' },
          { value: 'movie', label: '电影' },
          { value: 'show', label: '剧集' },
        ],
      },
    );

    return {
      sorts: [
        { value: 'added_desc', label: '最近添加' },
        { value: 'added_asc', label: '最早添加' },
        { value: 'title_asc', label: '片名 A-Z' },
        { value: 'title_desc', label: '片名 Z-A' },
        { value: 'year_desc', label: '最新上映' },
        { value: 'year_asc', label: '最早上映' },
        { value: 'rating_desc', label: '评分最高' },
        { value: 'rating_asc', label: '评分最低' },
      ],
      filters: filterGroups,
      defaultSort: 'added_desc',
      supportsBrowseQuery: Boolean(secId),
      supportsSearchWithFilters: false,
      supportsHideWatched: true,
    };
  },

  async detail(ctx, { itemId }) {
    const base = getServerBase(ctx);
    const token = await resolveToken(ctx);
    const tokenHeader = { 'X-Plex-Token': token };

    const data = await pmsRequest(ctx, `/library/metadata/${encodeURIComponent(itemId)}`, {
      query: { includeMarkers: 1, includeChapters: 1 },
    });
    const raw = data?.MediaContainer?.Metadata?.[0];
    if (!raw) throw new ctx.Error('NotFound', ctx.t('err_not_found'));
    const item = mapMetadataItem(raw, base, tokenHeader, true);

    if (raw.type === 'show') {
      const ch = await pmsRequest(ctx, `/library/metadata/${encodeURIComponent(itemId)}/children`);
      const seasons = (ch?.MediaContainer?.Metadata || [])
        .filter((s) => s.ratingKey)
        .map((s) => mapMetadataItem(s, base, tokenHeader));
      item.seasons = uniqueById(seasons);
    } else if (raw.type === 'season') {
      const ch = await pmsRequest(ctx, `/library/metadata/${encodeURIComponent(itemId)}/children`);
      const eps = uniqueById(
        (ch?.MediaContainer?.Metadata || [])
          .filter((e) => e.ratingKey)
          .map((e) => mapMetadataItem(e, base, tokenHeader)),
      );
      for (let i = 0; i + 1 < eps.length; i++) {
        lruSet(nextEpisodeCache, eps[i].id, eps[i + 1].id);
      }
      item.episodes = eps;
    }

    return item;
  },

  async playback(ctx, { itemId, quality = null, audio = null }) {
    const base = getServerBase(ctx);
    const token = await resolveToken(ctx);
    const tokenHeader = { 'X-Plex-Token': token };

    const data = await pmsRequest(ctx, `/library/metadata/${encodeURIComponent(itemId)}`, {
      query: { includeMarkers: 1, includeChapters: 1 },
    });
    const raw = data?.MediaContainer?.Metadata?.[0];
    if (!raw) throw new ctx.Error('NotFound', ctx.t('err_not_found'));

    const media = Array.isArray(raw.Media) ? raw.Media[0] : null;
    const part = Array.isArray(media?.Part) ? media.Part[0] : null;
    if (!media || !part || !part.key) {
      throw new ctx.Error('Unsupported', 'Plex 未返回可播放的媒体文件。');
    }

    const selectedQuality = quality && QUALITY_PROFILES[quality]
      ? quality
      : (QUALITY_PROFILES[ctx.config.quality] ? ctx.config.quality : 'direct');
    const profile = QUALITY_PROFILES[selectedQuality];
    const streams = Array.isArray(part.Stream) ? part.Stream : [];

    const audios = streams
      .filter((s) => Number(s.streamType) === 2)
      .map((s) => ({
        id: String(s.id),
        label: String(s.displayTitle || s.extendedDisplayTitle || s.language || `音轨 ${s.id}`),
        ...(s.languageCode ? { lang: String(s.languageCode) } : {}),
      }));

    const subtitles = [];
    for (const s of streams) {
      if (Number(s.streamType) !== 3) continue;
      const fmt = mapSubtitleFormat(s.codec || s.format);
      if (!fmt || !s.key) continue;
      const subUrl = /^https?:\/\//i.test(String(s.key)) ? String(s.key) : `${base}${s.key}`;
      const sub = {
        id: String(s.id),
        label: String(s.displayTitle || s.extendedDisplayTitle || s.language || `字幕 ${s.id}`),
        ...(s.languageCode ? { lang: String(s.languageCode) } : {}),
        url: subUrl,
        format: fmt,
        ...(s.selected || s.default ? { default: true } : {}),
      };
      if (isSameOrigin(subUrl, base)) {
        sub.headers = tokenHeader;
      }
      subtitles.push(sub);
    }

    const playSessionId = `plex-${Date.now()}-${++sessionSeq}`;
    const wantTranscode = selectedQuality !== 'direct' || !canDeviceDirectPlay(media, ctx);

    let url;
    let mime;
    if (!wantTranscode) {
      url = `${base}${part.key}`;
    } else {
      const clientId = await getClientId(ctx);
      const qs = new URLSearchParams({
        path: `/library/metadata/${itemId}`,
        mediaIndex: '0',
        partIndex: '0',
        protocol: 'hls',
        fastSeek: '1',
        directPlay: '0',
        directStream: '1',
        subtitleSize: '100',
        audioBoost: '100',
        session: playSessionId,
        'X-Plex-Client-Identifier': clientId,
        'X-Plex-Product': 'Dreama',
        'X-Plex-Platform': 'Android',
      });
      if (profile.bitrateKbps > 0) qs.set('maxVideoBitrate', String(profile.bitrateKbps));
      if (profile.resolution) qs.set('videoResolution', profile.resolution);
      if (audio) qs.set('audioStreamID', String(audio));
      url = `${base}/video/:/transcode/universal/start.m3u8?${qs.toString()}`;
      mime = 'application/x-mpegURL';
    }

    const qualities = Object.values(QUALITY_PROFILES).map((q) => ({
      id: q.id,
      label: q.label,
      selected: q.id === selectedQuality,
    }));

    const chapters = extractChaptersAndMarkers(raw);
    const result = {
      title: String(raw.title || itemId),
      url,
      headers: isSameOrigin(url, base) ? tokenHeader : {},
      qualities,
      session: playSessionId,
    };
    if (typeof raw.duration === 'number' && raw.duration > 0) {
      result.durationMs = Math.floor(raw.duration);
    }
    if (typeof raw.viewOffset === 'number' && raw.viewOffset > 0) {
      result.startMs = Math.floor(raw.viewOffset);
    }
    if (mime) result.mime = mime;
    if (subtitles.length > 0) result.subtitles = subtitles;
    if (audios.length > 0) result.audios = audios;
    if (chapters.length > 0) result.chapters = chapters;
    const stereo = inferStereo(part.file || raw.title);
    if (stereo) result.stereo = stereo;
    const nextId = nextEpisodeCache.get(String(itemId));
    if (nextId) result.next = nextId;

    return result;
  },

  async search(ctx, { query = '', cursor = null, kind = null } = {}) {
    const term = String(query ?? '').trim();
    if (!term) return { items: [], next: null };

    const base = getServerBase(ctx);
    const token = await resolveToken(ctx);
    const tokenHeader = { 'X-Plex-Token': token };

    const data = await pmsRequest(ctx, '/hubs/search', {
      query: { query: term, limit: 30, includeCollections: 1 },
    });
    const hubs = Array.isArray(data?.MediaContainer?.Hub) ? data.MediaContainer.Hub : [];
    const matched = [];
    for (const hub of hubs) {
      for (const raw of hub.Metadata || []) {
        if (!raw || !raw.ratingKey) continue;
        const mappedKind = mapKind(raw.type);
        if (!['movie', 'series', 'episode', 'collection', 'video'].includes(mappedKind)) continue;
        if (kind === 'movie' && mappedKind !== 'movie') continue;
        if (kind === 'series' && mappedKind !== 'series' && mappedKind !== 'episode') continue;
        if (kind === 'episode' && mappedKind !== 'episode') continue;
        if (kind === 'collection' && mappedKind !== 'collection') continue;
        matched.push(mapMetadataItem(raw, base, tokenHeader));
      }
    }
    const deduped = uniqueById(matched);
    const offset = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const page = deduped.slice(offset, offset + 20);
    const nextOffset = offset + page.length;
    return {
      items: page,
      next: page.length > 0 && nextOffset < deduped.length ? String(nextOffset) : null,
    };
  },

  async reportProgress(ctx, { itemId, positionMs = 0, durationMs = 0, event = 'progress', session = null }) {
    const state = event === 'pause'
      ? 'paused'
      : (event === 'stop' || event === 'finish' ? 'stopped' : 'playing');
    await pmsRequest(ctx, '/:/timeline', {
      method: 'GET',
      query: {
        ratingKey: String(itemId),
        key: `/library/metadata/${itemId}`,
        identifier: 'com.plexapp.plugins.library',
        state,
        time: Math.max(0, Math.floor(Number(positionMs) || 0)),
        duration: Math.max(0, Math.floor(Number(durationMs) || 0)),
        ...(session ? { playQueueItemID: String(session) } : {}),
      },
    });
  },

  async setPlayed(ctx, { itemId, played }) {
    await pmsRequest(ctx, played ? '/:/scrobble' : '/:/unscrobble', {
      method: 'GET',
      query: {
        identifier: 'com.plexapp.plugins.library',
        key: String(itemId),
      },
    });
  },
};
