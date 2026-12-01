// depth3d Stremio v3 Addon Ecosystem Bridge Plugin (v1.0)
// Consumes standard Stremio v3 HTTP Addons (/manifest.json, /catalog, /meta, /stream, /subtitles)
// and composes multi-addon bundles (e.g. Cinemeta + Debrid/MediaFusion stream addon + OpenSubtitles).
// Strictly filters streams to playable HTTP/HTTPS URLs and respects behaviorHints.proxyHeaders.

const MANIFEST_TTL_MS = 10 * 60 * 1000;
const MAX_CACHE = 64;

const manifestCache = new Map();
const nextEpisodeCache = new Map();

function lruSet(map, key, val) {
  const k = String(key);
  if (map.has(k)) map.delete(k);
  map.set(k, val);
  if (map.size > MAX_CACHE) map.delete(map.keys().next().value);
}

function normalizeAddonUrl(raw) {
  let s = String(raw || '').trim();
  if (!s) return '';
  if (/^stremio:\/\//i.test(s)) s = `https://${s.slice('stremio://'.length)}`;
  if (!/^https?:\/\//i.test(s)) return '';
  s = s.replace(/\/+$/, '');
  if (!s.toLowerCase().endsWith('/manifest.json')) {
    s = `${s}/manifest.json`;
  }
  return s;
}

function collectAddonUrls(ctx) {
  const candidates = [];
  const pushList = (raw) => {
    if (!raw) return;
    for (const part of String(raw).split(/[\r\n,]+/)) {
      const norm = normalizeAddonUrl(part);
      if (norm && !candidates.includes(norm)) candidates.push(norm);
    }
  };
  pushList(ctx.config.manifestUrl);
  pushList(ctx.config.streamAddonUrl);
  pushList(ctx.config.subtitleAddonUrl);
  pushList(ctx.config.extraAddonUrl);
  pushList(ctx.config.extraAddons);
  if (candidates.length === 0) {
    throw new ctx.Error('NeedsSetup', ctx.t('err_no_manifest'));
  }
  return candidates;
}

function addonBaseFromManifestUrl(manifestUrl) {
  return manifestUrl.replace(/\/manifest\.json$/i, '');
}

async function fetchJson(ctx, url) {
  let resp;
  try {
    resp = await ctx.fetch(url, {
      method: 'GET',
      headers: { Accept: 'application/json' },
    });
  } catch (err) {
    ctx.log.warn(`Stremio fetch failed (${url}): ${err.message || err}`);
    throw new ctx.Error('Unavailable', ctx.t('err_connect'));
  }
  if (resp.status === 404) {
    throw new ctx.Error('NotFound', ctx.t('err_not_found'));
  }
  if (resp.status === 429) {
    const retry = parseInt(resp.headers['retry-after'] || '10', 10);
    throw new ctx.Error('RateLimited', 'Stremio Addon 触发限流，请稍后再试。', {
      retryAfterSec: Number.isFinite(retry) ? retry : 10,
    });
  }
  if (resp.status >= 500) {
    throw new ctx.Error('Unavailable', 'Stremio Addon 服务暂时不可用。');
  }
  if (resp.status < 200 || resp.status >= 300) {
    throw new ctx.Error('Unavailable', `Stremio Addon 返回异常状态（HTTP ${resp.status}）。`);
  }
  const text = resp.text();
  if (!text) return {};
  try {
    return JSON.parse(text);
  } catch {
    throw new ctx.Error('Unavailable', 'Stremio Addon 返回了无效的 JSON。');
  }
}

async function loadAddons(ctx) {
  const urls = collectAddonUrls(ctx);
  const now = Date.now();
  const addons = [];
  const settled = await Promise.allSettled(
    urls.map(async (manifestUrl, index) => {
      const hit = manifestCache.get(manifestUrl);
      if (hit && now - hit.at < MANIFEST_TTL_MS) {
        return { index, manifestUrl, baseUrl: addonBaseFromManifestUrl(manifestUrl), manifest: hit.manifest };
      }
      const manifest = await fetchJson(ctx, manifestUrl);
      if (!manifest || typeof manifest !== 'object' || !manifest.id) {
        throw new ctx.Error('Unavailable', `无效的 Stremio manifest: ${manifestUrl}`);
      }
      lruSet(manifestCache, manifestUrl, { at: now, manifest });
      return { index, manifestUrl, baseUrl: addonBaseFromManifestUrl(manifestUrl), manifest };
    }),
  );

  let firstErr = null;
  for (const r of settled) {
    if (r.status === 'fulfilled') addons.push(r.value);
    else if (!firstErr) firstErr = r.reason;
  }
  if (addons.length === 0) {
    throw firstErr || new ctx.Error('Unavailable', ctx.t('err_connect'));
  }
  addons.sort((a, b) => a.index - b.index);
  return addons;
}

function addonSupportsResource(addon, resourceName, type, id) {
  const m = addon.manifest;
  const resources = Array.isArray(m.resources) ? m.resources : [];
  for (const res of resources) {
    if (typeof res === 'string') {
      if (res !== resourceName) continue;
      const types = Array.isArray(m.types) ? m.types : [];
      if (type && types.length > 0 && !types.includes(type)) continue;
      const prefixes = Array.isArray(m.idPrefixes) ? m.idPrefixes : [];
      if (id && prefixes.length > 0 && !prefixes.some((p) => String(id).startsWith(String(p)))) continue;
      return true;
    }
    if (res && typeof res === 'object' && res.name === resourceName) {
      const types = Array.isArray(res.types) ? res.types : (Array.isArray(m.types) ? m.types : []);
      if (type && types.length > 0 && !types.includes(type)) continue;
      const prefixes = Array.isArray(res.idPrefixes)
        ? res.idPrefixes
        : (Array.isArray(m.idPrefixes) ? m.idPrefixes : []);
      if (id && prefixes.length > 0 && !prefixes.some((p) => String(id).startsWith(String(p)))) continue;
      return true;
    }
  }
  return false;
}

function catalogExtraSpec(catalog, name) {
  if (!Array.isArray(catalog?.extra)) return null;
  return catalog.extra.find((e) => e && e.name === name) || null;
}

function isSearchOnlyCatalog(catalog) {
  const searchSpec = catalogExtraSpec(catalog, 'search');
  if (searchSpec && searchSpec.isRequired) return true;
  if (Array.isArray(catalog?.extraRequired) && catalog.extraRequired.includes('search')) return true;
  return false;
}

function catalogSupportsSearch(catalog) {
  if (catalogExtraSpec(catalog, 'search')) return true;
  if (Array.isArray(catalog?.extraSupported) && catalog.extraSupported.includes('search')) return true;
  return false;
}

function catalogSupportsSkip(catalog) {
  if (catalogExtraSpec(catalog, 'skip')) return true;
  if (Array.isArray(catalog?.extraSupported) && catalog.extraSupported.includes('skip')) return true;
  return false;
}

function catalogUrl(baseUrl, type, id, extraPairs) {
  const base = `${baseUrl}/catalog/${encodeURIComponent(type)}/${encodeURIComponent(id)}`;
  const parts = [];
  for (const [k, v] of extraPairs || []) {
    if (v !== undefined && v !== null && String(v) !== '') {
      parts.push(`${encodeURIComponent(k)}=${encodeURIComponent(String(v))}`);
    }
  }
  return parts.length > 0 ? `${base}/${parts.join('&')}.json` : `${base}.json`;
}

function mapKind(stremioType) {
  switch (String(stremioType || '').toLowerCase()) {
    case 'movie': return 'movie';
    case 'series': return 'series';
    case 'tv':
    case 'channel':
      return 'live';
    default: return 'video';
  }
}

function parseYear(raw) {
  const m = /\b((?:19|20)\d{2})\b/.exec(String(raw || ''));
  if (!m) return undefined;
  const y = Number(m[1]);
  return y >= 1800 && y <= 3000 ? y : undefined;
}

function parseRuntimeMs(raw) {
  if (typeof raw === 'number' && raw > 0) return Math.floor(raw * 60_000);
  const m = /(\d+)\s*min/i.exec(String(raw || ''));
  return m ? Number(m[1]) * 60_000 : undefined;
}

function inferStereo(text) {
  const s = String(text || '');
  if (/(?:^|[\s._\-\[\(])(?:vr180|180x180|lr180|sbs180)(?:$|[\s._\-\]\)])/i.test(s)) return '180';
  if (/(?:^|[\s._\-\[\(])(?:vr360|360x180)(?:$|[\s._\-\]\)])/i.test(s)) return '360';
  if (/(?:^|[\s._\-\[\(])(?:h-?sbs|f-?sbs|3d[.\-_ ]?sbs|sbs)(?:$|[\s._\-\]\)])/i.test(s)) return 'sbs';
  if (/(?:^|[\s._\-\[\(])(?:h-?tab|f-?tab|h-?ou|f-?ou|3d[.\-_ ]?(?:ou|tab))(?:$|[\s._\-\]\)])/i.test(s)) return 'ou';
  return undefined;
}

function validHttpUrl(u) {
  const s = String(u || '').trim();
  return /^https?:\/\//i.test(s) ? s : '';
}

function mapMetaPreview(meta, fallbackType) {
  const type = String(meta.type || fallbackType || 'movie');
  const metaId = String(meta.id || '');
  if (!metaId) return null;
  const item = {
    id: `m:${type}:${metaId}`,
    kind: mapKind(type),
    title: String(meta.name || metaId),
  };
  const year = parseYear(meta.releaseInfo || meta.year);
  if (year) item.year = year;
  const genres = Array.isArray(meta.genres) ? meta.genres.filter(Boolean).map(String) : [];
  const subParts = [];
  if (year) subParts.push(String(year));
  if (genres.length > 0) subParts.push(genres.slice(0, 2).join(' / '));
  if (subParts.length > 0) item.subtitle = subParts.join(' · ');

  const poster = validHttpUrl(meta.poster);
  const bg = validHttpUrl(meta.background);
  if (poster) item.poster = { url: poster };
  if (bg) item.backdrop = { url: bg };
  if (meta.description) item.overview = String(meta.description);
  const rating = parseFloat(String(meta.imdbRating || ''));
  if (Number.isFinite(rating) && rating > 0 && rating <= 10) {
    item.rating = Math.round(rating * 10) / 10;
  }
  const dur = parseRuntimeMs(meta.runtime);
  if (dur) item.durationMs = dur;
  return item;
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

function parseCategoryId(categoryId) {
  // cat:{addonIdx}:{type}:{catalogId}
  const m = /^cat:(\d+):([^:]+):(.+)$/.exec(String(categoryId || ''));
  if (!m) return null;
  return { addonIdx: Number(m[1]), type: m[2], catalogId: m[3] };
}

function parseItemId(itemId) {
  const s = String(itemId || '');
  if (s.startsWith('m:')) {
    const rest = s.slice(2);
    const sep = rest.indexOf(':');
    if (sep <= 0) return null;
    return { kind: 'meta', type: rest.slice(0, sep), metaId: rest.slice(sep + 1) };
  }
  if (s.startsWith('s:')) {
    const rest = s.slice(2);
    const sep1 = rest.indexOf(':');
    const lastSep = rest.lastIndexOf(':');
    if (sep1 <= 0 || lastSep <= sep1) return null;
    return {
      kind: 'season',
      type: rest.slice(0, sep1),
      metaId: rest.slice(sep1 + 1, lastSep),
      season: Number(rest.slice(lastSep + 1)),
    };
  }
  if (s.startsWith('e:')) {
    // e:{type}:{metaId}|{videoId}
    const rest = s.slice(2);
    const sep = rest.indexOf(':');
    const pipe = rest.indexOf('|', sep + 1);
    if (sep <= 0 || pipe <= sep) return null;
    return {
      kind: 'episode',
      type: rest.slice(0, sep),
      metaId: rest.slice(sep + 1, pipe),
      videoId: rest.slice(pipe + 1),
    };
  }
  return null;
}

function mapSubtitleFormat(url, langOrName) {
  const u = String(url || '').toLowerCase().split('?')[0];
  if (u.endsWith('.vtt')) return 'vtt';
  if (u.endsWith('.ass') || u.endsWith('.ssa')) return 'ass';
  if (u.endsWith('.srt')) return 'srt';
  const hint = String(langOrName || '').toLowerCase();
  if (hint.includes('vtt')) return 'vtt';
  if (hint.includes('ass') || hint.includes('ssa')) return 'ass';
  return 'srt';
}

function compactStreamLabel(addonName, stream, index) {
  const parts = [];
  if (stream.name) parts.push(String(stream.name).replace(/\s+/g, ' ').trim());
  const desc = String(stream.title || stream.description || '').split(/\r?\n/)[0].trim();
  if (desc && desc !== parts[0]) parts.push(desc);
  if (parts.length === 0) parts.push(`${addonName || 'Stream'} #${index + 1}`);
  return parts.join(' · ').slice(0, 80);
}

function buildEpisodeItems(type, metaId, videos, fallbackBackdrop) {
  const sorted = videos.slice().sort((a, b) => {
    const sa = Number(a.season ?? 1);
    const sb = Number(b.season ?? 1);
    if (sa !== sb) return sa - sb;
    return Number(a.episode ?? a.number ?? 0) - Number(b.episode ?? b.number ?? 0);
  });
  const items = sorted.map((v, idx) => {
    const epNum = Number(v.episode ?? v.number ?? (idx + 1));
    const seaNum = Number(v.season ?? 1);
    const vid = String(v.id || `${metaId}:${seaNum}:${epNum}`);
    const item = {
      id: `e:${type}:${metaId}|${vid}`,
      kind: 'episode',
      title: String(v.title || v.name || `第 ${epNum} 集`),
      subtitle: `S${seaNum}E${epNum}`,
      parentId: `s:${type}:${metaId}:${seaNum}`,
      index: epNum,
    };
    const thumb = validHttpUrl(v.thumbnail) || fallbackBackdrop;
    if (thumb) item.thumb = { url: thumb };
    if (v.overview) item.overview = String(v.overview);
    return item;
  });
  for (let i = 0; i + 1 < items.length; i++) {
    lruSet(nextEpisodeCache, items[i].id, items[i + 1].id);
  }
  return items;
}

async function fetchMetaFromAddons(ctx, addons, type, metaId) {
  const metaAddons = addons.filter((a) => addonSupportsResource(a, 'meta', type, metaId));
  const targets = metaAddons.length > 0 ? metaAddons : addons;
  for (const addon of targets) {
    try {
      const data = await fetchJson(
        ctx,
        `${addon.baseUrl}/meta/${encodeURIComponent(type)}/${encodeURIComponent(metaId)}.json`,
      );
      if (data && data.meta && data.meta.id) return data.meta;
    } catch {
      // Try next addon
    }
  }
  throw new ctx.Error('NotFound', ctx.t('err_not_found'));
}

export default {
  async home(ctx) {
    const addons = await loadAddons(ctx);
    const catalogJobs = [];
    for (const addon of addons) {
      for (const cat of addon.manifest.catalogs || []) {
        if (!cat || !cat.type || !cat.id || isSearchOnlyCatalog(cat)) continue;
        catalogJobs.push({ addon, cat });
        if (catalogJobs.length >= 4) break;
      }
      if (catalogJobs.length >= 4) break;
    }

    const settled = await Promise.allSettled(
      catalogJobs.map(async ({ addon, cat }) => {
        const url = catalogUrl(addon.baseUrl, cat.type, cat.id, []);
        const data = await fetchJson(ctx, url);
        const metas = Array.isArray(data.metas) ? data.metas : [];
        const items = uniqueById(metas.slice(0, 20).map((m) => mapMetaPreview(m, cat.type)).filter(Boolean));
        return {
          id: `stremio-${addon.index}-${cat.type}-${cat.id}`,
          title: String(cat.name || `${addon.manifest.name || addon.manifest.id} · ${cat.type}`),
          style: 'poster',
          more: `cat:${addon.index}:${cat.type}:${cat.id}`,
          items,
        };
      }),
    );

    const shelves = [];
    for (const r of settled) {
      if (r.status === 'fulfilled' && r.value.items.length > 0) {
        shelves.push(r.value);
      }
    }
    return shelves;
  },

  async categories(ctx) {
    const addons = await loadAddons(ctx);
    const out = [];
    for (const addon of addons) {
      for (const cat of addon.manifest.catalogs || []) {
        if (!cat || !cat.type || !cat.id || isSearchOnlyCatalog(cat)) continue;
        out.push({
          id: `cat:${addon.index}:${cat.type}:${cat.id}`,
          title: String(cat.name || `${cat.type} · ${cat.id}`),
          icon: cat.type === 'series' ? 'tv' : (cat.type === 'movie' ? 'movie' : 'folder'),
        });
      }
    }
    return out;
  },

  async filters(ctx, { categoryId = '' } = {}) {
    const genreOptions = [];
    try {
      const addons = await loadAddons(ctx);
      const parsed = parseCategoryId(categoryId);
      const seen = new Set();
      for (const addon of addons) {
        if (parsed && addon.index !== parsed.addonIdx) continue;
        for (const cat of addon.manifest.catalogs || []) {
          if (parsed && (cat.type !== parsed.type || cat.id !== parsed.catalogId)) continue;
          const genreSpec = catalogExtraSpec(cat, 'genre');
          const opts = Array.isArray(genreSpec?.options)
            ? genreSpec.options
            : (Array.isArray(cat.genres) ? cat.genres : []);
          for (const g of opts) {
            const val = String(g || '').trim();
            if (val && !seen.has(val)) {
              seen.add(val);
              genreOptions.push({ value: val, label: val });
            }
          }
        }
      }
    } catch {
      // Return static sorts if unconfigured
    }

    const filterGroups = [];
    if (genreOptions.length > 0) {
      filterGroups.push({
        key: 'genre',
        label: '题材类型',
        kind: 'select',
        searchable: genreOptions.length >= 16,
        options: [{ value: '', label: '全部题材' }, ...genreOptions],
      });
    }
    return {
      sorts: [
        { value: 'default', label: '默认排序' },
        { value: 'rating_desc', label: '评分最高（当前页）' },
        { value: 'year_desc', label: '最新上映（当前页）' },
        { value: 'title_asc', label: '按片名（当前页）' },
      ],
      filters: filterGroups,
      defaultSort: 'default',
      supportsBrowseQuery: Boolean(parseCategoryId(categoryId)),
      supportsSearchWithFilters: false,
      supportsHideWatched: true,
    };
  },

  async browse(ctx, { categoryId = '', cursor = null, sort = null, filters = null, query = null } = {}) {
    const addons = await loadAddons(ctx);
    if (!categoryId) {
      const items = [];
      for (const addon of addons) {
        for (const cat of addon.manifest.catalogs || []) {
          if (!cat || !cat.type || !cat.id || isSearchOnlyCatalog(cat)) continue;
          items.push({
            id: `cat:${addon.index}:${cat.type}:${cat.id}`,
            kind: 'folder',
            title: String(cat.name || `${cat.type} · ${cat.id}`),
            subtitle: String(addon.manifest.name || addon.manifest.id),
          });
        }
      }
      return { items, next: null };
    }

    const parsed = parseCategoryId(categoryId);
    if (!parsed) throw new ctx.Error('NotFound', ctx.t('err_not_found'));
    const addon = addons.find((a) => a.index === parsed.addonIdx);
    const cat = addon?.manifest?.catalogs?.find((c) => c.type === parsed.type && c.id === parsed.catalogId);
    if (!addon || !cat) throw new ctx.Error('NotFound', ctx.t('err_not_found'));

    const skip = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const genre = typeof filters?.genre === 'string' ? filters.genre.trim() : '';
    const term = String(query || '').trim();
    const extraPairs = [];
    let usedServerSearch = false;
    if (genre) extraPairs.push(['genre', genre]);
    if (term && !genre && catalogSupportsSearch(cat)) {
      extraPairs.push(['search', term]);
      usedServerSearch = true;
    }
    if (skip > 0 && catalogSupportsSkip(cat)) extraPairs.push(['skip', skip]);

    const data = await fetchJson(ctx, catalogUrl(addon.baseUrl, cat.type, cat.id, extraPairs));
    const metas = Array.isArray(data.metas) ? data.metas : [];
    let items = uniqueById(metas.map((m) => mapMetaPreview(m, cat.type)).filter(Boolean));

    if (term && !usedServerSearch) {
      const qLower = term.toLowerCase();
      items = items.filter((it) => (
        it.title.toLowerCase().includes(qLower) ||
        (it.overview || '').toLowerCase().includes(qLower) ||
        (it.subtitle || '').toLowerCase().includes(qLower)
      ));
    }

    if (sort === 'rating_desc') {
      items = items.slice().sort((a, b) => (b.rating || 0) - (a.rating || 0));
    } else if (sort === 'year_desc') {
      items = items.slice().sort((a, b) => (b.year || 0) - (a.year || 0));
    } else if (sort === 'title_asc') {
      items = items.slice().sort((a, b) => a.title.localeCompare(b.title));
    }

    const next = catalogSupportsSkip(cat) && metas.length >= 20 ? String(skip + metas.length) : null;
    return { items, next };
  },

  async search(ctx, { query = '', cursor = null, kind = null } = {}) {
    const term = String(query ?? '').trim();
    if (!term) return { items: [], next: null };

    const addons = await loadAddons(ctx);
    const wantType = kind === 'movie' ? 'movie' : (kind === 'series' ? 'series' : null);

    const targets = [];
    for (const addon of addons) {
      for (const cat of addon.manifest.catalogs || []) {
        if (!cat || !cat.type || !cat.id || !catalogSupportsSearch(cat)) continue;
        if (wantType && cat.type !== wantType) continue;
        targets.push({ addon, cat });
        if (targets.length >= 4) break;
      }
      if (targets.length >= 4) break;
    }

    const settled = await Promise.allSettled(
      targets.map(async ({ addon, cat }) => {
        const data = await fetchJson(ctx, catalogUrl(addon.baseUrl, cat.type, cat.id, [['search', term]]));
        const metas = Array.isArray(data.metas) ? data.metas : [];
        return metas.map((m) => mapMetaPreview(m, cat.type)).filter(Boolean);
      }),
    );

    const all = [];
    for (const r of settled) {
      if (r.status === 'fulfilled') all.push(...r.value);
    }
    const deduped = uniqueById(all);
    const offset = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const page = deduped.slice(offset, offset + 20);
    const nextOffset = offset + page.length;
    return {
      items: page,
      next: page.length > 0 && nextOffset < deduped.length ? String(nextOffset) : null,
    };
  },

  async detail(ctx, { itemId }) {
    const parsed = parseItemId(itemId);
    if (!parsed) throw new ctx.Error('NotFound', ctx.t('err_not_found'));
    const addons = await loadAddons(ctx);
    const meta = await fetchMetaFromAddons(ctx, addons, parsed.type, parsed.metaId);
    const fallbackBackdrop = validHttpUrl(meta.background) || validHttpUrl(meta.poster);

    if (parsed.kind === 'episode') {
      const videos = Array.isArray(meta.videos) ? meta.videos : [];
      const eps = buildEpisodeItems(parsed.type, parsed.metaId, videos, fallbackBackdrop);
      const found = eps.find((e) => e.id === itemId);
      if (!found) throw new ctx.Error('NotFound', ctx.t('err_not_found'));
      return found;
    }

    if (parsed.kind === 'season') {
      const videos = (Array.isArray(meta.videos) ? meta.videos : []).filter(
        (v) => Number(v.season ?? 1) === parsed.season,
      );
      const eps = buildEpisodeItems(parsed.type, parsed.metaId, videos, fallbackBackdrop);
      return {
        id: itemId,
        kind: 'season',
        title: parsed.season === 0 ? '特别篇' : `第 ${parsed.season} 季`,
        subtitle: `共 ${eps.length} 集`,
        ...(validHttpUrl(meta.poster) ? { poster: { url: validHttpUrl(meta.poster) } } : {}),
        parentId: `m:${parsed.type}:${parsed.metaId}`,
        index: parsed.season,
        childCount: eps.length,
        episodes: eps,
      };
    }

    const item = mapMetaPreview(meta, parsed.type);
    if (Array.isArray(meta.genres) && meta.genres.length > 0) {
      const cleanGenres = meta.genres.filter(Boolean).map(String);
      item.genres = cleanGenres;
      item.tags = cleanGenres.map((g) => ({
        label: g,
        value: g,
        action: { kind: 'search', query: g, title: g },
      }));
    }
    const people = [];
    for (const d of meta.director || []) {
      if (d) {
        const name = String(d);
        people.push({
          name,
          role: '导演',
          action: { kind: 'search', query: name, title: name },
        });
      }
    }
    for (const c of (meta.cast || []).slice(0, 12)) {
      if (c) {
        const name = String(c);
        people.push({
          name,
          role: '演员',
          action: { kind: 'search', query: name, title: name },
        });
      }
    }
    if (people.length > 0) item.people = people;

    const extra = [];
    if (meta.country) extra.push({ label: '地区', value: String(meta.country) });
    if (meta.runtime) extra.push({ label: '片长', value: String(meta.runtime) });
    if (meta.awards) extra.push({ label: '奖项', value: String(meta.awards) });
    if (extra.length > 0) item.extra = extra;

    if (Array.isArray(meta.videos) && meta.videos.length > 0) {
      const bySeason = new Map();
      for (const v of meta.videos) {
        const sNum = Number(v.season ?? 1);
        if (!bySeason.has(sNum)) bySeason.set(sNum, []);
        bySeason.get(sNum).push(v);
      }
      const seasonNums = [...bySeason.keys()].sort((a, b) => a - b);
      item.seasons = seasonNums.map((sNum) => {
        const eps = buildEpisodeItems(parsed.type, parsed.metaId, bySeason.get(sNum), fallbackBackdrop);
        return {
          id: `s:${parsed.type}:${parsed.metaId}:${sNum}`,
          kind: 'season',
          title: sNum === 0 ? '特别篇' : `第 ${sNum} 季`,
          subtitle: `共 ${eps.length} 集`,
          ...(item.poster ? { poster: item.poster } : {}),
          parentId: item.id,
          index: sNum,
          childCount: eps.length,
          episodes: eps,
        };
      });
      item.childCount = item.seasons.length;
    }

    return item;
  },

  async playback(ctx, { itemId, quality = null }) {
    const parsed = parseItemId(itemId);
    if (!parsed || parsed.kind === 'season') {
      throw new ctx.Error('NotFound', ctx.t('err_not_found'));
    }
    const addons = await loadAddons(ctx);
    const targetId = parsed.kind === 'episode' ? parsed.videoId : parsed.metaId;

    const streamAddons = addons.filter((a) => addonSupportsResource(a, 'stream', parsed.type, targetId));
    const subAddons = addons.filter((a) => addonSupportsResource(a, 'subtitles', parsed.type, targetId));

    const [streamResults, subResults] = await Promise.all([
      Promise.allSettled(
        streamAddons.map(async (addon) => {
          const data = await fetchJson(
            ctx,
            `${addon.baseUrl}/stream/${encodeURIComponent(parsed.type)}/${encodeURIComponent(targetId)}.json`,
          );
          const list = Array.isArray(data.streams) ? data.streams : [];
          return list.map((s) => ({ addon, stream: s }));
        }),
      ),
      Promise.allSettled(
        subAddons.map(async (addon) => {
          const data = await fetchJson(
            ctx,
            `${addon.baseUrl}/subtitles/${encodeURIComponent(parsed.type)}/${encodeURIComponent(targetId)}.json`,
          );
          return Array.isArray(data.subtitles) ? data.subtitles : [];
        }),
      ),
    ]);

    const httpCandidates = [];
    for (const r of streamResults) {
      if (r.status !== 'fulfilled') continue;
      for (const entry of r.value) {
        const streamUrl = validHttpUrl(entry.stream?.url);
        if (!streamUrl) continue; // Skip bare P2P infoHash torrents without HTTP/Debrid bridge
        httpCandidates.push({
          addonName: entry.addon.manifest.name || entry.addon.manifest.id,
          stream: entry.stream,
          url: streamUrl,
        });
      }
    }

    if (httpCandidates.length === 0) {
      throw new ctx.Error('Unsupported', ctx.t('err_no_http_stream'));
    }

    let selectedIdx = 0;
    if (quality && /^s(\d+)$/.test(String(quality))) {
      const idx = Number(String(quality).slice(1));
      if (idx >= 0 && idx < httpCandidates.length) selectedIdx = idx;
    }
    const chosen = httpCandidates[selectedIdx];
    const reqHeaders = {};
    const proxyHeaders = chosen.stream?.behaviorHints?.proxyHeaders?.request;
    if (proxyHeaders && typeof proxyHeaders === 'object') {
      for (const [k, v] of Object.entries(proxyHeaders)) {
        if (v !== undefined && v !== null) reqHeaders[String(k)] = String(v);
      }
    }

    const subtitles = [];
    const seenSubUrls = new Set();
    const pushSub = (s, idx) => {
      const u = validHttpUrl(s?.url);
      if (!u || seenSubUrls.has(u)) return;
      seenSubUrls.add(u);
      const lang = s.lang ? String(s.lang) : undefined;
      subtitles.push({
        id: String(s.id || `sub-${idx}`),
        label: String(s.label || s.lang || `字幕 ${idx + 1}`),
        ...(lang ? { lang } : {}),
        url: u,
        format: mapSubtitleFormat(u, s.label || s.lang),
        ...(subtitles.length === 0 ? { default: true } : {}),
      });
    };
    for (const s of chosen.stream.subtitles || []) pushSub(s, subtitles.length);
    for (const r of subResults) {
      if (r.status !== 'fulfilled') continue;
      for (const s of r.value) pushSub(s, subtitles.length);
    }

    const qualities = httpCandidates.map((c, idx) => ({
      id: `s${idx}`,
      label: compactStreamLabel(c.addonName, c.stream, idx),
      selected: idx === selectedIdx,
    }));

    const result = {
      url: chosen.url,
      headers: reqHeaders,
      qualities,
    };
    if (/\.m3u8(?:$|\?)/i.test(chosen.url)) {
      result.mime = 'application/x-mpegURL';
    }
    if (subtitles.length > 0) result.subtitles = subtitles.slice(0, 12);
    const stereoHint = inferStereo(
      `${chosen.stream.name || ''} ${chosen.stream.title || ''} ${chosen.stream.behaviorHints?.filename || ''}`,
    );
    if (stereoHint) result.stereo = stereoHint;
    const nextId = nextEpisodeCache.get(String(itemId));
    if (nextId) result.next = nextId;

    return result;
  },
};
