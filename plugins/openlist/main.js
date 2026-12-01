// depth3d OpenList / AList v3 Cloud-Drive Direct Bridge Plugin (v1.0)
// Connects to OpenList / AList v3 REST API (/api/auth/login, /api/fs/list, /api/fs/search, /api/fs/get)
// to stream 115 / Quark / Baidu / Aliyun / PikPak / WebDAV cloud drives directly from CDN raw_url
// with per-driver headers (Cookie, Referer, User-Agent) intact — eliminating WebDAV 302 403 failures.
//
// Anti-ban & Security invariants:
// - Strictly lazy single-page /api/fs/list calls; NEVER recursively spiders directories.
// - Never leaks OpenList's own Authorization JWT token to cross-origin cloud-drive CDN URLs.
// - Automatically matches sibling .ass/.srt/.vtt subtitles from cached directory listings.

const PAGE_SIZE = 50;
const MAX_DIR_CACHE = 48;
const MAX_RECENT = 16;

const VIDEO_EXTS = new Set([
  'mp4', 'mkv', 'mov', 'm4v', 'webm', 'ts', 'm2ts', 'avi', 'flv', 'wmv', 'rmvb', 'mpg', 'mpeg', 'iso', 'strm',
]);
const SUBTITLE_EXTS = {
  srt: 'srt',
  ass: 'ass',
  ssa: 'ass',
  vtt: 'vtt',
};

// Bounded LRU caches: parentDir -> SubtitleFile[], filePath -> nextFilePath
const dirSubtitlesCache = new Map();
const nextVideoCache = new Map();

function lruSet(map, key, val, max = MAX_DIR_CACHE) {
  const k = String(key);
  if (map.has(k)) map.delete(k);
  map.set(k, val);
  if (map.size > max) {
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

function getRootPath(ctx) {
  const raw = String(ctx.config.rootPath || '/').trim();
  if (!raw || raw === '/') return '/';
  const norm = raw.startsWith('/') ? raw : `/${raw}`;
  return norm.replace(/\/+$/, '') || '/';
}

function joinPath(dir, name) {
  const d = dir === '/' ? '' : String(dir).replace(/\/+$/, '');
  const n = String(name || '').replace(/^\/+/, '');
  return `${d}/${n}` || '/';
}

function parentDirOf(filePath) {
  const clean = String(filePath || '/').replace(/\/+$/, '');
  const idx = clean.lastIndexOf('/');
  if (idx <= 0) return '/';
  return clean.slice(0, idx);
}

function fileNameOf(filePath) {
  const clean = String(filePath || '').replace(/\/+$/, '');
  const idx = clean.lastIndexOf('/');
  return idx >= 0 ? clean.slice(idx + 1) : clean;
}

function fileExt(name) {
  const dot = String(name || '').lastIndexOf('.');
  if (dot <= 0) return '';
  return String(name).slice(dot + 1).toLowerCase();
}

function fileStem(name) {
  const dot = String(name || '').lastIndexOf('.');
  if (dot <= 0) return String(name || '');
  return String(name).slice(0, dot);
}

function encodePathSegments(p) {
  return String(p || '/')
    .split('/')
    .map((seg) => encodeURIComponent(seg))
    .join('/');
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

function formatBytes(bytes) {
  const n = Number(bytes) || 0;
  if (n <= 0) return '';
  if (n >= 1024 ** 3) return `${(n / (1024 ** 3)).toFixed(2)} GB`;
  if (n >= 1024 ** 2) return `${(n / (1024 ** 2)).toFixed(1)} MB`;
  if (n >= 1024) return `${(n / 1024).toFixed(0)} KB`;
  return `${n} B`;
}

function inferStereo(name) {
  const s = String(name || '');
  if (/(?:^|[\s._\-\[\(])(?:vr180|180x180|lr180|180_sbs|sbs180)(?:$|[\s._\-\]\)])/i.test(s)) return '180';
  if (/(?:^|[\s._\-\[\(])(?:vr360|360x180|360deg)(?:$|[\s._\-\]\)])/i.test(s)) return '360';
  if (/(?:^|[\s._\-\[\(])(?:h-?sbs|f-?sbs|full-?sbs|half-?sbs|3d[.\-_ ]?sbs|sbs)(?:$|[\s._\-\]\)])/i.test(s)) return 'sbs';
  if (/(?:^|[\s._\-\[\(])(?:h-?tab|f-?tab|h-?ou|f-?ou|half-?ou|full-?ou|top-?bottom|3d[.\-_ ]?(?:ou|tab))(?:$|[\s._\-\]\)])/i.test(s)) return 'ou';
  return undefined;
}

function inferBadges(name, provider = '') {
  const s = String(name || '');
  const badges = [];
  if (/(?:^|[\s._\-\[\(])(?:2160p|4k|uhd)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('4K');
  else if (/(?:^|[\s._\-\[\(])(?:1080p|fhd)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('1080P');
  else if (/(?:^|[\s._\-\[\(])720p(?:$|[\s._\-\]\)])/i.test(s)) badges.push('720P');

  if (/(?:^|[\s._\-\[\(])(?:dovi|dv|dolby[.\-_ ]?vision)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('DV');
  else if (/(?:^|[\s._\-\[\(])(?:hdr10\+?|hdr|hlg)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('HDR');

  if (/(?:^|[\s._\-\[\(])(?:hevc|h\.?265|x265)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('HEVC');
  else if (/(?:^|[\s._\-\[\(])av1(?:$|[\s._\-\]\)])/i.test(s)) badges.push('AV1');

  if (/(?:^|[\s._\-\[\(])(?:truehd|atmos)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('Atmos');
  else if (/(?:^|[\s._\-\[\(])(?:dts-?hd|dts)(?:$|[\s._\-\]\)])/i.test(s)) badges.push('DTS');

  if (/(?:^|[\s._\-\[\(])remux(?:$|[\s._\-\]\)])/i.test(s)) badges.push('REMUX');

  const stereo = inferStereo(s);
  if (stereo) badges.push(stereo.toUpperCase());

  if (fileExt(s) === 'strm') badges.push('STRM');
  if (provider) badges.push(String(provider));
  return badges.length > 0 ? badges.slice(0, 5) : undefined;
}

function inferYear(name) {
  const m = /(?:^|[\s._\-\[\(])((?:19|20)\d{2})(?:$|[\s._\-\]\)])/.exec(String(name || ''));
  if (!m) return undefined;
  const y = Number(m[1]);
  return y >= 1900 && y <= 2100 ? y : undefined;
}

function normalizeDriverHeaders(rawHeader) {
  if (!rawHeader || typeof rawHeader !== 'object') return {};
  const out = {};
  for (const [k, v] of Object.entries(rawHeader)) {
    if (v === undefined || v === null) continue;
    const val = Array.isArray(v) ? v.filter(Boolean).join('; ') : String(v);
    if (val) out[k] = val;
  }
  return out;
}

const SAFE_CROSS_ORIGIN_MEDIA_HEADERS = new Set([
  'referer',
  'user-agent',
  'origin',
  'accept',
  'accept-language',
]);

function filterMediaHeadersForOrigin(headers, targetUrl, sourceUrl) {
  const normalized = normalizeDriverHeaders(headers);
  if (isSameOrigin(targetUrl, sourceUrl)) return normalized;
  const safe = {};
  for (const [k, v] of Object.entries(normalized)) {
    if (SAFE_CROSS_ORIGIN_MEDIA_HEADERS.has(k.toLowerCase())) {
      safe[k] = v;
    }
  }
  return safe;
}

async function resolveAuthToken(ctx) {
  const session = await ctx.storage.get('session');
  if (session && session.token) return String(session.token);
  const cfgToken = String(ctx.config.token || '').trim();
  if (cfgToken) return cfgToken;
  return '';
}

async function apiPost(ctx, path, payload, { requireAuth = false, skipAuth = false, evictSessionOn401 = true } = {}) {
  const base = getServerBase(ctx);
  const url = `${base}${path.startsWith('/') ? path : `/${path}`}`;
  const headers = {
    Accept: 'application/json',
    'Content-Type': 'application/json; charset=utf-8',
  };
  if (!skipAuth) {
    const token = await resolveAuthToken(ctx);
    if (token) headers.Authorization = token;
    else if (requireAuth) throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
  }

  let resp;
  try {
    resp = await ctx.fetch(url, {
      method: 'POST',
      headers,
      body: payload,
    });
  } catch (err) {
    ctx.log.warn(`OpenList request failed (${path}): ${err.message || err}`);
    throw new ctx.Error('Unavailable', ctx.t('err_connect'));
  }

  if (resp.status === 401) {
    if (!skipAuth) {
      if (evictSessionOn401) await ctx.storage.remove('session');
      throw new ctx.Error('NeedsAuth', ctx.t('err_needs_auth'));
    }
    throw new ctx.Error('AuthFailed', ctx.t('err_auth_failed'));
  }
  if (resp.status === 403) {
    throw new ctx.Error('Forbidden', '当前 OpenList 账号没有访问此目录的权限。');
  }
  if (resp.status === 404) {
    throw new ctx.Error('NotFound', ctx.t('err_not_found'));
  }
  if (resp.status === 429) {
    throw new ctx.Error('RateLimited', '网盘接口触发限流，请稍后再试。', { retryAfterSec: 15 });
  }
  if (resp.status >= 500) {
    throw new ctx.Error('Unavailable', 'OpenList 服务器暂时不可用，请稍后重试。');
  }
  if (resp.status < 200 || resp.status >= 300) {
    throw new ctx.Error('Internal', `OpenList 返回意外状态（HTTP ${resp.status}）。`);
  }

  const text = resp.text();
  let json;
  try {
    json = text ? JSON.parse(text) : {};
  } catch {
    throw new ctx.Error('Unavailable', 'OpenList 返回了无效的 JSON 数据。');
  }

  const code = Number(json.code ?? 200);
  if (code === 401) {
    if (evictSessionOn401) await ctx.storage.remove('session');
    throw new ctx.Error(skipAuth ? 'AuthFailed' : 'NeedsAuth', json.message || ctx.t('err_needs_auth'));
  }
  if (code === 403) {
    throw new ctx.Error('Forbidden', json.message || '无权访问此网盘路径（请检查目录密码或权限）。');
  }
  if (code === 404) {
    throw new ctx.Error('NotFound', json.message || ctx.t('err_not_found'));
  }
  if (code === 429) {
    throw new ctx.Error('RateLimited', json.message || '网盘接口限流，请稍后再试。', { retryAfterSec: 15 });
  }
  if (code !== 200) {
    throw new ctx.Error('Unavailable', json.message || `OpenList 错误（code=${code}）。`);
  }
  return json.data || {};
}

function parseModifiedAtMs(raw) {
  if (typeof raw === 'number' && Number.isFinite(raw) && raw > 0) {
    return raw < 1e12 ? Math.floor(raw * 1000) : Math.floor(raw);
  }
  if (typeof raw === 'string' && raw.trim()) {
    const parsed = Date.parse(raw.trim());
    if (Number.isFinite(parsed) && parsed > 0) return parsed;
  }
  return null;
}

function mapFileEntry(entry, dirPath, base, token, provider = '') {
  const name = String(entry.name || '');
  const fullPath = joinPath(dirPath, name);
  const isDir = Boolean(entry.is_dir);
  const modifiedAtMs = parseModifiedAtMs(entry.modified);

  if (isDir) {
    const item = {
      id: `d:${fullPath}`,
      kind: 'folder',
      title: name || fullPath,
      subtitle: provider ? `${provider} · 目录` : '目录',
    };
    if (modifiedAtMs !== null) item.modifiedAtMs = modifiedAtMs;
    if (entry.thumb) {
      const thumbUrl = /^https?:\/\//i.test(entry.thumb) ? entry.thumb : `${base}${entry.thumb}`;
      item.thumb = isSameOrigin(thumbUrl, base) && token
        ? { url: thumbUrl, headers: { Authorization: token } }
        : { url: thumbUrl };
    }
    return item;
  }

  const ext = fileExt(name);
  const sizeNum = Number(entry.size);
  const sizeStr = formatBytes(sizeNum);
  const subParts = [];
  if (sizeStr) subParts.push(sizeStr);
  if (ext) subParts.push(ext.toUpperCase());
  if (provider) subParts.push(provider);

  const item = {
    id: `f:${fullPath}`,
    kind: 'video',
    title: fileStem(name) || name,
  };
  if (subParts.length > 0) item.subtitle = subParts.join(' · ');
  if (Number.isFinite(sizeNum) && sizeNum >= 0) item.sizeBytes = Math.floor(sizeNum);
  if (modifiedAtMs !== null) item.modifiedAtMs = modifiedAtMs;
  if (entry.thumb) {
    const thumbUrl = /^https?:\/\//i.test(entry.thumb) ? entry.thumb : `${base}${entry.thumb}`;
    const img = isSameOrigin(thumbUrl, base) && token
      ? { url: thumbUrl, headers: { Authorization: token } }
      : { url: thumbUrl };
    item.thumb = img;
    item.poster = img;
  }
  const year = inferYear(name);
  if (year) item.year = year;
  const stereo = inferStereo(name);
  if (stereo) item.stereo = stereo;
  const badges = inferBadges(name, provider);
  if (badges) item.badges = badges;
  return item;
}

function matchesOpenListSpec(item, spec) {
  if (!spec) return true;
  if (item.kind === 'folder') return false;
  const badges = Array.isArray(item.badges) ? item.badges.map((b) => String(b).toUpperCase()) : [];
  if (spec === '4k') return badges.includes('4K');
  if (spec === '1080p') return badges.includes('1080P');
  if (spec === 'hdr') return badges.includes('HDR') || badges.includes('杜比视界') || badges.includes('DV');
  if (spec === '3d') return Boolean(item.stereo && item.stereo !== '2d');
  return true;
}

function sortOpenListPage(items, sort) {
  if (!sort || sort === 'default') return items;
  const compareNullableNum = (aVal, bVal, desc) => {
    const aKnown = typeof aVal === 'number' && Number.isFinite(aVal) && aVal > 0;
    const bKnown = typeof bVal === 'number' && Number.isFinite(bVal) && bVal > 0;
    if (aKnown !== bKnown) return aKnown ? -1 : 1; // Unknowns always sink to bottom
    if (!aKnown) return 0;
    return desc ? bVal - aVal : aVal - bVal;
  };
  return items.slice().sort((a, b) => {
    const aDir = a.kind === 'folder';
    const bDir = b.kind === 'folder';
    if (aDir !== bDir) return aDir ? -1 : 1; // Folders always pinned first
    if (sort === 'name_asc') return a.title.localeCompare(b.title);
    if (sort === 'name_desc') return b.title.localeCompare(a.title);
    if (sort === 'modified_desc') {
      const cmp = compareNullableNum(a.modifiedAtMs, b.modifiedAtMs, true);
      return cmp !== 0 ? cmp : a.title.localeCompare(b.title);
    }
    if (sort === 'modified_asc') {
      const cmp = compareNullableNum(a.modifiedAtMs, b.modifiedAtMs, false);
      return cmp !== 0 ? cmp : a.title.localeCompare(b.title);
    }
    if (sort === 'size_desc') {
      const cmp = compareNullableNum(a.sizeBytes, b.sizeBytes, true);
      return cmp !== 0 ? cmp : a.title.localeCompare(b.title);
    }
    if (sort === 'size_asc') {
      const cmp = compareNullableNum(a.sizeBytes, b.sizeBytes, false);
      return cmp !== 0 ? cmp : a.title.localeCompare(b.title);
    }
    return 0;
  });
}

function cacheDirectoryContext(dirPath, content) {
  const subs = [];
  const videos = [];
  for (const entry of content) {
    if (!entry || entry.is_dir || !entry.name) continue;
    const ext = fileExt(entry.name);
    const fullPath = joinPath(dirPath, entry.name);
    if (SUBTITLE_EXTS[ext]) {
      subs.push({
        name: entry.name,
        stem: fileStem(entry.name).toLowerCase(),
        path: fullPath,
        format: SUBTITLE_EXTS[ext],
        sign: entry.sign || '',
      });
    } else if (VIDEO_EXTS.has(ext)) {
      videos.push(fullPath);
    }
  }
  lruSet(dirSubtitlesCache, dirPath, subs);
  videos.sort((a, b) => a.localeCompare(b));
  for (let i = 0; i + 1 < videos.length; i++) {
    lruSet(nextVideoCache, `f:${videos[i]}`, `f:${videos[i + 1]}`);
  }
}

function detectSubLang(name) {
  const lower = String(name || '').toLowerCase();
  if (/(?:\.|_|-|\b)(?:chs|zh-?cn|sc|gb|简|简体|双语)(?:\.|_|-|\b)/.test(lower)) return { lang: 'zh-CN', label: '简体中文' };
  if (/(?:\.|_|-|\b)(?:cht|zh-?tw|tc|big5|繁|繁体)(?:\.|_|-|\b)/.test(lower)) return { lang: 'zh-TW', label: '繁体中文' };
  if (/(?:\.|_|-|\b)(?:zh|chi|zho)(?:\.|_|-|\b)/.test(lower)) return { lang: 'zh', label: '中文' };
  if (/(?:\.|_|-|\b)(?:en|eng|english)(?:\.|_|-|\b)/.test(lower)) return { lang: 'en', label: 'English' };
  if (/(?:\.|_|-|\b)(?:ja|jpn|jp)(?:\.|_|-|\b)/.test(lower)) return { lang: 'ja', label: '日本語' };
  return { lang: null, label: null };
}

function findMatchingSubtitles(dirPath, videoName) {
  const cached = dirSubtitlesCache.get(dirPath);
  if (!Array.isArray(cached) || cached.length === 0) return [];
  const vStem = fileStem(videoName).toLowerCase();
  const exact = cached.filter((s) => s.stem === vStem || s.stem.startsWith(`${vStem}.`) || s.stem.startsWith(`${vStem}_`) || s.stem.startsWith(`${vStem}-`));
  if (exact.length > 0) return exact.slice(0, 6);
  // If the folder has only a couple of standalone subtitle files (common movie folder layout), attach them
  if (cached.length <= 3) return cached;
  return [];
}

function resolveRawUrl(base, data, filePath) {
  const raw = String(data.raw_url || '').trim();
  if (/^https?:\/\//i.test(raw)) return raw;
  if (raw.startsWith('/')) return `${base}${raw}`;
  const sign = data.sign ? `?sign=${encodeURIComponent(data.sign)}` : '';
  return `${base}/d${encodePathSegments(filePath)}${sign}`;
}

const PREVIEW_TEMPLATE_MAP = {
  QHD: { id: '4k', label: '4K', rank: 40 },
  '2160P': { id: '4k', label: '4K', rank: 40 },
  '4K': { id: '4k', label: '4K', rank: 40 },
  FHD: { id: '1080p', label: '1080P', rank: 30 },
  '1080P': { id: '1080p', label: '1080P', rank: 30 },
  HD: { id: '720p', label: '720P', rank: 20 },
  '720P': { id: '720p', label: '720P', rank: 20 },
  SD: { id: '480p', label: '480P', rank: 10 },
  '480P': { id: '480p', label: '480P', rank: 10 },
  LD: { id: '360p', label: '360P', rank: 5 },
  '360P': { id: '360p', label: '360P', rank: 5 },
};

function parseVideoPreviewQualities(previewData) {
  const tasks = previewData?.video_preview_play_info?.live_transcoding_task_list;
  if (!Array.isArray(tasks) || tasks.length === 0) return [];
  const seen = new Set();
  const out = [];
  for (const task of tasks) {
    if (!task || typeof task !== 'object') continue;
    const status = String(task.status || '').trim().toLowerCase();
    if (status && status !== 'finished') continue;
    const url = String(task.url || '').trim();
    if (!/^https?:\/\//i.test(url)) continue;
    const rawTpl = String(task.template_id || task.template_name || '').trim().toUpperCase();
    const mapped = PREVIEW_TEMPLATE_MAP[rawTpl] || (rawTpl
      ? { id: rawTpl.toLowerCase(), label: rawTpl, rank: 1 }
      : null);
    if (!mapped || seen.has(mapped.id)) continue;
    seen.add(mapped.id);
    out.push({
      id: mapped.id,
      label: mapped.label,
      rank: mapped.rank,
      url,
      headers: normalizeDriverHeaders(task.header),
    });
  }
  out.sort((a, b) => b.rank - a.rank);
  return out;
}

export default {
  async login(ctx) {
    getServerBase(ctx);
    const username = String(ctx.config.username || '').trim();
    const password = String(ctx.config.password || '');
    const cfgToken = String(ctx.config.token || '').trim();

    if (username) {
      const data = await apiPost(
        ctx,
        '/api/auth/login',
        { username, password },
        { skipAuth: true },
      );
      if (!data || !data.token) {
        throw new ctx.Error('AuthFailed', ctx.t('err_auth_failed'));
      }
      await ctx.storage.set('session', { token: String(data.token), userName: username, savedAt: Date.now() });
      return { ok: true, user: { name: username } };
    }

    if (cfgToken) {
      await ctx.storage.set('session', { token: cfgToken, userName: 'Token 用户', savedAt: Date.now() });
      // Verify token against root listing
      await apiPost(ctx, '/api/fs/list', {
        path: getRootPath(ctx),
        password: String(ctx.config.folderPassword || ''),
        page: 1,
        per_page: 1,
        refresh: false,
      });
      return { ok: true, user: { name: 'OpenList Token' } };
    }

    // Guest access verification
    await apiPost(ctx, '/api/fs/list', {
      path: getRootPath(ctx),
      password: String(ctx.config.folderPassword || ''),
      page: 1,
      per_page: 1,
      refresh: false,
    });
    return { ok: true, user: { name: '游客' } };
  },

  async logout(ctx) {
    await ctx.storage.remove('session');
  },

  async home(ctx) {
    const base = getServerBase(ctx);
    const token = await resolveAuthToken(ctx);
    const rootPath = getRootPath(ctx);
    const shelves = [];

    const recent = (await ctx.storage.get('recent')) || [];
    if (Array.isArray(recent) && recent.length > 0) {
      shelves.push({
        id: 'ol-recent',
        title: ctx.t('shelf_recent'),
        style: 'continue',
        items: recent.slice(0, 12),
      });
    }

    // Single lazy non-recursive root listing (never crawls sub-folders!)
    const data = await apiPost(ctx, '/api/fs/list', {
      path: rootPath,
      password: String(ctx.config.folderPassword || ''),
      page: 1,
      per_page: PAGE_SIZE,
      refresh: false,
    });
    const content = Array.isArray(data.content) ? data.content : [];
    const provider = String(data.provider || '');
    cacheDirectoryContext(rootPath, content);

    const folders = [];
    const videos = [];
    for (const entry of content) {
      if (!entry || !entry.name) continue;
      if (entry.is_dir) {
        folders.push(mapFileEntry(entry, rootPath, base, token, provider));
      } else if (VIDEO_EXTS.has(fileExt(entry.name))) {
        videos.push(mapFileEntry(entry, rootPath, base, token, provider));
      }
    }

    if (folders.length > 0) {
      shelves.push({
        id: 'ol-roots',
        title: ctx.t('shelf_roots'),
        style: 'category',
        items: folders,
      });
    }
    if (videos.length > 0) {
      shelves.push({
        id: 'ol-root-videos',
        title: ctx.t('shelf_videos'),
        style: 'thumb',
        more: `d:${rootPath}`,
        items: videos.slice(0, 20),
      });
    }

    return shelves;
  },

  async categories(ctx) {
    const rootPath = getRootPath(ctx);
    const data = await apiPost(ctx, '/api/fs/list', {
      path: rootPath,
      password: String(ctx.config.folderPassword || ''),
      page: 1,
      per_page: PAGE_SIZE,
      refresh: false,
    });
    const content = Array.isArray(data.content) ? data.content : [];
    const dirs = content
      .filter((e) => e && e.is_dir && e.name)
      .map((e) => ({
        id: `d:${joinPath(rootPath, e.name)}`,
        title: String(e.name),
        icon: 'folder',
      }));
    if (dirs.length === 0) {
      return [{ id: `d:${rootPath}`, title: rootPath === '/' ? '全部文件' : fileNameOf(rootPath), icon: 'folder' }];
    }
    return dirs;
  },

  filters() {
    return {
      sorts: [
        { value: 'default', label: '默认顺序' },
        { value: 'name_asc', label: '名称 A-Z（当前页）' },
        { value: 'name_desc', label: '名称 Z-A（当前页）' },
        { value: 'modified_desc', label: '最近修改（当前页）' },
        { value: 'modified_asc', label: '最早修改（当前页）' },
        { value: 'size_desc', label: '文件最大（当前页）' },
        { value: 'size_asc', label: '文件最小（当前页）' },
      ],
      filters: [
        {
          key: 'spec',
          label: '视频规格',
          kind: 'select',
          options: [
            { value: '', label: '全部规格' },
            { value: '4k', label: '4K' },
            { value: '1080p', label: '1080P' },
            { value: 'hdr', label: 'HDR / 杜比视界' },
            { value: '3d', label: '3D 立体' },
          ],
        },
        {
          key: 'entryType',
          label: '条目类型',
          kind: 'select',
          options: [
            { value: '', label: '全部' },
            { value: 'folder', label: '仅目录' },
            { value: 'video', label: '仅视频' },
          ],
        },
      ],
      defaultSort: 'default',
      supportsBrowseQuery: true,
      supportsSearchWithFilters: false,
      supportsHideWatched: true,
    };
  },

  async browse(ctx, { categoryId = '', cursor = null, sort = null, filters = null, query = null } = {}) {
    const base = getServerBase(ctx);
    const token = await resolveAuthToken(ctx);
    const rawCat = String(categoryId || '').trim();
    const dirPath = rawCat ? (rawCat.startsWith('d:') ? rawCat.slice(2) : rawCat) : getRootPath(ctx);
    const page = cursor ? Math.max(1, parseInt(String(cursor), 10) || 1) : 1;

    // Anti-ban invariant: single non-recursive /api/fs/list for this page only.
    const data = await apiPost(ctx, '/api/fs/list', {
      path: dirPath,
      password: String(ctx.config.folderPassword || ''),
      page,
      per_page: PAGE_SIZE,
      refresh: false,
    });
    const content = Array.isArray(data.content) ? data.content : [];
    const provider = String(data.provider || '');
    cacheDirectoryContext(dirPath, content);

    let items = [];
    for (const entry of content) {
      if (!entry || !entry.name) continue;
      if (entry.is_dir || VIDEO_EXTS.has(fileExt(entry.name))) {
        items.push(mapFileEntry(entry, dirPath, base, token, provider));
      }
    }

    const q = String(query || '').trim().toLowerCase();
    if (q) {
      items = items.filter((it) => {
        const rawPath = String(it.id || '').slice(2).toLowerCase();
        return it.title.toLowerCase().includes(q) || rawPath.includes(q);
      });
    }
    if (filters && typeof filters === 'object') {
      const entryType = String(filters.entryType || '').trim();
      if (entryType === 'folder') items = items.filter((it) => it.kind === 'folder');
      else if (entryType === 'video') items = items.filter((it) => it.kind !== 'folder');

      const spec = String(filters.spec || '').trim().toLowerCase();
      if (spec) items = items.filter((it) => matchesOpenListSpec(it, spec));
    }
    items = sortOpenListPage(items, String(sort || '').trim());

    const total = Number(data.total ?? content.length);
    const loadedSoFar = (page - 1) * PAGE_SIZE + content.length;
    return {
      items,
      next: content.length > 0 && loadedSoFar < total ? String(page + 1) : null,
    };
  },

  async detail(ctx, { itemId }) {
    const base = getServerBase(ctx);
    const token = await resolveAuthToken(ctx);
    const rawId = String(itemId || '');
    const filePath = rawId.startsWith('f:') || rawId.startsWith('d:') ? rawId.slice(2) : rawId;

    const data = await apiPost(ctx, '/api/fs/get', {
      path: filePath,
      password: String(ctx.config.folderPassword || ''),
    });
    const parent = parentDirOf(filePath);
    const item = mapFileEntry(
      {
        name: data.name || fileNameOf(filePath),
        is_dir: Boolean(data.is_dir),
        size: data.size,
        modified: data.modified,
        thumb: data.thumb,
      },
      parent,
      base,
      token,
      String(data.provider || ''),
    );

    const extra = [];
    if (data.provider) extra.push({ label: '网盘驱动', value: String(data.provider) });
    if (data.size) extra.push({ label: '文件大小', value: formatBytes(data.size) });
    if (data.modified) extra.push({ label: '修改时间', value: String(data.modified).slice(0, 10) });
    extra.push({ label: '路径', value: filePath });
    item.extra = extra;
    return item;
  },

  async playback(ctx, { itemId, quality = null }) {
    const base = getServerBase(ctx);
    const token = await resolveAuthToken(ctx);
    const rawId = String(itemId || '');
    const filePath = rawId.startsWith('f:') ? rawId.slice(2) : rawId;
    const name = fileNameOf(filePath);
    const dirPath = parentDirOf(filePath);
    const isStrm = fileExt(name) === 'strm';

    const data = await apiPost(ctx, '/api/fs/get', {
      path: filePath,
      password: String(ctx.config.folderPassword || ''),
    });
    if (data.is_dir) {
      throw new ctx.Error('Unsupported', '目录不可直接播放，请进入目录选择视频文件。');
    }

    let playUrl = resolveRawUrl(base, data, filePath);
    // Attach ONLY the storage driver's required headers (Cookie, Referer, User-Agent) for 115/Quark/Baidu!
    // NEVER leak OpenList's own Authorization JWT to cross-origin cloud-drive CDNs.
    let streamHeaders = normalizeDriverHeaders(data.header);
    if (isSameOrigin(playUrl, base) && token && !streamHeaders.Authorization) {
      streamHeaders.Authorization = token;
    }

    // Handle .strm shortcut files pointing to an external HTTP(S) direct URL
    if (isStrm && isSameOrigin(playUrl, base)) {
      try {
        const strmResp = await ctx.fetch(playUrl, { method: 'GET', headers: streamHeaders });
        if (strmResp.ok) {
          const line = strmResp.text()
            .split(/\r?\n/)
            .map((l) => l.trim())
            .find((l) => /^https?:\/\//i.test(l));
          if (line) {
            playUrl = line;
            streamHeaders = isSameOrigin(playUrl, base) && token ? { Authorization: token } : {};
          }
        }
      } catch (err) {
        ctx.log.warn(`OpenList .strm resolve failed: ${err.message || err}`);
      }
    }

    // Best-effort cloud-drive transcoding qualities via /api/fs/other (video_preview).
    // Unsupported drivers or errors silently fall back to the raw direct stream without blocking.
    let qualities = null;
    let streamMime = null;
    const rawPlayUrl = playUrl;
    if (!isStrm) {
      try {
        const previewData = await apiPost(ctx, '/api/fs/other', {
          path: filePath,
          password: String(ctx.config.folderPassword || ''),
          method: 'video_preview',
        }, { evictSessionOn401: false });
        const transcodes = parseVideoPreviewQualities(previewData);
        if (transcodes.length > 0) {
          const reqQ = String(quality || '').trim().toLowerCase();
          const chosenTranscode = reqQ && reqQ !== 'raw'
            ? transcodes.find((t) => t.id === reqQ)
            : null;
          const activeId = chosenTranscode ? chosenTranscode.id : 'raw';
          qualities = [
            { id: 'raw', label: '原画直连', selected: activeId === 'raw' },
            ...transcodes.map((t) => ({ id: t.id, label: t.label, selected: activeId === t.id })),
          ];
          if (chosenTranscode) {
            playUrl = chosenTranscode.url;
            streamHeaders = Object.keys(chosenTranscode.headers).length > 0
              ? chosenTranscode.headers
              : filterMediaHeadersForOrigin(data.header, chosenTranscode.url, rawPlayUrl);
            if (isSameOrigin(playUrl, base) && token && !streamHeaders.Authorization) {
              streamHeaders.Authorization = token;
            }
            if (/\.m3u8(?:[?#]|$)/i.test(playUrl)) {
              streamMime = 'application/x-mpegURL';
            }
          }
        }
      } catch {
        // Cloud drive does not support video_preview transcoding: keep raw stream cleanly.
      }
    }

    // Resolve matched sibling subtitles from cached directory listing (never crawls!)
    const matchedSubs = findMatchingSubtitles(dirPath, name);
    const subtitles = [];
    for (let i = 0; i < Math.min(matchedSubs.length, 4); i++) {
      const s = matchedSubs[i];
      let subUrl;
      let subHeaders = {};
      try {
        const sData = await apiPost(ctx, '/api/fs/get', {
          path: s.path,
          password: String(ctx.config.folderPassword || ''),
        });
        subUrl = resolveRawUrl(base, sData, s.path);
        subHeaders = normalizeDriverHeaders(sData.header);
        if (isSameOrigin(subUrl, base) && token && !subHeaders.Authorization) {
          subHeaders.Authorization = token;
        }
      } catch {
        const sign = s.sign ? `?sign=${encodeURIComponent(s.sign)}` : '';
        subUrl = `${base}/d${encodePathSegments(s.path)}${sign}`;
        if (token) subHeaders = { Authorization: token };
      }
      const langInfo = detectSubLang(s.name);
      const entry = {
        id: `sub-${i}`,
        label: langInfo.label ? `${langInfo.label} (${s.format.toUpperCase()})` : s.name,
        url: subUrl,
        format: s.format,
        ...(langInfo.lang ? { lang: langInfo.lang } : {}),
        ...(i === 0 ? { default: true } : {}),
      };
      if (Object.keys(subHeaders).length > 0) entry.headers = subHeaders;
      subtitles.push(entry);
    }

    const result = {
      title: fileStem(data.name || name) || name,
      url: playUrl,
      headers: streamHeaders,
    };
    if (streamMime) result.mime = streamMime;
    if (qualities) result.qualities = qualities;
    if (subtitles.length > 0) result.subtitles = subtitles;
    const stereo = inferStereo(data.name || name);
    if (stereo) result.stereo = stereo;
    const nextId = nextVideoCache.get(`f:${filePath}`);
    if (nextId) result.next = nextId;
    return result;
  },

  async search(ctx, { query = '', cursor = null } = {}) {
    const term = String(query ?? '').trim();
    if (!term) return { items: [], next: null };

    const base = getServerBase(ctx);
    const token = await resolveAuthToken(ctx);
    const page = cursor ? Math.max(1, parseInt(String(cursor), 10) || 1) : 1;

    const data = await apiPost(ctx, '/api/fs/search', {
      parent: getRootPath(ctx),
      keywords: term,
      scope: 1, // video files
      page,
      per_page: 30,
      password: String(ctx.config.folderPassword || ''),
    });
    const list = Array.isArray(data.content) ? data.content : [];
    const items = [];
    for (const entry of list) {
      if (!entry || !entry.name || entry.is_dir) continue;
      if (!VIDEO_EXTS.has(fileExt(entry.name))) continue;
      const parent = entry.parent || '/';
      items.push(mapFileEntry(entry, parent, base, token));
    }
    const total = Number(data.total ?? list.length);
    const loaded = (page - 1) * 30 + list.length;
    return {
      items,
      next: list.length > 0 && loaded < total ? String(page + 1) : null,
    };
  },

  async reportProgress(ctx, { itemId, positionMs = 0, durationMs = 0 }) {
    const rawId = String(itemId || '');
    if (!rawId) return;
    const filePath = rawId.startsWith('f:') ? rawId.slice(2) : rawId;
    const name = fileNameOf(filePath);
    const recent = (await ctx.storage.get('recent')) || [];
    const filtered = (Array.isArray(recent) ? recent : []).filter((it) => it && it.id !== rawId);
    const entry = {
      id: rawId,
      kind: 'video',
      title: fileStem(name) || name,
      subtitle: parentDirOf(filePath),
      progressMs: Math.max(0, Math.floor(Number(positionMs) || 0)),
    };
    if (Number(durationMs) > 0) entry.durationMs = Math.floor(Number(durationMs));
    const stereo = inferStereo(name);
    if (stereo) entry.stereo = stereo;
    filtered.unshift(entry);
    await ctx.storage.set('recent', filtered.slice(0, MAX_RECENT));
  },
};
