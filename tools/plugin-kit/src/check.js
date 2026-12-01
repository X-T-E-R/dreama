import fs from 'node:fs';
import path from 'node:path';
import { PluginLocale } from './locale.js';
import { NetworkPolicyError } from './network-policy.js';
import { inspectArchiveBuffer } from './pack.js';
import { PluginCallError, QuickJsPluginHost } from './runtime.js';
import { validateManifest, validateProtocolType } from './schema.js';

const REQUIRED_EXPORTS = ['home', 'browse', 'detail', 'playback'];
const CAPABILITY_EXPORTS = {
  search: ['search'],
  progress: ['reportProgress'],
  favorites: ['setFavorite'],
  played: ['setPlayed'],
  filters: ['filters'],
  danmaku: ['danmaku'],
  categories: ['categories'],
  metadata: ['matchMetadata', 'metadataDetail'],
};

const MPD_BASE_URL_RE = /<BaseURL\b[^>]*>\s*([^<]+?)\s*<\/BaseURL>/gi;
const MPD_ATTR_URL_RE = /\b(?:media|initialization|sourceURL)\s*=\s*"([^"]+)"/gi;

function extractUrlsFromMpd(mpdXml) {
  const out = [];
  for (const m of String(mpdXml).matchAll(MPD_BASE_URL_RE)) {
    const u = m[1].trim();
    if (u.includes('://') || u.startsWith('file:') || u.startsWith('content:')) out.push(u);
  }
  for (const m of String(mpdXml).matchAll(MPD_ATTR_URL_RE)) {
    const u = m[1].trim();
    if (u.includes('://') || u.startsWith('file:') || u.startsWith('content:')) out.push(u);
  }
  return out;
}

export function validateImageUrl(label, img, policy, errors) {
  if (img === null || img === undefined) return;
  const url = typeof img === 'string' ? img : (typeof img === 'object' ? img.url : null);
  if (!url) return;
  try {
    policy.validateResourceUrlPrecheck(url);
  } catch (e) {
    errors.push(`${label} rejected by network policy: ${e.message}`);
  }
}

export function validateMetadataImageUrl(label, img, policy, errors) {
  if (img === null || img === undefined) return;
  const url = typeof img === 'string' ? img : (typeof img === 'object' ? img.url : null);
  if (!url) return;
  try {
    policy.validateMetadataImageUrlPrecheck(url);
  } catch (e) {
    errors.push(`${label} rejected by metadata host whitelist: ${e.message}`);
  }
}

export function validateMetaCandidateUrls(prefix, cand, policy, errors) {
  if (!cand || typeof cand !== 'object') return;
  validateMetadataImageUrl(`${prefix}.poster`, cand.poster, policy, errors);
}

export function validateMetaDetailUrls(prefix, detail, policy, errors) {
  if (!detail || typeof detail !== 'object') return;
  validateMetadataImageUrl(`${prefix}.poster`, detail.poster, policy, errors);
  validateMetadataImageUrl(`${prefix}.backdrop`, detail.backdrop, policy, errors);
  for (let i = 0; i < (detail.people || []).length; i++) {
    validateMetadataImageUrl(`${prefix}.people[${i}].image`, detail.people[i]?.image, policy, errors);
  }
  for (let i = 0; i < (detail.seasons || []).length; i++) {
    const s = detail.seasons[i];
    validateMetadataImageUrl(`${prefix}.seasons[${i}].poster`, s?.poster, policy, errors);
    for (let j = 0; j < (s?.episodes || []).length; j++) {
      validateMetadataImageUrl(`${prefix}.seasons[${i}].episodes[${j}].still`, s.episodes[j]?.still, policy, errors);
    }
  }
}

export function validateItemUrls(prefix, item, policy, errors) {
  if (!item || typeof item !== 'object') return;
  validateImageUrl(`${prefix}.poster`, item.poster, policy, errors);
  validateImageUrl(`${prefix}.thumb`, item.thumb, policy, errors);
  validateImageUrl(`${prefix}.backdrop`, item.backdrop, policy, errors);
  for (let i = 0; i < (item.people || []).length; i++) {
    validateImageUrl(`${prefix}.people[${i}].image`, item.people[i]?.image, policy, errors);
  }
  for (let i = 0; i < (item.seasons || []).length; i++) {
    validateItemUrls(`${prefix}.seasons[${i}]`, item.seasons[i], policy, errors);
  }
  for (let i = 0; i < (item.episodes || []).length; i++) {
    validateItemUrls(`${prefix}.episodes[${i}]`, item.episodes[i], policy, errors);
  }
  for (let i = 0; i < (item.related || []).length; i++) {
    validateItemUrls(`${prefix}.related[${i}]`, item.related[i], policy, errors);
  }
}

export function validatePlaybackResult(playbackInfo, policy, errors) {
  if (!playbackInfo || typeof playbackInfo !== 'object') return;
  if (playbackInfo.live === true && playbackInfo.dash) {
    errors.push('playback: live=true combined with dash is unsupported in protocol v1 (§11.2)');
  }
  const check = (label, url) => {
    try {
      policy.validateResourceUrlPrecheck(url);
    } catch (e) {
      errors.push(`playback ${label} rejected by network policy: ${e.message}`);
    }
  };
  if (playbackInfo.url) check('url', playbackInfo.url);
  if (playbackInfo.dash) {
    if (typeof playbackInfo.durationMs !== 'number' || playbackInfo.durationMs <= 0) {
      errors.push('playback: dash mode requires positive durationMs (§11.2)');
    }
    (playbackInfo.dash.video || []).forEach((t, i) => {
      check(`dash.video[${i}].url`, t.url);
      (t.backupUrls || []).forEach((b, j) => check(`dash.video[${i}].backupUrls[${j}]`, b));
    });
    (playbackInfo.dash.audio || []).forEach((t, i) => {
      check(`dash.audio[${i}].url`, t.url);
      (t.backupUrls || []).forEach((b, j) => check(`dash.audio[${i}].backupUrls[${j}]`, b));
    });
  }
  if (playbackInfo.mpd) {
    for (const u of extractUrlsFromMpd(playbackInfo.mpd)) {
      check('mpd URL', u);
    }
  }
  (playbackInfo.subtitles || []).forEach((s, i) => check(`subtitles[${i}].url`, s.url));
  if (Array.isArray(playbackInfo.chapters)) {
    playbackInfo.chapters.forEach((ch, i) => {
      if (ch && typeof ch === 'object' && typeof ch.endMs === 'number' && typeof ch.startMs === 'number' && ch.endMs < ch.startMs) {
        errors.push(`playback chapters[${i}].endMs (${ch.endMs}) must be >= startMs (${ch.startMs})`);
      }
    });
  }
  if (playbackInfo.liveDanmaku && typeof playbackInfo.liveDanmaku === 'object') {
    const provider = typeof playbackInfo.liveDanmaku.provider === 'string' ? playbackInfo.liveDanmaku.provider : '';
    const hosts = playbackInfo.liveDanmaku.hostList;
    if (Array.isArray(hosts)) {
      hosts.forEach((h, i) => {
        if (h && typeof h.host === 'string' && h.host.trim()) {
          const port = Number.isInteger(h.wssPort) ? h.wssPort : 443;
          const hostStr = h.host.includes(':') && !h.host.startsWith('[') ? `[${h.host.trim()}]` : h.host.trim();
          try {
            policy.validateLiveDanmakuHostPrecheck(`https://${hostStr}:${port}/sub`, provider);
          } catch (e) {
            errors.push(`playback liveDanmaku.hostList[${i}] rejected by network policy: ${e.message}`);
          }
        }
      });
    }
  }
}

export function validateFiltersSemantics(fl, errors) {
  if (!fl || typeof fl !== 'object') return;
  const groups = Array.isArray(fl.filters) ? fl.filters : [];
  const sorts = Array.isArray(fl.sorts) ? fl.sorts : [];
  const groupKeys = new Set();
  const groupByKey = new Map();
  const pairedKeys = new Set();

  for (let i = 0; i < groups.length; i++) {
    const g = groups[i];
    if (!g || typeof g !== 'object') continue;
    if (typeof g.key === 'string' && g.key.length > 0) {
      if (groupKeys.has(g.key)) {
        errors.push(`filters().filters[${i}]: duplicate group key '${g.key}'`);
      }
      groupKeys.add(g.key);
      groupByKey.set(g.key, g);
    }
    const kind = g.kind ?? 'select';
    if (Array.isArray(g.sections)) {
      const seenSec = new Set();
      for (let j = 0; j < g.sections.length; j++) {
        const sec = g.sections[j];
        if (!sec || typeof sec !== 'object') continue;
        if (typeof sec.id === 'string' && sec.id.length > 0) {
          if (seenSec.has(sec.id)) {
            errors.push(`filters().filters[${i}].sections[${j}]: duplicate section id '${sec.id}'`);
          }
          seenSec.add(sec.id);
        }
      }
    }
    if (g.yearRange && typeof g.yearRange === 'object') {
      if (typeof g.yearRange.min === 'number' && typeof g.yearRange.max === 'number' && g.yearRange.min > g.yearRange.max) {
        errors.push(`filters().filters[${i}].yearRange: min (${g.yearRange.min}) must be <= max (${g.yearRange.max})`);
      }
    }
    if (g.pairedToggle && typeof g.pairedToggle === 'object' && typeof g.pairedToggle.key === 'string') {
      const ptKey = g.pairedToggle.key;
      if (pairedKeys.has(ptKey)) {
        errors.push(`filters().filters[${i}].pairedToggle: duplicate key '${ptKey}'`);
      }
      pairedKeys.add(ptKey);
    }
    if (g.defaultValue !== undefined && g.defaultValue !== null) {
      if (kind !== 'multi' && Array.isArray(g.defaultValue)) {
        errors.push(`filters().filters[${i}].defaultValue must not be an array when kind='${kind}'`);
      }
    }
  }

  for (const ptKey of pairedKeys) {
    if (groupKeys.has(ptKey)) {
      errors.push(`filters(): pairedToggle key '${ptKey}' collides with FilterGroup key`);
    }
  }

  if (typeof fl.defaultSort === 'string' && fl.defaultSort.length > 0 && sorts.length > 0) {
    if (!sorts.some((s) => s && s.value === fl.defaultSort)) {
      errors.push(`filters().defaultSort '${fl.defaultSort}' does not match any sorts[].value`);
    }
  }

  if (fl.presetFilters && typeof fl.presetFilters === 'object' && !Array.isArray(fl.presetFilters)) {
    for (const [k, v] of Object.entries(fl.presetFilters)) {
      if (v === null || v === undefined) continue;
      const grp = groupByKey.get(k);
      if (grp) {
        const kind = grp.kind ?? 'select';
        if (kind !== 'multi' && Array.isArray(v)) {
          errors.push(`filters().presetFilters.${k} must not be an array for kind='${kind}'`);
        }
      } else if (pairedKeys.has(k)) {
        if (Array.isArray(v)) {
          errors.push(`filters().presetFilters.${k} must be a string for pairedToggle`);
        }
      } else {
        errors.push(`filters().presetFilters.${k} references undeclared filter key '${k}'`);
      }
    }
  }
}

export function isV11FiltersResult(fl) {
  if (!fl || typeof fl !== 'object') return false;
  if (fl.defaultSort != null || fl.supportsSearchWithFilters === true || fl.supportsBrowseQuery === true || fl.presetFilters != null) {
    return true;
  }
  return Array.isArray(fl.filters) && fl.filters.some((g) => (
    g && typeof g === 'object' && (
      g.kind != null ||
      g.searchable === true ||
      (Array.isArray(g.sections) && g.sections.length > 0) ||
      g.pairedToggle != null ||
      g.yearRange != null ||
      g.defaultValue != null
    )
  ));
}

export function buildProbeFilterArgs(fl) {
  const sorts = Array.isArray(fl?.sorts) ? fl.sorts : [];
  const groups = Array.isArray(fl?.filters) ? fl.filters : [];
  const firstSort = sorts.find((s) => s && typeof s.value === 'string' && s.value.length > 0)?.value || null;
  const filters = {};
  for (const g of groups) {
    if (!g || typeof g !== 'object' || typeof g.key !== 'string' || !g.key) continue;
    const kind = g.kind ?? 'select';
    const allOpts = [
      ...(Array.isArray(g.sections) ? g.sections.flatMap((s) => (Array.isArray(s?.options) ? s.options : [])) : []),
      ...(Array.isArray(g.options) ? g.options : []),
    ].filter((o) => o && typeof o.value === 'string' && o.value.length > 0);

    if (kind === 'multi') {
      const picked = [];
      for (const o of allOpts) {
        if (!picked.includes(o.value)) picked.push(o.value);
        if (picked.length >= 2) break;
      }
      if (picked.length > 0) {
        filters[g.key] = picked;
        if (g.pairedToggle && typeof g.pairedToggle.key === 'string' && g.pairedToggle.key) {
          filters[g.pairedToggle.key] = g.pairedToggle.onValue || 'on';
        }
        break;
      }
    } else if (kind === 'toggle') {
      filters[g.key] = g.onValue || 'true';
      break;
    } else if (kind === 'year_month') {
      if (allOpts.length > 0) {
        filters[g.key] = allOpts[0].value;
      } else if (g.yearRange && typeof g.yearRange.max === 'number') {
        filters[g.key] = String(g.yearRange.max);
      }
      if (filters[g.key]) break;
    } else if (allOpts.length > 0) {
      filters[g.key] = allOpts[0].value;
      break;
    }
  }
  return { sort: firstSort, filters };
}

export function validateMethodResult(method, result, manifest, policy) {
  const errors = [];
  const schemaMap = {
    home: 'HomeResult',
    browse: 'ItemPage',
    detail: 'Item',
    playback: 'PlaybackInfo',
    search: 'ItemPage',
    suggest: 'SuggestResult',
    filters: 'FiltersResult',
    danmaku: 'DanmakuResult',
    categories: 'CategoriesResult',
    login: 'FormLoginResult',
    loginPoll: 'LoginPollResult',
    matchMetadata: 'MetaCandidateList',
    metadataDetail: 'MetaDetail',
  };
  const schemaDef = method === 'loginStart'
    ? (manifest.auth === 'device' ? 'DeviceLoginStartResult' : 'QrLoginStartResult')
    : schemaMap[method];

  if (schemaDef) {
    if (result === undefined || result === null) {
      errors.push(`${method}() returned ${result}, expected ${schemaDef}`);
      return errors;
    }
    const check = validateProtocolType(schemaDef, result);
    if (!check.valid) {
      errors.push(...check.errors.map((e) => `${method}(): ${e}`));
    }
  }

  // Validate embedded URLs under §11.3 resource policy
  if (method === 'home' && Array.isArray(result)) {
    result.forEach((s, si) => (s?.items || []).forEach((it, ii) => validateItemUrls(`home[${si}].items[${ii}]`, it, policy, errors)));
  } else if ((method === 'browse' || method === 'search') && result?.items) {
    result.items.forEach((it, ii) => validateItemUrls(`${method}.items[${ii}]`, it, policy, errors));
  } else if (method === 'detail' && result) {
    validateItemUrls('detail', result, policy, errors);
  } else if (method === 'filters' && result) {
    validateFiltersSemantics(result, errors);
  } else if (method === 'playback' && result) {
    validatePlaybackResult(result, policy, errors);
  } else if (method === 'login' && result?.user?.avatar) {
    validateImageUrl('login.user.avatar', result.user.avatar, policy, errors);
  } else if (method === 'loginPoll' && result?.user?.avatar) {
    validateImageUrl('loginPoll.user.avatar', result.user.avatar, policy, errors);
  } else if (method === 'matchMetadata' && Array.isArray(result)) {
    result.forEach((cand, idx) => validateMetaCandidateUrls(`matchMetadata[${idx}]`, cand, policy, errors));
  } else if (method === 'metadataDetail' && result) {
    validateMetaDetailUrls('metadataDetail', result, policy, errors);
  }

  return errors;
}

export async function loadPluginSource(targetPath) {
  const abs = path.resolve(targetPath);
  const stat = fs.statSync(abs);
  if (stat.isFile() && abs.endsWith('.d3plugin')) {
    const inspected = await inspectArchiveBuffer(fs.readFileSync(abs));
    const locale = new PluginLocale(inspected.locales['zh-CN'] ? JSON.parse(inspected.locales['zh-CN']) : {});
    return { manifest: inspected.manifest, mainJs: inspected.mainJs, locale, target: abs };
  }
  if (!stat.isDirectory()) {
    throw new Error(`Target is neither a plugin directory nor a .d3plugin archive: ${abs}`);
  }
  const manifestPath = path.join(abs, 'manifest.json');
  const mainJsPath = path.join(abs, 'main.js');
  if (!fs.existsSync(manifestPath)) throw new Error(`Missing manifest.json in ${abs}`);
  if (!fs.existsSync(mainJsPath)) throw new Error(`Missing main.js in ${abs}`);
  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  const mainJs = fs.readFileSync(mainJsPath, 'utf8');
  const locale = PluginLocale.fromDir(abs);
  return { manifest, mainJs, locale, target: abs };
}

export async function checkPlugin(targetPath, opts = {}) {
  const errors = [];
  const warnings = [];
  const checks = [];

  let loaded;
  try {
    loaded = await loadPluginSource(targetPath);
  } catch (e) {
    return { ok: false, target: targetPath, errors: [e.message], warnings, checks };
  }

  const { manifest, mainJs, locale } = loaded;

  // 1. Validate manifest against shared JSON schema + semantic rules
  const mCheck = validateManifest(manifest);
  if (!mCheck.valid) {
    errors.push(...mCheck.errors.map((e) => `manifest: ${e}`));
    return { ok: false, target: targetPath, pluginId: manifest?.id, errors, warnings, checks };
  }
  checks.push('manifest schema & semantics');

  // 2. Load inside real QuickJS runtime and inspect exports
  const failClosedTransport = opts.offline && !opts.transportOverride
    ? async ({ url }) => {
        throw new Error(`Offline check mode blocked outbound request to ${String(url)}`);
      }
    : (opts.transportOverride || null);
  const failClosedDns = opts.offline && !opts.dnsResolver
    ? async (host) => {
        throw new Error(`Offline check mode blocked DNS lookup for ${host}`);
      }
    : (opts.dnsResolver || null);

  const host = new QuickJsPluginHost({
    manifest,
    mainJs,
    config: opts.config || {},
    locale,
    dnsResolver: failClosedDns,
    transportOverride: failClosedTransport,
    logSink: () => {},
  });

  try {
    const exportsList = await host.exportedMethods();
    const exportSet = new Set(exportsList);
    const caps = new Set(manifest.capabilities || []);
    const hasAnySourceExport = REQUIRED_EXPORTS.some((fn) => exportSet.has(fn));
    const isMetadataOnly = caps.has('metadata') && !hasAnySourceExport;

    if (!isMetadataOnly) {
      for (const reqFn of REQUIRED_EXPORTS) {
        if (!exportSet.has(reqFn)) {
          errors.push(`main.js missing required export: ${reqFn}()`);
        }
      }
    }
    for (const cap of manifest.capabilities || []) {
      for (const fn of CAPABILITY_EXPORTS[cap] || []) {
        if (!exportSet.has(fn)) {
          errors.push(`manifest declares capability '${cap}' but main.js does not export ${fn}()`);
        }
      }
    }
    if (manifest.auth === 'form' && !exportSet.has('login')) {
      errors.push("manifest declares auth='form' but main.js does not export login()");
    }
    if ((manifest.auth === 'qr' || manifest.auth === 'device') &&
        (!exportSet.has('loginStart') || !exportSet.has('loginPoll'))) {
      errors.push(`manifest declares auth='${manifest.auth}' but main.js must export loginStart() and loginPoll()`);
    }
    checks.push('QuickJS module load & exports');

    // 3. Verify sandbox & §11.3 network boundary
    const probeRes = await host.runProbe(`
      const blocked = [];
      for (const target of [
        ['https://unauthorized.depth3d-check.invalid/test', {}],
        ['http://127.0.0.1:9999/secret', {}],
        ['http://127.1:9999/secret', {}],
        ['http://0x7f.0.0.1:9999/secret', {}],
        ['http://localhost.:9999/secret', {}],
        ['http://169.254.169.254/latest/meta-data/', {}],
        ['file:///etc/passwd', {}],
        ['https://api.example.com/', { headers: { Host: 'evil.com' } }],
      ]) {
        try {
          await ctx.fetch(target[0], target[1]);
          blocked.push(false);
        } catch (e) {
          blocked.push(true);
        }
      }
      return blocked;
    `);
    if (!Array.isArray(probeRes) || !probeRes.every(Boolean)) {
      errors.push('sandbox probe failed: unauthorized fetch was not blocked');
    } else {
      checks.push('permission & §11.3 sandbox boundary probe');
    }

    // 4. Functional data-structure & URL-policy check (runs home -> browse -> detail -> playback + capabilities)
    const hasRequiredConfig = (manifest.config || []).every((f) => {
      if (!f.required) return true;
      const val = host.config[f.key];
      return val !== undefined && val !== null && String(val).trim() !== '';
    });

    if (errors.length === 0) {
      try {
        let allItems = [];
        let playable = null;
        let probeQuery = typeof opts.probeQuery === 'string' && opts.probeQuery.trim()
          ? opts.probeQuery.trim()
          : 'test';

        if (!isMetadataOnly) {
          const shelves = await host.invoke('home');
          const hErrs = validateMethodResult('home', shelves, manifest, host.networkPolicy);
          if (hErrs.length) errors.push(...hErrs);
          else checks.push(`home() schema & image URLs (${shelves.length} shelves)`);

          const rootPage = await host.invoke('browse', { categoryId: '' });
          const bErrs = validateMethodResult('browse', rootPage, manifest, host.networkPolicy);
          if (bErrs.length) errors.push(...bErrs);
          else checks.push(`browse('') schema & image URLs (${rootPage.items.length} items)`);

          allItems = [
            ...(Array.isArray(shelves) ? shelves.flatMap((s) => s.items || []) : []),
            ...(rootPage?.items || []),
          ];
          playable = allItems.find((it) => ['movie', 'video', 'episode', 'live'].includes(it.kind)) || allItems[0];
          if (playable) {
            const detailItem = await host.invoke('detail', { itemId: playable.id });
            const dErrs = validateMethodResult('detail', detailItem, manifest, host.networkPolicy);
            if (dErrs.length) errors.push(...dErrs);
            else checks.push(`detail('${playable.id}') schema & image URLs`);

            const playTarget = ['movie', 'video', 'episode', 'live'].includes(detailItem?.kind)
              ? detailItem.id
              : detailItem?.episodes?.[0]?.id;
            if (playTarget) {
              const pb = await host.invoke('playback', { itemId: playTarget });
              const pErrs = validateMethodResult('playback', pb, manifest, host.networkPolicy);
              if (pErrs.length) errors.push(...pErrs);
              else checks.push(`playback('${playTarget}') schema & URL policy`);
            }
          }
        }

        if (caps.has('categories')) {
          const cats = await host.invoke('categories');
          const cErrs = validateMethodResult('categories', cats, manifest, host.networkPolicy);
          if (cErrs.length) errors.push(...cErrs);
          else checks.push('categories() schema');
        }
        if (caps.has('search')) {
          // 1. Empty & whitespace query must not throw and must return empty ItemPage
          for (const emptyQ of ['', '   ']) {
            const emptyRes = await host.invoke('search', { query: emptyQ });
            const emptyErrs = validateMethodResult('search', emptyRes, manifest, host.networkPolicy);
            if (emptyErrs.length) {
              errors.push(...emptyErrs.map((e) => `search(${JSON.stringify(emptyQ)}): ${e}`));
            } else if ((emptyRes.items || []).length > 0 || emptyRes.next) {
              errors.push(`search(${JSON.stringify(emptyQ)}) must return empty items and next=null`);
            }
          }

          // 2. Standard query (+ fallback token derived from home/browse titles to exercise pagination)
          let sr = await host.invoke('search', { query: probeQuery });
          let sErrs = validateMethodResult('search', sr, manifest, host.networkPolicy);
          if (sErrs.length) errors.push(...sErrs);
          else checks.push('search() schema & image URLs');

          if (!sErrs.length && !sr.next && (sr.items || []).length === 0 && allItems.length > 0) {
            const charFreq = new Map();
            for (const it of allItems) {
              const title = String(it?.title || '').trim();
              const seenInTitle = new Set();
              for (const ch of title) {
                if (/\s/.test(ch)) continue;
                if (!seenInTitle.has(ch)) {
                  seenInTitle.add(ch);
                  charFreq.set(ch, (charFreq.get(ch) || 0) + 1);
                }
              }
            }
            const bestChar = [...charFreq.entries()].sort((a, b) => b[1] - a[1])[0]?.[0];
            if (bestChar) {
              probeQuery = bestChar;
              sr = await host.invoke('search', { query: probeQuery });
              sErrs = validateMethodResult('search', sr, manifest, host.networkPolicy);
              if (sErrs.length) errors.push(...sErrs);
            }
          }

          // 3. Pagination progression: follow up to 3 subsequent pages, checking schema,
          //    page-2 duplicate content (ignored cursor), and cursor cycles of any length.
          if (!sErrs.length && sr?.next) {
            const page1Ids = new Set(
              (sr.items || []).map((it) => it?.id).filter((id) => typeof id === 'string' && id.length > 0),
            );
            const seenCursors = new Set([sr.next]);
            let curCursor = sr.next;
            let paginationOk = true;
            const maxExtraPages = 3;
            for (let pageIdx = 2; pageIdx <= 1 + maxExtraPages && curCursor; pageIdx++) {
              const srNext = await host.invoke('search', { query: probeQuery, cursor: curCursor });
              const snErrs = validateMethodResult('search', srNext, manifest, host.networkPolicy);
              if (snErrs.length) {
                errors.push(...snErrs.map((e) => `search(page${pageIdx}): ${e}`));
                paginationOk = false;
                break;
              }
              if (pageIdx === 2 && page1Ids.size > 0 && Array.isArray(srNext.items) && srNext.items.length > 0) {
                const page2Ids = srNext.items.map((it) => it?.id).filter((id) => typeof id === 'string' && id.length > 0);
                if (page2Ids.length > 0 && page2Ids.every((id) => page1Ids.has(id))) {
                  errors.push('search() page 2 duplicated page 1 items (plugin appears to ignore cursor)');
                  paginationOk = false;
                  break;
                }
              }
              const nextCursor = srNext?.next || null;
              if (nextCursor) {
                if (seenCursors.has(nextCursor)) {
                  errors.push(`search() pagination cursor cycle detected at '${nextCursor}' (infinite loop risk)`);
                  paginationOk = false;
                  break;
                }
                seenCursors.add(nextCursor);
              }
              curCursor = nextCursor;
            }
            if (paginationOk) {
              checks.push('search() pagination cursor progression');
            }
          }

          // 4. Kind filter & unknown/unsupported kind tolerance (must not throw)
          const srKind = await host.invoke('search', { query: probeQuery, kind: 'movie' });
          const skErrs = validateMethodResult('search', srKind, manifest, host.networkPolicy);
          if (skErrs.length) errors.push(...skErrs.map((e) => `search(kind=movie): ${e}`));

          const srUnknownKind = await host.invoke('search', { query: probeQuery, kind: 'unknown_future_kind' });
          const suErrs = validateMethodResult('search', srUnknownKind, manifest, host.networkPolicy);
          if (suErrs.length) {
            errors.push(...suErrs.map((e) => `search(unsupported kind): ${e}`));
          } else if (!skErrs.length) {
            checks.push('search() empty query, kind & unsupported kind tolerance');
          }

          // 5. Optional suggest(): validate when exported, silently pass when omitted
          if (exportSet.has('suggest')) {
            const sug = await host.invoke('suggest', { query: probeQuery });
            const sugErrs = validateMethodResult('suggest', sug, manifest, host.networkPolicy);
            if (sugErrs.length) errors.push(...sugErrs);
            const emptySug = await host.invoke('suggest', { query: '' });
            const emptySugErrs = validateMethodResult('suggest', emptySug, manifest, host.networkPolicy);
            if (emptySugErrs.length) {
              errors.push(...emptySugErrs.map((e) => `suggest(''): ${e}`));
            } else if (Array.isArray(emptySug) && emptySug.length > 0) {
              errors.push("suggest('') must return an empty array []");
            }
            if (!sugErrs.length && !emptySugErrs.length) {
              checks.push('suggest() schema & empty query');
            }
          } else {
            checks.push('suggest() optional (omitted)');
          }
        }
        if (caps.has('filters')) {
          const filterCategoryId = typeof opts.filterCategoryId === 'string' ? opts.filterCategoryId : '';
          const fl = await host.invoke('filters', { categoryId: filterCategoryId });
          const fErrs = validateMethodResult('filters', fl, manifest, host.networkPolicy);
          if (fErrs.length) {
            errors.push(...fErrs);
          } else {
            checks.push('filters() schema');
            if (opts.verifyFilters === true || isV11FiltersResult(fl)) {
              const probe = buildProbeFilterArgs(fl);
              const browseArg = { categoryId: filterCategoryId };
              if (probe.sort) browseArg.sort = probe.sort;
              if (Object.keys(probe.filters).length > 0) browseArg.filters = probe.filters;
              const fb = await host.invoke('browse', browseArg);
              const fbErrs = validateMethodResult('browse', fb, manifest, host.networkPolicy);
              if (fbErrs.length) {
                errors.push(...fbErrs.map((e) => `browse(filtered): ${e}`));
              } else {
                checks.push('filters() -> browse(sort, filters) contract');
                if (fb?.next) {
                  const fbNext = await host.invoke('browse', { ...browseArg, cursor: fb.next });
                  const fbnErrs = validateMethodResult('browse', fbNext, manifest, host.networkPolicy);
                  if (fbnErrs.length) {
                    errors.push(...fbnErrs.map((e) => `browse(filtered page2): ${e}`));
                  } else if (fbNext?.next && fbNext.next === fb.next) {
                    errors.push(`browse(filtered) pagination cursor repeated '${fb.next}'`);
                  } else {
                    checks.push('filters() -> browse(filtered) page2 cursor progression');
                  }
                }
              }

              if (fl.supportsBrowseQuery === true) {
                const bq = await host.invoke('browse', { categoryId: filterCategoryId, query: probeQuery });
                const bqErrs = validateMethodResult('browse', bq, manifest, host.networkPolicy);
                if (bqErrs.length) errors.push(...bqErrs.map((e) => `browse(query): ${e}`));
                else checks.push('filters() -> browse(query) contract');
              }

              if (caps.has('search') && fl.supportsSearchWithFilters === true) {
                const searchArg = { query: probeQuery };
                if (probe.sort) searchArg.sort = probe.sort;
                if (Object.keys(probe.filters).length > 0) searchArg.filters = probe.filters;
                const sf = await host.invoke('search', searchArg);
                const sfErrs = validateMethodResult('search', sf, manifest, host.networkPolicy);
                if (sfErrs.length) errors.push(...sfErrs.map((e) => `search(filtered): ${e}`));
                else checks.push('filters() -> search(query, sort, filters) contract');
              }
            }
          }
        }
        if (caps.has('danmaku') && playable) {
          const dm = await host.invoke('danmaku', { itemId: playable.id, fromMs: 0, toMs: 60000 });
          const dmErrs = validateMethodResult('danmaku', dm, manifest, host.networkPolicy);
          if (dmErrs.length) errors.push(...dmErrs);
          else checks.push('danmaku() schema');
        }
        if (caps.has('metadata')) {
          // 1. Empty & whitespace query must return empty array []
          for (const emptyQ of ['', '   ']) {
            const emptyRes = await host.invoke('matchMetadata', {
              query: emptyQ,
              kind: 'movie',
              language: 'zh-CN',
            });
            const emptyErrs = validateMethodResult('matchMetadata', emptyRes, manifest, host.networkPolicy);
            if (emptyErrs.length) {
              errors.push(...emptyErrs.map((e) => `matchMetadata(${JSON.stringify(emptyQ)}): ${e}`));
            } else if (!Array.isArray(emptyRes) || emptyRes.length > 0) {
              errors.push(`matchMetadata(${JSON.stringify(emptyQ)}) must return an empty array []`);
            }
          }

          // 2. Probe movie & series candidates and exercise metadataDetail() on the first returned candidate
          let firstCandidate = null;
          const movieProbes = ['Interstellar', '星际穿越', 'test'];
          let movieErrs = [];
          for (const q of movieProbes) {
            const res = await host.invoke('matchMetadata', {
              query: q,
              kind: 'movie',
              language: 'zh-CN',
            });
            movieErrs = validateMethodResult('matchMetadata', res, manifest, host.networkPolicy);
            if (movieErrs.length) {
              errors.push(...movieErrs);
              break;
            }
            if (Array.isArray(res) && res.length > 0) {
              firstCandidate = res[0];
              break;
            }
          }
          if (!firstCandidate && movieErrs.length === 0) {
            const seriesProbes = ['Deep Space', '深空纪元', 'test'];
            for (const q of seriesProbes) {
              const res = await host.invoke('matchMetadata', {
                query: q,
                kind: 'series',
                language: 'zh-CN',
              });
              const sErrs = validateMethodResult('matchMetadata', res, manifest, host.networkPolicy);
              if (sErrs.length) {
                errors.push(...sErrs);
                break;
              }
              if (Array.isArray(res) && res.length > 0) {
                firstCandidate = res[0];
                break;
              }
            }
          }
          if (movieErrs.length === 0) {
            checks.push('matchMetadata() schema, empty query & image host whitelist');
          }
          if (firstCandidate) {
            const detailRes = await host.invoke('metadataDetail', {
              id: firstCandidate.id,
              kind: firstCandidate.kind,
              language: 'zh-CN',
            });
            const mdErrs = validateMethodResult('metadataDetail', detailRes, manifest, host.networkPolicy);
            if (mdErrs.length) errors.push(...mdErrs);
            else checks.push(`metadataDetail('${firstCandidate.id}') schema & image host whitelist`);
          }
        }
        if (manifest.auth === 'qr' || manifest.auth === 'device') {
          const ls = await host.invoke('loginStart');
          const lsErrs = validateMethodResult('loginStart', ls, manifest, host.networkPolicy);
          if (lsErrs.length) errors.push(...lsErrs);
          else checks.push('loginStart() schema');
          if (ls?.state) {
            const lp = await host.invoke('loginPoll', { state: ls.state });
            const lpErrs = validateMethodResult('loginPoll', lp, manifest, host.networkPolicy);
            if (lpErrs.length) errors.push(...lpErrs);
            else checks.push('loginPoll() schema');
          }
        }
      } catch (err) {
        if (err instanceof PluginCallError &&
            (err.code === 'NeedsSetup' || err.code === 'NeedsAuth') &&
            !hasRequiredConfig) {
          checks.push(`unconfigured guard (cleanly threw ${err.code})`);
          warnings.push(`Skipped live data validation because required config is not provided (threw ${err.code})`);
        } else if (err instanceof NetworkPolicyError) {
          errors.push(`permission violation during check: ${err.message}`);
        } else {
          errors.push(`runtime check failed: ${err instanceof PluginCallError ? `${err.code}: ${err.message}` : err.message}`);
        }
      }
    }
  } catch (err) {
    errors.push(`QuickJS load failed: ${err.message}`);
  } finally {
    await host.dispose();
  }

  return {
    ok: errors.length === 0,
    target: targetPath,
    pluginId: manifest.id,
    version: manifest.version,
    errors,
    warnings,
    checks,
  };
}
