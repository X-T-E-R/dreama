import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { buildProbeFilterArgs, checkPlugin, validateFiltersSemantics } from '../src/check.js';
import { QuickJsPluginHost } from '../src/runtime.js';
import { validateProtocolType } from '../src/schema.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '../../..');
const REF_PLUGIN_DIR = path.join(REPO_ROOT, 'plugins/reference');

test('protocol v1.1 schema validates FiltersResult kinds, Item action chips, and rejects invalid kind/semantics', () => {
  const validFilters = {
    sorts: [
      { value: 'default', label: '默认', count: 10 },
      { value: 'rating_desc', label: '评分最高' },
    ],
    defaultSort: 'default',
    supportsSearchWithFilters: true,
    supportsBrowseQuery: true,
    supportsHideWatched: true,
    presetFilters: {
      stereo: 'sbs',
      tags: ['4k', 'scifi'],
      broad: 'on',
    },
    filters: [
      {
        key: 'stereo',
        label: '立体格式',
        options: [{ value: 'sbs', label: 'SBS' }],
      },
      {
        key: 'tags',
        label: '标签',
        kind: 'multi',
        searchable: true,
        options: [{ value: '4k', label: '4K' }],
        sections: [
          { id: 'spec', label: '规格', options: [{ value: '4k', label: '4K', count: 4 }] },
          { id: 'genre', label: '类型', options: [{ value: 'scifi', label: '科幻', count: 3 }] },
        ],
        pairedToggle: { key: 'broad', label: '广泛配对', hint: '满足任一标签', onValue: 'on', defaultOn: false },
        defaultValue: ['4k'],
      },
      {
        key: 'release',
        label: '发行时间',
        kind: 'year_month',
        yearRange: { min: 1990, max: 2026 },
        allowMonth: true,
        options: [{ value: 'recent_year', label: '近一年' }],
      },
      {
        key: 'playableOnly',
        label: '仅可播',
        kind: 'toggle',
        onValue: 'true',
        options: [],
      },
    ],
  };

  assert.equal(validateProtocolType('FiltersResult', validFilters).valid, true);
  const semErrs = [];
  validateFiltersSemantics(validFilters, semErrs);
  assert.deepEqual(semErrs, []);

  // Unknown kind must fail schema enum (P2-1: single cardinality discriminator, no dual multi flag)
  const invalidKind = {
    sorts: [],
    filters: [{ key: 'k', label: 'K', kind: 'slider', options: [] }],
  };
  assert.equal(validateProtocolType('FiltersResult', invalidKind).valid, false);

  // Semantic checks: duplicate section id, inverted yearRange, pairedToggle collision, array defaultValue on select
  const badSemantics = {
    sorts: [{ value: 'a', label: 'A' }],
    defaultSort: 'missing_sort',
    filters: [
      {
        key: 'g1',
        label: 'G1',
        kind: 'select',
        defaultValue: ['a', 'b'],
        options: [{ value: 'a', label: 'A' }],
      },
      {
        key: 'g2',
        label: 'G2',
        kind: 'multi',
        options: [],
        sections: [
          { id: 'dup', label: 'S1', options: [] },
          { id: 'dup', label: 'S2', options: [] },
        ],
        pairedToggle: { key: 'g1', label: 'Collision' },
      },
      {
        key: 'dt',
        label: 'Date',
        kind: 'year_month',
        yearRange: { min: 2026, max: 2020 },
        options: [],
      },
    ],
  };
  assert.equal(validateProtocolType('FiltersResult', badSemantics).valid, true);
  const badErrs = [];
  validateFiltersSemantics(badSemantics, badErrs);
  assert.ok(badErrs.some((e) => e.includes('duplicate section id')), badErrs.join('; '));
  assert.ok(badErrs.some((e) => e.includes('yearRange')), badErrs.join('; '));
  assert.ok(badErrs.some((e) => e.includes('collides with FilterGroup key')), badErrs.join('; '));
  assert.ok(badErrs.some((e) => e.includes('defaultValue must not be an array')), badErrs.join('; '));
  assert.ok(badErrs.some((e) => e.includes('defaultSort')), badErrs.join('; '));

  // Item v1.1 fields: tags (ActionChip), Person.action, ExtraField.action, sizeBytes, modifiedAtMs
  const validItem = {
    id: 'sintel-4k',
    kind: 'movie',
    title: 'Sintel',
    sizeBytes: 4294967296,
    modifiedAtMs: 1735689600000,
    tags: [
      {
        label: '4K',
        value: '4k',
        action: { kind: 'browse', categoryId: 'cat-library', title: '4K', filters: { tags: ['4k'] } },
      },
    ],
    people: [
      { name: 'Colin Levy', role: 'Director', action: { kind: 'search', query: 'Colin Levy' } },
    ],
    extra: [
      { label: 'Studio', value: 'Blender Institute', action: { kind: 'browse', categoryId: 'cat-library', filters: { studio: 'blender' } } },
    ],
  };
  assert.equal(validateProtocolType('Item', validItem).valid, true);
});

test('checkPlugin offline mode validates reference plugin v1.1 filters, browse page2 cursor, query, and filtered search without ReferenceError', async () => {
  const report = await checkPlugin(REF_PLUGIN_DIR, {
    offline: true,
    filterCategoryId: 'cat-library',
    probeQuery: '星际',
  });
  assert.equal(report.ok, true, `checkPlugin failed: ${report.errors.join('; ')}`);
  assert.ok(report.checks.includes('filters() schema'), report.checks.join(', '));
  assert.ok(report.checks.includes('filters() -> browse(sort, filters) contract'), report.checks.join(', '));
  assert.ok(report.checks.includes('filters() -> browse(query) contract'), report.checks.join(', '));
  assert.ok(report.checks.includes('filters() -> search(query, sort, filters) contract'), report.checks.join(', '));

  // Offline mode must fail closed if a plugin attempts an outbound network fetch
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'd3-offline-guard-'));
  try {
    fs.writeFileSync(
      path.join(tmpDir, 'manifest.json'),
      JSON.stringify({
        api: 1,
        id: 'dev.dreama.offlinefail',
        name: 'OfflineFail',
        version: '1.0.0',
        permissions: { hosts: ['api.example.invalid'] },
      }),
    );
    fs.writeFileSync(
      path.join(tmpDir, 'main.js'),
      `
      export default {
        async home(ctx) {
          await ctx.fetch('https://api.example.invalid/live');
          return [];
        },
        browse() { return { items: [], next: null }; },
        detail() { return { id: '1', kind: 'movie', title: 'One' }; },
        playback() { return { url: 'https://api.example.invalid/1.mp4' }; },
      };
      `,
    );
    const offlineFail = await checkPlugin(tmpDir, { offline: true });
    assert.equal(offlineFail.ok, false);
    assert.ok(
      offlineFail.errors.some((e) => e.includes('Offline check mode blocked')),
      `Expected offline block error, got: ${offlineFail.errors.join('; ')}`,
    );
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('reference plugin dual-mode filters: legacy scalar select, v1.1 multi Array + pairedToggle + page1->page2 nextCursor, and filtered search', async () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(REF_PLUGIN_DIR, 'manifest.json'), 'utf8'));
  const mainJs = fs.readFileSync(path.join(REF_PLUGIN_DIR, 'main.js'), 'utf8');
  const host = new QuickJsPluginHost({
    manifest,
    mainJs,
    config: { pageSize: 2 },
    dnsResolver: async () => { throw new Error('offline test: no DNS'); },
    transportOverride: async () => { throw new Error('offline test: no HTTP'); },
    logSink: () => {},
  });

  try {
    const fl = await host.invoke('filters', { categoryId: 'cat-library' });
    assert.equal(fl.supportsSearchWithFilters, true);
    assert.equal(fl.supportsBrowseQuery, true);
    assert.equal(fl.supportsHideWatched, true);
    assert.equal(fl.filters[0].key, 'stereo');
    assert.equal(fl.filters[0].kind, undefined, 'Legacy select group intentionally omits kind');
    assert.equal(fl.filters[1].key, 'tags');
    assert.equal(fl.filters[1].kind, 'multi');
    assert.equal(fl.filters[1].sections.length, 2);
    assert.equal(fl.filters[1].pairedToggle.key, 'broad');

    // buildProbeFilterArgs respects single-cardinality rule
    const probe = buildProbeFilterArgs(fl);
    assert.equal(typeof probe.filters.stereo, 'string');

    // 1. Legacy scalar select works via strict ===
    const legacyOk = await host.invoke('browse', {
      categoryId: 'cat-library',
      filters: { stereo: 'sbs' },
    });
    assert.deepEqual(legacyOk.items.map((i) => i.id), ['movie-full']);

    // Passing Array to legacy scalar select fails strict === (proving scalar wire necessity)
    const legacyWrongArray = await host.invoke('browse', {
      categoryId: 'cat-library',
      filters: { stereo: ['sbs'] },
    });
    assert.deepEqual(legacyWrongArray.items, []);

    // 2. Multi-select AND semantics (without broad)
    const multiAnd = await host.invoke('browse', {
      categoryId: 'cat-library',
      filters: { tags: ['4k', 'scifi'] },
    });
    assert.deepEqual(multiAnd.items.map((i) => i.id), ['movie-full']);
    assert.equal(multiAnd.next, null);

    // 3. Multi-select OR semantics (broad: 'on') with page1 -> page2 nextCursor pagination
    const page1 = await host.invoke('browse', {
      categoryId: 'cat-library',
      sort: 'rating_desc',
      filters: { tags: ['4k', 'vr'], broad: 'on' },
    });
    assert.equal(page1.items.length, 2);
    assert.equal(page1.next, 'offset:2');

    const page2 = await host.invoke('browse', {
      categoryId: 'cat-library',
      cursor: page1.next,
      sort: 'rating_desc',
      filters: { tags: ['4k', 'vr'], broad: 'on' },
    });
    assert.equal(page2.items.length, 2);
    assert.equal(page2.next, null);
    const allIds = [...page1.items, ...page2.items].map((i) => i.id);
    assert.deepEqual(new Set(allIds), new Set(['movie-full', 'multipart-video', 'vr-180', 'vr-360']));

    // 4. year_month & toggle & in-category query
    const byYearMonth = await host.invoke('browse', {
      categoryId: 'cat-library',
      filters: { release: '2014-11' },
    });
    assert.deepEqual(byYearMonth.items.map((i) => i.id), ['movie-full']);

    const byBrowseQuery = await host.invoke('browse', {
      categoryId: 'cat-library',
      query: '极光',
    });
    assert.deepEqual(byBrowseQuery.items.map((i) => i.id), ['vr-180']);

    // 5. search() with sort + multi filters, while empty query still returns empty
    const emptySearch = await host.invoke('search', { query: '   ', filters: { tags: ['4k'] } });
    assert.deepEqual(emptySearch.items, []);
    assert.equal(emptySearch.next, null);

    const filteredSearch = await host.invoke('search', {
      query: '科幻',
      sort: 'rating_desc',
      filters: { tags: ['4k', 'scifi'] },
    });
    assert.deepEqual(filteredSearch.items.map((i) => i.id), ['movie-full']);

    // 6. detail() carries v1.1 tags/actions/sizeBytes/modifiedAtMs
    const detail = await host.invoke('detail', { itemId: 'movie-full' });
    assert.equal(detail.tags.length, 2);
    assert.equal(detail.tags[0].action.kind, 'browse');
    assert.deepEqual(detail.tags[0].action.filters.tags, ['4k']);
    assert.equal(detail.people[0].action.kind, 'search');
    assert.equal(detail.sizeBytes, 18_432_000_000);
    assert.equal(detail.modifiedAtMs, 1_735_689_600_000);
  } finally {
    await host.dispose();
  }
});
