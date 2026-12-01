// depth3d IPTV M3U / M3U8 / .strm Live & VOD Channels Plugin (v1.0)
// Parses remote or pasted M3U/M3U8/.strm playlists (#EXTINF, tvg-id, tvg-name, tvg-logo,
// group-title, #EXTGRP, #EXTVLCOPT, #KODIPROP, pipe headers), builds grouped category shelves,
// merges duplicate channel names into multi-line failover `qualities`, and passes through
// per-channel and global HTTP headers cleanly.

const CACHE_TTL_MS = 5 * 60 * 1000;
const PAGE_SIZE = 40;
const MAX_CHANNELS = 10_000;

let cachedPlaylist = null;

function validHttpUrl(u) {
  const s = String(u || '').trim();
  return /^https?:\/\//i.test(s) ? s : '';
}

function parseExtInfAttrs(attrChunk) {
  const attrs = {};
  const re = /([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s,]+))/g;
  let m;
  while ((m = re.exec(attrChunk)) !== null) {
    const key = m[1].toLowerCase();
    const val = m[2] ?? m[3] ?? m[4] ?? '';
    attrs[key] = val.trim();
  }
  return attrs;
}

function parsePipeUrl(rawLine) {
  const s = String(rawLine || '').trim();
  const pipeIdx = s.indexOf('|');
  if (pipeIdx < 0) return { url: s, headers: {} };
  const url = s.slice(0, pipeIdx).trim();
  const headerSpec = s.slice(pipeIdx + 1).trim();
  return { url, headers: parseStreamHeaderSpec(headerSpec) };
}

function normalizeHeaderName(name) {
  const lower = String(name || '').trim().toLowerCase();
  if (!lower) return '';
  if (lower === 'user-agent' || lower === 'http-user-agent') return 'User-Agent';
  if (lower === 'referer' || lower === 'referrer' || lower === 'http-referrer' || lower === 'http-referer') {
    return 'Referer';
  }
  if (lower === 'origin' || lower === 'http-origin') return 'Origin';
  if (lower === 'cookie') return 'Cookie';
  if (lower === 'authorization') return 'Authorization';
  return String(name).trim();
}

function parseStreamHeaderSpec(spec) {
  const headers = {};
  for (const part of String(spec || '').split('&')) {
    if (!part) continue;
    const eq = part.indexOf('=');
    if (eq <= 0) continue;
    let k = part.slice(0, eq).trim();
    let v = part.slice(eq + 1).trim();
    try { k = decodeURIComponent(k); } catch {}
    try { v = decodeURIComponent(v); } catch {}
    const normKey = normalizeHeaderName(k);
    if (normKey && v) headers[normKey] = v;
  }
  return headers;
}

function inferTitleFromUrl(url) {
  try {
    const clean = url.split('?')[0].split('#')[0];
    const seg = clean.slice(clean.lastIndexOf('/') + 1);
    const decoded = decodeURIComponent(seg);
    const dot = decoded.lastIndexOf('.');
    return (dot > 0 ? decoded.slice(0, dot) : decoded) || url;
  } catch {
    return url;
  }
}

function inferStreamMime(url, kodiType) {
  const kt = String(kodiType || '').toLowerCase();
  if (kt === 'hls') return 'application/x-mpegURL';
  if (kt === 'mpd' || kt === 'dash') return 'application/dash+xml';
  const clean = String(url || '').toLowerCase().split('?')[0];
  if (clean.endsWith('.m3u8') || clean.includes('/hls/') || clean.includes('.m3u8')) {
    return 'application/x-mpegURL';
  }
  if (clean.endsWith('.mpd')) return 'application/dash+xml';
  return null;
}

function isVodUrl(url, durationSec) {
  if (Number.isFinite(durationSec) && durationSec > 0) return true;
  const clean = String(url || '').toLowerCase().split('?')[0];
  return /\.(?:mp4|mkv|mov|m4v|webm|avi|wmv|rmvb)$/.test(clean);
}

function lineLabelFor(source, index) {
  const hints = [];
  if (/(?:4k|2160p|uhd)/i.test(source.url)) hints.push('4K');
  else if (/(?:1080p|fhd)/i.test(source.url)) hints.push('1080P');
  if (source.mime === 'application/x-mpegURL') hints.push('HLS');
  else if (/\.flv(?:$|\?)/i.test(source.url)) hints.push('FLV');
  else if (/\.ts(?:$|\?)/i.test(source.url)) hints.push('TS');
  const suffix = hints.length > 0 ? ` (${hints.join(' · ')})` : '';
  return `线路 ${index + 1}${suffix}`;
}

function parseM3uPlaylist(text, defaultGroup) {
  const lines = String(text || '').split(/\r?\n/);
  const channelMap = new Map();
  const channels = [];
  const groupsOrder = [];
  const groupSet = new Set();

  let pendingMeta = null;
  let pendingGroup = '';
  let pendingHeaders = {};
  let pendingKodiType = '';

  const resetPending = () => {
    pendingMeta = null;
    pendingGroup = '';
    pendingHeaders = {};
    pendingKodiType = '';
  };

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line) continue;

    if (line.startsWith('#EXTINF:')) {
      const rest = line.slice('#EXTINF:'.length);
      // Split attributes from title at the first unquoted comma (VLC/Kodi/FFmpeg convention)
      let inQuotes = false;
      let commaIdx = -1;
      for (let c = 0; c < rest.length; c++) {
        const ch = rest[c];
        if (ch === '"') inQuotes = !inQuotes;
        else if (ch === ',' && !inQuotes) {
          commaIdx = c;
          break;
        }
      }
      const headerPart = commaIdx >= 0 ? rest.slice(0, commaIdx) : rest;
      const titlePart = commaIdx >= 0 ? rest.slice(commaIdx + 1).trim() : '';
      const durMatch = /^(-?\d+(?:\.\d+)?)/.exec(headerPart.trim());
      const durationSec = durMatch ? Number(durMatch[1]) : -1;
      const attrs = parseExtInfAttrs(headerPart);
      pendingMeta = {
        durationSec,
        title: titlePart || attrs['tvg-name'] || attrs['tvg-id'] || '',
        tvgId: attrs['tvg-id'] || '',
        tvgName: attrs['tvg-name'] || '',
        logo: validHttpUrl(attrs['tvg-logo'] || ''),
        group: attrs['group-title'] || '',
      };
      if (attrs['user-agent']) pendingHeaders['User-Agent'] = attrs['user-agent'];
      if (attrs.referrer || attrs.referer) pendingHeaders.Referer = attrs.referrer || attrs.referer;
      continue;
    }

    if (line.startsWith('#EXTGRP:')) {
      pendingGroup = line.slice('#EXTGRP:'.length).trim();
      continue;
    }

    if (line.startsWith('#EXTVLCOPT:')) {
      const opt = line.slice('#EXTVLCOPT:'.length).trim();
      const eq = opt.indexOf('=');
      if (eq > 0) {
        const k = normalizeHeaderName(opt.slice(0, eq).trim());
        const v = opt.slice(eq + 1).trim();
        if (k && v) pendingHeaders[k] = v;
      }
      continue;
    }

    if (line.startsWith('#KODIPROP:')) {
      const prop = line.slice('#KODIPROP:'.length).trim();
      const eq = prop.indexOf('=');
      if (eq > 0) {
        const k = prop.slice(0, eq).trim().toLowerCase();
        const v = prop.slice(eq + 1).trim();
        if (k === 'inputstream.adaptive.stream_headers' || k === 'inputstream.adaptive.manifest_headers') {
          Object.assign(pendingHeaders, parseStreamHeaderSpec(v));
        } else if (k === 'inputstream.adaptive.manifest_type') {
          pendingKodiType = v;
        }
      }
      continue;
    }

    if (line.startsWith('#')) {
      continue;
    }

    const { url, headers: pipeHeaders } = parsePipeUrl(line);
    if (!validHttpUrl(url)) {
      resetPending();
      continue;
    }

    const meta = pendingMeta || {
      durationSec: -1,
      title: inferTitleFromUrl(url),
      tvgId: '',
      tvgName: '',
      logo: '',
      group: '',
    };
    const title = (meta.title || inferTitleFromUrl(url)).trim();
    const group = (meta.group || pendingGroup || defaultGroup).trim() || defaultGroup;
    const isVod = isVodUrl(url, meta.durationSec);
    const kind = isVod ? 'video' : 'live';
    const mime = inferStreamMime(url, pendingKodiType);
    const mergedHeaders = Object.assign({}, pendingHeaders, pipeHeaders);

    const sourceEntry = { url, headers: mergedHeaders, mime };
    const mergeKey = `${group.toLowerCase()}::${title.toLowerCase()}`;

    if (channelMap.has(mergeKey)) {
      const existing = channelMap.get(mergeKey);
      if (!existing.sources.some((s) => s.url === url)) {
        existing.sources.push(sourceEntry);
      }
      if (!existing.logo && meta.logo) existing.logo = meta.logo;
    } else if (channels.length < MAX_CHANNELS) {
      const channel = {
        id: `ch:${channels.length + 1}`,
        kind,
        title,
        group,
        tvgId: meta.tvgId,
        tvgName: meta.tvgName,
        logo: meta.logo,
        durationMs: isVod && meta.durationSec > 0 ? Math.floor(meta.durationSec * 1000) : 0,
        sources: [sourceEntry],
      };
      channelMap.set(mergeKey, channel);
      channels.push(channel);
      if (!groupSet.has(group)) {
        groupSet.add(group);
        groupsOrder.push(group);
      }
    }

    resetPending();
  }

  return { channels, groups: groupsOrder, byId: new Map(channels.map((c) => [c.id, c])) };
}

async function loadPlaylist(ctx) {
  const url = validHttpUrl(ctx.config.playlistUrl || '');
  const pasted = String(ctx.config.m3uText || '').trim();
  if (!url && !pasted) {
    return { channels: [], groups: [], byId: new Map() };
  }

  const cacheKey = `${url}|${ctx.crypto.sha256(pasted)}`;
  if (cachedPlaylist && cachedPlaylist.key === cacheKey && Date.now() - cachedPlaylist.at < CACHE_TTL_MS) {
    return cachedPlaylist.data;
  }

  let rawText = '';
  if (url) {
    const headers = { Accept: '*/*' };
    const ua = String(ctx.config.userAgent || '').trim();
    const ref = String(ctx.config.referer || '').trim();
    if (ua) headers['User-Agent'] = ua;
    if (ref) headers.Referer = ref;
    let resp;
    try {
      resp = await ctx.fetch(url, { method: 'GET', headers });
    } catch (err) {
      ctx.log.warn(`IPTV playlist fetch failed: ${err.message || err}`);
      throw new ctx.Error('Unavailable', ctx.t('err_connect'));
    }
    if (resp.status < 200 || resp.status >= 300) {
      throw new ctx.Error('Unavailable', `${ctx.t('err_connect')}（HTTP ${resp.status}）`);
    }
    rawText = resp.text();
  }
  if (pasted) {
    rawText = rawText ? `${rawText}\n${pasted}` : pasted;
  }

  const parsed = parseM3uPlaylist(rawText, ctx.t('default_group'));
  cachedPlaylist = { key: cacheKey, at: Date.now(), data: parsed };
  return parsed;
}

function mapChannelItem(ch) {
  const item = {
    id: ch.id,
    kind: ch.kind,
    title: ch.title,
  };
  const subParts = [ch.group];
  if (ch.sources.length > 1) subParts.push(`${ch.sources.length} 条线路`);
  item.subtitle = subParts.join(' · ');

  if (ch.logo) {
    item.thumb = { url: ch.logo };
    item.poster = { url: ch.logo };
  }
  if (ch.durationMs > 0) item.durationMs = ch.durationMs;

  const badges = [];
  if (ch.kind === 'live') badges.push('直播');
  if (ch.sources.length > 1) badges.push(`${ch.sources.length}线`);
  if (ch.sources.some((s) => /(?:4k|2160p|uhd)/i.test(s.url))) badges.push('4K');
  if (badges.length > 0) item.badges = badges;
  return item;
}

export default {
  async home(ctx) {
    const pl = await loadPlaylist(ctx);
    if (pl.channels.length === 0) return [];
    const shelves = [];
    for (const group of pl.groups.slice(0, 6)) {
      const items = pl.channels
        .filter((c) => c.group === group)
        .slice(0, 20)
        .map(mapChannelItem);
      if (items.length > 0) {
        shelves.push({
          id: `iptv-grp-${ctx.crypto.md5(group).slice(0, 10)}`,
          title: group,
          style: 'thumb',
          more: `grp:${group}`,
          items,
        });
      }
    }
    return shelves;
  },

  async categories(ctx) {
    const pl = await loadPlaylist(ctx);
    return pl.groups.map((group) => ({
      id: `grp:${group}`,
      title: group,
      icon: 'live',
    }));
  },

  async filters(ctx, { categoryId = '' } = {}) {
    let groupOptions = [];
    try {
      const pl = await loadPlaylist(ctx);
      groupOptions = pl.groups.map((g) => ({ value: g, label: g }));
    } catch {
      groupOptions = [];
    }
    const presetGroup = String(categoryId || '').startsWith('grp:') ? String(categoryId).slice(4) : '';
    const filterGroups = [
      {
        key: 'kind',
        label: '节目类型',
        kind: 'select',
        options: [
          { value: '', label: '全部类型' },
          { value: 'live', label: '直播频道' },
          { value: 'video', label: '点播视频' },
        ],
      },
      {
        key: 'spec',
        label: '画质与线路',
        kind: 'select',
        options: [
          { value: '', label: '全部频道' },
          { value: '4k', label: '4K 超清' },
          { value: 'multi', label: '多线路备份' },
        ],
      },
    ];
    if (groupOptions.length > 0) {
      filterGroups.push({
        key: 'group',
        label: '频道分组',
        kind: 'select',
        searchable: groupOptions.length >= 16,
        options: [{ value: '', label: '全部分组' }, ...groupOptions],
        ...(presetGroup ? { defaultValue: presetGroup } : {}),
      });
    }
    const result = {
      sorts: [
        { value: 'default', label: '列表顺序' },
        { value: 'name_asc', label: '按频道名' },
        { value: 'sources_desc', label: '线路最多' },
      ],
      filters: filterGroups,
      defaultSort: 'default',
      supportsBrowseQuery: true,
      supportsSearchWithFilters: true,
      supportsHideWatched: false,
    };
    if (presetGroup) {
      result.presetFilters = { group: presetGroup };
    }
    return result;
  },

  async browse(ctx, { categoryId = '', cursor = null, sort = null, filters = null, query = null } = {}) {
    const pl = await loadPlaylist(ctx);
    const f = filters && typeof filters === 'object' ? filters : {};
    const q = String(query || '').trim().toLowerCase();
    const hasCriteria = Boolean(
      q ||
      (typeof sort === 'string' && sort.trim().length > 0 && sort !== 'default') ||
      Object.values(f).some((v) => (Array.isArray(v) ? v.length > 0 : Boolean(v))),
    );

    if (!categoryId && !hasCriteria) {
      const groupItems = pl.groups.map((group) => {
        const count = pl.channels.filter((c) => c.group === group).length;
        return {
          id: `grp:${group}`,
          kind: 'folder',
          title: group,
          subtitle: `${count} 个频道`,
          childCount: count,
        };
      });
      return { items: groupItems, next: null };
    }

    // Chain filters cleanly: determine base group scope first, then apply kind, spec, and query
    // (fixes P2-4 bug where filters.group overwrote earlier filters.kind).
    const hasExplicitGroup = Object.prototype.hasOwnProperty.call(f, 'group');
    const explicitGroup = hasExplicitGroup ? String(f.group || '').trim() : '';
    const catGroup = categoryId
      ? (String(categoryId).startsWith('grp:') ? String(categoryId).slice(4) : String(categoryId))
      : '';
    const effectiveGroup = hasExplicitGroup ? explicitGroup : catGroup;

    let list = effectiveGroup
      ? pl.channels.filter((c) => c.group === effectiveGroup)
      : pl.channels.slice();

    if (f.kind === 'live' || f.kind === 'video') {
      list = list.filter((c) => c.kind === f.kind);
    }
    const spec = String(f.spec || '').trim().toLowerCase();
    if (spec === '4k') {
      list = list.filter((c) =>
        /(?:4k|2160p|uhd)/i.test(c.title) || c.sources.some((s) => /(?:4k|2160p|uhd)/i.test(s.url)),
      );
    } else if (spec === 'multi') {
      list = list.filter((c) => c.sources.length > 1);
    }
    if (q) {
      list = list.filter((c) => (
        c.title.toLowerCase().includes(q) ||
        c.group.toLowerCase().includes(q) ||
        (c.tvgName && c.tvgName.toLowerCase().includes(q)) ||
        (c.tvgId && c.tvgId.toLowerCase().includes(q))
      ));
    }

    if (sort === 'name_asc') {
      list = list.slice().sort((a, b) => a.title.localeCompare(b.title));
    } else if (sort === 'sources_desc') {
      list = list.slice().sort((a, b) => b.sources.length - a.sources.length);
    }

    const offset = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const slice = list.slice(offset, offset + PAGE_SIZE);
    const nextOffset = offset + slice.length;
    return {
      items: slice.map(mapChannelItem),
      next: slice.length > 0 && nextOffset < list.length ? String(nextOffset) : null,
    };
  },

  async detail(ctx, { itemId }) {
    const pl = await loadPlaylist(ctx);
    const ch = pl.byId.get(String(itemId || ''));
    if (!ch) throw new ctx.Error('NotFound', ctx.t('err_not_found'));
    const item = mapChannelItem(ch);
    const extra = [
      { label: '分组', value: ch.group },
      { label: '可用线路', value: `${ch.sources.length} 条` },
    ];
    if (ch.tvgId) extra.push({ label: 'EPG ID', value: ch.tvgId });
    item.extra = extra;
    return item;
  },

  async playback(ctx, { itemId, quality = null }) {
    const pl = await loadPlaylist(ctx);
    const ch = pl.byId.get(String(itemId || ''));
    if (!ch || ch.sources.length === 0) {
      throw new ctx.Error('NotFound', ctx.t('err_not_found'));
    }

    let lineIdx = 0;
    if (quality && /^line-(\d+)$/.test(String(quality))) {
      const idx = Number(String(quality).slice('line-'.length));
      if (idx >= 0 && idx < ch.sources.length) lineIdx = idx;
    }
    const chosen = ch.sources[lineIdx];

    const headers = {};
    const globalUa = String(ctx.config.userAgent || '').trim();
    const globalRef = String(ctx.config.referer || '').trim();
    if (globalUa) headers['User-Agent'] = globalUa;
    if (globalRef) headers.Referer = globalRef;
    Object.assign(headers, chosen.headers);

    const qualities = ch.sources.map((src, idx) => ({
      id: `line-${idx}`,
      label: lineLabelFor(src, idx),
      selected: idx === lineIdx,
    }));

    const result = {
      title: ch.title,
      url: chosen.url,
      headers,
      qualities,
    };
    if (chosen.mime) result.mime = chosen.mime;
    if (ch.kind === 'live') result.live = true;
    if (ch.durationMs > 0) result.durationMs = ch.durationMs;
    return result;
  },

  async search(ctx, { query = '', cursor = null, kind = null, sort = null, filters = null } = {}) {
    const term = String(query ?? '').trim().toLowerCase();
    if (!term) return { items: [], next: null };

    const pl = await loadPlaylist(ctx);
    const f = filters && typeof filters === 'object' ? filters : {};
    const effectiveKind = kind || f.kind || '';
    const effectiveGroup = String(f.group || '').trim();
    const spec = String(f.spec || '').trim().toLowerCase();

    let matches = pl.channels.filter((c) => {
      if (effectiveKind === 'live' && c.kind !== 'live') return false;
      if (effectiveKind === 'video' && c.kind !== 'video') return false;
      if (effectiveGroup && c.group !== effectiveGroup) return false;
      if (spec === '4k' && !(/(?:4k|2160p|uhd)/i.test(c.title) || c.sources.some((s) => /(?:4k|2160p|uhd)/i.test(s.url)))) {
        return false;
      }
      if (spec === 'multi' && c.sources.length <= 1) return false;
      return (
        c.title.toLowerCase().includes(term) ||
        c.group.toLowerCase().includes(term) ||
        (c.tvgName && c.tvgName.toLowerCase().includes(term)) ||
        (c.tvgId && c.tvgId.toLowerCase().includes(term))
      );
    });

    if (sort === 'name_asc') {
      matches = matches.slice().sort((a, b) => a.title.localeCompare(b.title));
    } else if (sort === 'sources_desc') {
      matches = matches.slice().sort((a, b) => b.sources.length - a.sources.length);
    }

    const offset = cursor ? Math.max(0, parseInt(String(cursor), 10) || 0) : 0;
    const slice = matches.slice(offset, offset + PAGE_SIZE);
    const nextOffset = offset + slice.length;
    return {
      items: slice.map(mapChannelItem),
      next: slice.length > 0 && nextOffset < matches.length ? String(nextOffset) : null,
    };
  },
};
