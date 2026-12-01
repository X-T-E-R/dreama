package com.limelight.local.remote

/**
 * Client-side controller script for the `:9978` smartphone & desktop companion console.
 * Drives live playback state (episodes, audio/subtitle tracks, speed & seat highlights),
 * stateless cross-source search + filter browsing + push-to-headset (`/api/sources`, `/api/search`, `/api/open`),
 * full 3D/theater/danmaku/subtitle settings + generic Remote GPU discovery & probe,
 * and full media source CRUD (plugins, WebDAV, SMB) with inline SVG QR/Device auth polling.
 */
internal object PhoneRemoteWebScript {
    const val JS: String = """
const el = id => document.getElementById(id);
let toastTimer = null;
function showToast(msg){
  const t = el('toast'); t.textContent = msg; t.classList.add('show');
  clearTimeout(toastTimer); toastTimer = setTimeout(()=>t.classList.remove('show'), 2400);
}
async function api(path, opts={}){
  const r = await fetch(path, {credentials:'include', ...opts});
  if(r.status === 401){ el('pairOverlay').classList.remove('hide'); throw new Error('unauth'); }
  const data = await r.json().catch(()=>({ok:false,error:'服务响应异常'}));
  data._httpStatus = r.status;
  return data;
}

// Piecewise nonlinear depth curve matching PaletteController bit-for-bit
const DEPTH_DETENTS = [0, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0];
function multToU(m){
  m = Math.max(0, Math.min(5, m));
  if(m <= 1.5) return m / 2.5;
  return 0.60 + 0.40 * Math.pow((m - 1.5) / 3.5, 1 / 1.65);
}
function uToMult(u){
  u = Math.max(0, Math.min(1, u));
  for(const d of DEPTH_DETENTS){
    if(Math.abs(u - multToU(d)) <= 0.016) return d;
  }
  let m = u <= 0.60 ? 2.5 * u : 1.5 + 3.5 * Math.pow((u - 0.60) / 0.40, 1.65);
  return Math.round(m * 10) / 10;
}
function fmtMult(m){
  const s = Number(m).toFixed(1)+'x';
  const map = {'0.0x':'关','0.5x':'柔和','1.0x':'标准','1.5x':'增强','2.0x':'强烈','3.0x':'超强','5.0x':'出屏'};
  return map[s] ? s+' '+map[s] : s;
}
function fmtPopout(v){
  if(Math.abs(v) < 0.01) return '齐平 0.00';
  return (v > 0 ? '出屏 +' : '远凹 ') + v.toFixed(2);
}
function syncDepthHighlights(m){
  const val = Number(m || 0);
  const ticks = el('depthTicks');
  if(ticks){
    ticks.querySelectorAll('span[data-m]').forEach(sp=>{
      sp.classList.toggle('active', Math.abs(Number(sp.dataset.m) - val) < 0.06);
    });
  }
  const presets = el('grpDepthPresets');
  if(presets){
    presets.querySelectorAll('button[data-m]').forEach(btn=>{
      btn.classList.toggle('active', Math.abs(Number(btn.dataset.m) - val) < 0.06);
    });
  }
}

// Tabs
document.querySelectorAll('.tab').forEach(btn=>{
  btn.onclick = ()=>{
    document.querySelectorAll('.tab').forEach(b=>b.classList.remove('active'));
    document.querySelectorAll('.pane').forEach(p=>p.classList.remove('active'));
    btn.classList.add('active');
    el('pane-'+btn.dataset.tab).classList.add('active');
    if(btn.dataset.tab === 'cfg') loadSettings();
    if(btn.dataset.tab === 'src') loadPlugins();
    if(btn.dataset.tab === 'discover') loadCatalogSources();
  };
});

// Pairing
el('pairBtn').onclick = async ()=>{
  const pin = el('pinInput').value.trim();
  const res = await fetch('/api/pair',{method:'POST',headers:{'Content-Type':'application/json'},credentials:'include',body:JSON.stringify({pin})});
  const j = await res.json();
  if(j.ok){ el('pairOverlay').classList.add('hide'); el('connPill').textContent='已连接'; el('connPill').classList.add('ok'); refreshAll(); }
  else { el('pairErr').textContent = j.error || '配对失败'; }
};

async function cmd(action, value=''){
  try{
    const j = await api('/api/cmd',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action,value:String(value)})});
    if(j.message) showToast(j.message);
    pollState();
  }catch(_){}
}
async function pushLink(){
  const v = el('pushUrl').value.trim(); if(!v) return;
  const j = await api('/api/push',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({payload:v})});
  showToast(j.message || (j.ok ? '已推送' : '推送失败'));
  if(j.ok) el('pushUrl').value = '';
}
async function uploadSub(){
  const f = el('subFile').files[0]; if(!f) return showToast('请先选择字幕文件');
  const text = await f.text();
  const j = await api('/api/subtitle',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({filename:f.name,content:text})});
  showToast(j.message || (j.ok ? '字幕已加载' : '加载失败'));
}

// Blind Touchpad
(function(){
  const pad = el('touchpad'), live = el('padLive');
  let sx=0, sy=0, moved=false, holdTimer=null, holding=false;
  pad.addEventListener('pointerdown', e=>{
    sx=e.clientX; sy=e.clientY; moved=false; holding=false; pad.setPointerCapture(e.pointerId);
    holdTimer = setTimeout(()=>{ if(!moved){ holding=true; live.textContent='2.0x 倍速中'; cmd('hold_speed_start'); } }, 420);
  });
  pad.addEventListener('pointermove', e=>{
    const dx=e.clientX-sx, dy=e.clientY-sy;
    if(Math.hypot(dx,dy)>14){ moved=true; clearTimeout(holdTimer); }
    if(moved){
      if(Math.abs(dx)>Math.abs(dy)) live.textContent = (dx>0?'+':'') + Math.round(dx/4) + 's';
      else live.textContent = dy<0 ? '透视更亮' : '透视更暗';
    }
  });
  pad.addEventListener('pointerup', e=>{
    clearTimeout(holdTimer); live.textContent='';
    if(holding){ cmd('hold_speed_end'); return; }
    const dx=e.clientX-sx, dy=e.clientY-sy;
    if(!moved){ cmd('toggle_play'); }
    else if(Math.abs(dx)>Math.abs(dy)){ cmd('seek_delta', Math.round(dx/4)); }
    else { cmd('passthrough_dim_delta', dy>0 ? 1 : -1); }
  });
})();

el('seekBar').onchange = ()=> cmd('seek_frac', (el('seekBar').value/1000).toFixed(4));

// Episodes, Qualities, Audio Tracks, and Subtitle Tracks rendering
let lastEpSig = '', lastTrackSig = '', lastQualitySig = '', selectedEpPage = -1;
const EP_PAGE_SIZE = 12;

function renderQualities(qualities, activeQualityId, resolutionBadge){
  const badge = el('resolutionBadge'), box = el('qualityChips');
  if(!badge || !box) return;
  const list = Array.isArray(qualities) ? qualities : [];
  const activeObj = list.find(q => q.id === activeQualityId);
  const badgeText = resolutionBadge || (activeObj ? activeObj.label : '原画直通');
  badge.textContent = badgeText;
  const sig = (activeQualityId || '') + '|' + badgeText + '|' + list.map(q=>q.id+':'+q.label+':'+(q.lockedReason||'')).join(',');
  if(sig === lastQualitySig) return;
  lastQualitySig = sig;
  box.innerHTML = '';
  if(list.length >= 2){
    list.forEach(q=>{
      const b = document.createElement('button');
      b.className = 'chip' + (q.id === activeQualityId ? ' active' : '');
      if(q.lockedReason){
        b.disabled = true;
        b.style.opacity = '0.5';
        b.textContent = (q.label || q.id) + ' · ' + q.lockedReason;
      } else {
        b.textContent = q.label || q.id;
        b.onclick = ()=> cmd('select_quality', q.id);
      }
      box.appendChild(b);
    });
  } else {
    const pill = document.createElement('span');
    pill.className = 'chip active';
    pill.style.cursor = 'default';
    pill.textContent = badgeText;
    box.appendChild(pill);
  }
}

function setAspectRatioRemote(mode){
  markGroup('grpAspectRatio', mode);
  cmd('aspect_ratio', mode);
}

function toggleSingleLoopRemote(enabled){
  cmd('single_loop', enabled ? '1' : '0');
}

function renderEpisodes(episodes, activeIdx){
  const card = el('episodesCard'), meta = el('epMeta'), ranges = el('epRanges'), grid = el('epGrid');
  if(!episodes || !episodes.length){
    card.style.display = 'none';
    lastEpSig = '';
    return;
  }
  card.style.display = 'flex';
  const curIdx = Number.isInteger(activeIdx) ? activeIdx : 0;
  meta.textContent = '第 ' + (curIdx + 1) + ' / ' + episodes.length + ' 集';
  const pageCount = Math.ceil(episodes.length / EP_PAGE_SIZE);
  const activePage = Math.max(0, Math.min(pageCount - 1, Math.floor(curIdx / EP_PAGE_SIZE)));
  if(selectedEpPage < 0 || selectedEpPage >= pageCount) selectedEpPage = activePage;

  const sig = episodes.length + ':' + curIdx + ':' + selectedEpPage + ':' + episodes.map(e=>e.index+':'+e.title).join('|');
  if(sig === lastEpSig) return;
  lastEpSig = sig;

  ranges.innerHTML = '';
  if(pageCount > 1){
    ranges.style.display = 'flex';
    for(let p=0; p<pageCount; p++){
      const start = p * EP_PAGE_SIZE + 1;
      const end = Math.min(episodes.length, (p + 1) * EP_PAGE_SIZE);
      const b = document.createElement('button');
      b.className = 'chip' + (p === selectedEpPage ? ' active' : '');
      b.textContent = start + '–' + end;
      b.onclick = ()=>{ selectedEpPage = p; lastEpSig = ''; renderEpisodes(episodes, curIdx); };
      ranges.appendChild(b);
    }
  } else {
    ranges.style.display = 'none';
  }

  grid.innerHTML = '';
  const slice = episodes.slice(selectedEpPage * EP_PAGE_SIZE, (selectedEpPage + 1) * EP_PAGE_SIZE);
  slice.forEach(ep=>{
    const b = document.createElement('button');
    b.className = 'ep-btn' + (ep.index === curIdx ? ' active' : '');
    b.textContent = ep.title || ('第 ' + (ep.index + 1) + ' 集');
    b.title = b.textContent;
    b.onclick = ()=> cmd('episode_select', ep.index);
    grid.appendChild(b);
  });
}

function renderTracks(audioTracks, activeAudioId, subtitleTracks, activeSubId){
  const card = el('tracksCard'), audBox = el('audioTrackChips'), subBox = el('subtitleTrackChips');
  const auds = audioTracks || [], subs = subtitleTracks || [];
  if(!auds.length && !subs.length){
    card.style.display = 'none';
    lastTrackSig = '';
    return;
  }
  card.style.display = 'flex';
  const sig = activeAudioId + '|' + activeSubId + '|' +
    auds.map(t=>t.id+':'+t.label).join(',') + '||' +
    subs.map(t=>t.id+':'+t.label).join(',');
  if(sig === lastTrackSig) return;
  lastTrackSig = sig;

  audBox.innerHTML = '';
  if(!auds.length){
    audBox.innerHTML = '<span class="empty-note">当前无可选音轨</span>';
  } else {
    auds.forEach(t=>{
      const b = document.createElement('button');
      b.className = 'chip' + (t.id === activeAudioId ? ' active' : '');
      b.textContent = t.label || t.id;
      b.onclick = ()=> cmd('select_audio', t.id);
      audBox.appendChild(b);
    });
  }

  subBox.innerHTML = '';
  const offBtn = document.createElement('button');
  offBtn.className = 'chip' + (!activeSubId ? ' active' : '');
  offBtn.textContent = '关闭字幕';
  offBtn.onclick = ()=> cmd('select_subtitle', '');
  subBox.appendChild(offBtn);
  subs.forEach(t=>{
    const b = document.createElement('button');
    b.className = 'chip' + (t.id === activeSubId ? ' active' : '');
    b.textContent = t.label || t.id;
    b.onclick = ()=> cmd('select_subtitle', t.id);
    subBox.appendChild(b);
  });
}

// Discover & Push-to-Headset
let catalogSources = [];
let discoverSort = '';
let discoverFilters = {};

async function loadCatalogSources(){
  try{
    const d = await api('/api/sources');
    if(!d.ok) return;
    catalogSources = d.sources || [];
    const sel = el('selDiscoverSource');
    const prev = sel.value;
    sel.innerHTML = '<option value="all">全部可搜源（合并库 + 插件）</option>' +
      catalogSources.map(s=>'<option value="'+escAttr(s.sourceId)+'">'+escHtml(s.name)+' ('+escHtml(s.kind)+')</option>').join('');
    if(prev && (prev === 'all' || catalogSources.some(s=>s.sourceId===prev))) sel.value = prev;
    renderDiscoverFilters();
  }catch(_){}
}

function escHtml(s){
  return String(s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
}
function escAttr(s){ return escHtml(s); }

function onDiscoverSourceChanged(){
  discoverSort = '';
  discoverFilters = {};
  renderDiscoverFilters();
}

function renderDiscoverFilters(){
  const sid = el('selDiscoverSource').value;
  const src = catalogSources.find(s=>s.sourceId === sid);
  const box = el('discoverFilterBox');
  const pushBrowseBtn = el('btnPushBrowse');
  if(!src || !src.hasFilters || !src.filtersSpec){
    box.style.display = 'none';
    box.innerHTML = '';
    pushBrowseBtn.style.display = (sid && sid !== 'all' && sid !== '__library__') ? '' : 'none';
    return;
  }
  pushBrowseBtn.style.display = '';
  const spec = src.filtersSpec;
  box.style.display = 'flex';
  box.innerHTML = '';

  if(spec.sorts && spec.sorts.length){
    const row = document.createElement('div');
    row.className = 'field';
    const lbl = document.createElement('span');
    lbl.style.cssText = 'font-size:12px;color:var(--muted);';
    lbl.textContent = '排序方式';
    const s = document.createElement('select');
    s.id = 'selDiscoverSort';
    spec.sorts.forEach(o=>{
      const opt = document.createElement('option');
      opt.value = o.value; opt.textContent = o.label;
      s.appendChild(opt);
    });
    if(discoverSort) s.value = discoverSort;
    else if(spec.defaultSort) { s.value = spec.defaultSort; discoverSort = spec.defaultSort; }
    s.onchange = ()=>{ discoverSort = s.value; };
    row.appendChild(lbl); row.appendChild(s);
    box.appendChild(row);
  }

  (spec.filters || []).forEach(g=>{
    const wrap = document.createElement('div');
    wrap.className = 'field';
    const hdr = document.createElement('div');
    hdr.className = 'field-hdr';
    hdr.innerHTML = '<span style="font-size:12px;color:var(--muted);">'+escHtml(g.label)+'</span>';
    wrap.appendChild(hdr);

    if(g.kind === 'toggle'){
      const onVal = g.onValue || '1';
      const chipRow = document.createElement('div');
      chipRow.className = 'chip-wrap';
      const c = document.createElement('button');
      const active = discoverFilters[g.key] === onVal;
      c.className = 'chip' + (active ? ' active' : '');
      c.textContent = active ? (g.label + '：已开启') : g.label;
      c.onclick = ()=>{
        if(discoverFilters[g.key] === onVal) delete discoverFilters[g.key];
        else discoverFilters[g.key] = onVal;
        renderDiscoverFilters();
      };
      chipRow.appendChild(c);
      wrap.appendChild(chipRow);
      box.appendChild(wrap);
      return;
    }

    if(g.pairedToggle && g.pairedToggle.key){
      const pt = g.pairedToggle;
      const ptOn = pt.onValue || '1';
      const ptRow = document.createElement('div');
      ptRow.className = 'chip-wrap';
      ptRow.style.marginBottom = '6px';
      const ptBtn = document.createElement('button');
      const ptActive = discoverFilters[pt.key] === ptOn;
      ptBtn.className = 'chip' + (ptActive ? ' active' : '');
      ptBtn.textContent = pt.label || pt.key;
      ptBtn.onclick = ()=>{
        if(discoverFilters[pt.key] === ptOn) delete discoverFilters[pt.key];
        else discoverFilters[pt.key] = ptOn;
        renderDiscoverFilters();
      };
      ptRow.appendChild(ptBtn);
      wrap.appendChild(ptRow);
    }

    const opts = (g.sections && g.sections.length)
      ? g.sections.flatMap(sec=>sec.options || [])
      : (g.options || []);

    if(g.yearRange && !opts.length){
      const sel = document.createElement('select');
      const emptyOpt = document.createElement('option');
      emptyOpt.value = ''; emptyOpt.textContent = '全部年份';
      sel.appendChild(emptyOpt);
      for(let y = g.yearRange.max; y >= g.yearRange.min; y--){
        const opt = document.createElement('option');
        opt.value = String(y); opt.textContent = String(y);
        sel.appendChild(opt);
      }
      if(typeof discoverFilters[g.key] === 'string') sel.value = discoverFilters[g.key];
      sel.onchange = ()=>{
        if(sel.value) discoverFilters[g.key] = sel.value;
        else delete discoverFilters[g.key];
      };
      wrap.appendChild(sel);
      box.appendChild(wrap);
      return;
    }

    const chipRow = document.createElement('div');
    chipRow.className = 'chip-wrap';
    opts.slice(0, 24).forEach(opt=>{
      const c = document.createElement('button');
      const isMulti = g.kind === 'multi';
      const cur = discoverFilters[g.key];
      const active = isMulti ? (Array.isArray(cur) && cur.includes(opt.value)) : (cur === opt.value);
      c.className = 'chip' + (active ? ' active' : '');
      c.textContent = opt.label;
      c.onclick = ()=>{
        if(isMulti){
          const prevArr = Array.isArray(discoverFilters[g.key]) ? [...discoverFilters[g.key]] : [];
          const idx = prevArr.indexOf(opt.value);
          if(idx >= 0) prevArr.splice(idx, 1); else prevArr.push(opt.value);
          if(prevArr.length) discoverFilters[g.key] = prevArr; else delete discoverFilters[g.key];
        } else {
          if(discoverFilters[g.key] === opt.value) delete discoverFilters[g.key];
          else discoverFilters[g.key] = opt.value;
        }
        renderDiscoverFilters();
      };
      chipRow.appendChild(c);
    });
    wrap.appendChild(chipRow);
    box.appendChild(wrap);
  });

  const actionRow = document.createElement('div');
  actionRow.className = 'row';
  const browseBtn = document.createElement('button');
  browseBtn.className = 'btn sm primary';
  browseBtn.textContent = '按筛选浏览';
  browseBtn.onclick = ()=> runDiscoverSearch(true);
  const resetBtn = document.createElement('button');
  resetBtn.className = 'btn sm';
  resetBtn.textContent = '清空筛选';
  resetBtn.onclick = ()=>{ discoverFilters = {}; discoverSort = spec.defaultSort || ''; renderDiscoverFilters(); };
  actionRow.appendChild(browseBtn);
  actionRow.appendChild(resetBtn);
  box.appendChild(actionRow);
}

async function runDiscoverSearch(allowEmptyQuery=false){
  const q = el('inpDiscoverQuery').value.trim();
  const sid = el('selDiscoverSource').value;
  if(!q && (!allowEmptyQuery || !sid || sid === 'all' || sid === '__library__')){
    showToast('请输入搜索关键词，或选定插件源后按筛选浏览');
    return;
  }
  const statusEl = el('discoverStatus');
  statusEl.textContent = '搜索中…';
  try{
    const payload = {
      query: q,
      sourceId: sid === 'all' ? '' : sid,
      sort: discoverSort || undefined,
      filters: Object.keys(discoverFilters).length ? discoverFilters : undefined,
    };
    const res = await api('/api/search',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
    if(!res.ok){
      statusEl.textContent = res.error || '搜索失败';
      return;
    }
    renderDiscoverResults(res.items || [], res.total || 0);
  }catch(_){
    statusEl.textContent = '搜索失败，请检查头显连接';
  }
}

function renderDiscoverResults(items, total){
  const statusEl = el('discoverStatus');
  const box = el('discoverResults');
  statusEl.textContent = items.length ? ('找到 ' + items.length + ' 条结果') : '没有找到匹配影片';
  box.innerHTML = '';
  if(!items.length){
    box.innerHTML = '<div class="empty-note">换个关键词，或切换播放源试试。</div>';
    return;
  }
  items.forEach(item=>{
    const card = document.createElement('div');
    card.className = 'res-card';
    const head = document.createElement('div');
    head.className = 'res-head';
    head.innerHTML = '<div style="min-width:0;"><div class="res-title">'+escHtml(item.title)+'</div>' +
      '<div class="res-sub">'+escHtml(item.subtitle || item.kind || '')+'</div></div>' +
      '<span class="pill">'+escHtml(item.sourceName || item.sourceId)+'</span>';
    card.appendChild(head);

    const acts = document.createElement('div');
    acts.className = 'res-actions';
    if(item.isPlayable){
      const playBtn = document.createElement('button');
      playBtn.className = 'btn sm primary';
      playBtn.textContent = '头显直播';
      playBtn.onclick = ()=> openOnHeadset({
        target: 'play_source_item',
        sourceId: item.sourceId,
        itemId: item.itemId,
        title: item.title,
        parentId: item.parentId || undefined,
      });
      acts.appendChild(playBtn);
    }
    const detailBtn = document.createElement('button');
    detailBtn.className = 'btn sm' + (!item.isPlayable ? ' primary' : '');
    detailBtn.textContent = '头显看详情';
    detailBtn.onclick = ()=>{
      if(item.titleKey){
        openOnHeadset({ target: 'library_title', titleKey: item.titleKey });
      } else {
        openOnHeadset({ target: 'source_item_detail', sourceId: item.sourceId, itemId: item.itemId, title: item.title });
      }
    };
    acts.appendChild(detailBtn);
    card.appendChild(acts);
    box.appendChild(card);
  });
}

async function pushSearchToHeadset(){
  const q = el('inpDiscoverQuery').value.trim();
  const sid = el('selDiscoverSource').value;
  if(!q && !Object.keys(discoverFilters).length){
    showToast('请先输入搜索词');
    return;
  }
  await openOnHeadset({
    target: 'global_search',
    query: q,
    targetSourceId: sid === 'all' ? undefined : sid,
    sort: discoverSort || undefined,
    filters: Object.keys(discoverFilters).length ? discoverFilters : undefined,
  });
}

async function pushBrowseToHeadset(){
  const sid = el('selDiscoverSource').value;
  if(!sid || sid === 'all' || sid === '__library__') return;
  const src = catalogSources.find(s=>s.sourceId === sid);
  await openOnHeadset({
    target: 'source_browse',
    sourceId: sid,
    title: src ? src.name : sid,
    query: el('inpDiscoverQuery').value.trim(),
    sort: discoverSort || undefined,
    filters: Object.keys(discoverFilters).length ? discoverFilters : undefined,
  });
}

async function openOnHeadset(payload){
  try{
    const j = await api('/api/open',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
    showToast(j.message || (j.ok ? '已推送至头显' : (j.error || '推送失败')));
  }catch(_){}
}

// Settings live sync & Hardware-agnostic Remote GPU Discovery
let cfgPatchTimer = null, pendingPatch = {};
let lastSettingsSnapshot = null;

function patchCfg(obj, immediate=false){
  Object.assign(pendingPatch, obj);
  const flush = async ()=>{
    const body = {...pendingPatch}; pendingPatch = {};
    try{
      const j = await api('/api/settings',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
      if(immediate && j.message) showToast(j.message);
      loadSettings(true);
    }catch(_){}
  };
  clearTimeout(cfgPatchTimer);
  if(immediate) flush(); else cfgPatchTimer = setTimeout(flush, 95);
}

function setDepthPreset(m){
  el('rngDepthMult').value = Math.round(multToU(m)*1000);
  el('valDepthMult').textContent = fmtMult(m);
  syncDepthHighlights(m);
  patchCfg({depthMultiplier: m}, true);
}
el('rngDepthMult').oninput = function(){
  const m = uToMult(this.value / 1000);
  el('valDepthMult').textContent = fmtMult(m);
  syncDepthHighlights(m);
  patchCfg({depthMultiplier: m});
};
el('rngPopout').oninput = function(){
  const v = this.value / 100;
  el('valPopout').textContent = fmtPopout(v);
  patchCfg({popoutOffset: v});
};
el('rngBtDelay').oninput = function(){ el('valBtDelay').textContent = this.value+' ms'; patchCfg({btDelayMs:Number(this.value)}); };
function setBtDelay(ms){
  const v = Math.max(-500, Math.min(500, Math.round(ms)));
  el('rngBtDelay').value = v;
  el('valBtDelay').textContent = v+' ms';
  patchCfg({btDelayMs: v}, true);
}
function stepBtDelay(delta){
  setBtDelay(Number(el('rngBtDelay').value || 0) + delta);
}
el('rngDist').oninput = function(){ const d=(this.value/10).toFixed(1); el('valDist').textContent=d+' m'; patchCfg({screenDistM:Number(d)}); };
el('rngFov').oninput = function(){ el('valFov').textContent=this.value+'°'; patchCfg({screenFovDeg:Number(this.value)}); };
el('rngCurve').oninput = function(){ el('valCurve').textContent=this.value+'%'; patchCfg({screenCurvaturePct:Number(this.value)}); };
el('rngIpd').oninput = function(){ const v=(this.value/10).toFixed(1); el('valIpd').textContent=v+' mm'; patchCfg({ipdOffsetMm:Number(v)}); };
el('rngAmbiLvl').oninput = function(){ el('valAmbiLvl').textContent=this.value+'%'; patchCfg({ambilightLevel:Number(this.value)}); };
el('rngDmOp').oninput = function(){ el('valDmOp').textContent=this.value+'%'; patchCfg({danmakuOpacityPct:Number(this.value)}); };
el('rngDmFloat').oninput = function(){ el('valDmFloat').textContent=this.value+'%'; patchCfg({floatAuto:false,floatPct:Number(this.value)}); };
el('rngSubOff').oninput = function(){ const s=(this.value/1000).toFixed(1); el('valSubOff').textContent=(s>0?'+':'')+s+' s'; patchCfg({subtitleOffsetMs:Number(this.value)}); };

function markGroup(id, val){
  const g = el(id); if(!g) return;
  g.querySelectorAll('button').forEach(b=>b.classList.toggle('active', b.dataset.v === val));
}

const VSR_MODE_LABELS = {
  off: '关闭',
  auto: '自动',
  fast: '极速 UltraCompact',
  live_action: '真人 SPAN',
  anime: '2D 番剧 SPAN',
  cg: '3D 动画 Compact',
};

function syncEnhanceControls(vsrMode, vfiMode, sgsrOn, meta){
  const normVsr = vsrMode || 'off';
  const vfiOn = vfiMode === 'rife_2x';
  const sgsr = !!sgsrOn;
  markGroup('grpRemoteVsr', normVsr);
  markGroup('grpQuickVsr', normVsr);
  const readySuffix = meta && meta.remoteVsrReady ? ' · 就绪' : '';
  const vsrText = (VSR_MODE_LABELS[normVsr] || normVsr) + readySuffix;
  if(el('valRemoteVsr')) el('valRemoteVsr').textContent = vsrText;
  if(el('valQuickVsr')) el('valQuickVsr').textContent = vsrText;
  if(el('chkOffloadVfi')) el('chkOffloadVfi').checked = vfiOn;
  if(el('chkQuickVfi')) el('chkQuickVfi').checked = vfiOn;
  if(el('chk4kFusion')) el('chk4kFusion').checked = sgsr;
  if(el('chkQuickSgsr')) el('chkQuickSgsr').checked = sgsr;
  const qBadge = el('quickEnhanceBadge');
  if(qBadge && meta){
    qBadge.classList.remove('ok','warn','danger');
    const isRemote = meta.renderEngine && meta.renderEngine !== 'local';
    if(isRemote && meta.remoteReachable){
      qBadge.textContent = (meta.remoteGpuName || '远程 GPU') + ' · 在线';
      qBadge.classList.add('ok');
    } else if(isRemote){
      qBadge.textContent = meta.remoteConfigured ? '远程主机不可达' : '未配置远程主机';
      qBadge.classList.add(meta.remoteConfigured ? 'danger' : 'warn');
    } else if(meta.remoteReachable){
      qBadge.textContent = '头显本地 · 远端就绪';
      qBadge.classList.add('ok');
    } else {
      qBadge.textContent = '头显本地';
    }
  }
}

function currentEnhanceValues(){
  const s = lastSettingsSnapshot || {};
  const activeVsrBtn = el('grpQuickVsr') && el('grpQuickVsr').querySelector('button.active');
  const vsr = s.offloadVsrMode || (activeVsrBtn ? activeVsrBtn.dataset.v : 'off');
  const vfi = s.offloadVfiMode || (el('chkQuickVfi') && el('chkQuickVfi').checked ? 'rife_2x' : 'off');
  const sgsr = typeof s.proxy4kFusion === 'boolean' ? s.proxy4kFusion : (el('chkQuickSgsr') ? el('chkQuickSgsr').checked : true);
  return { vsr, vfi, sgsr, meta: s };
}

function setQuickVsr(mode){
  const cur = currentEnhanceValues();
  if(lastSettingsSnapshot) lastSettingsSnapshot.offloadVsrMode = mode;
  syncEnhanceControls(mode, cur.vfi, cur.sgsr, cur.meta);
  patchCfg({offloadVsrMode: mode}, true);
}

function setQuickVfi(enabled){
  const cur = currentEnhanceValues();
  const nextVfi = enabled ? 'rife_2x' : 'off';
  if(lastSettingsSnapshot) lastSettingsSnapshot.offloadVfiMode = nextVfi;
  syncEnhanceControls(cur.vsr, nextVfi, cur.sgsr, cur.meta);
  patchCfg({offloadVfiMode: nextVfi}, true);
}

function setQuickSgsr(enabled){
  const cur = currentEnhanceValues();
  if(lastSettingsSnapshot) lastSettingsSnapshot.proxy4kFusion = !!enabled;
  syncEnhanceControls(cur.vsr, cur.vfi, !!enabled, cur.meta);
  patchCfg({proxy4kFusion: !!enabled}, true);
}

function renderRemoteGpuSection(s){
  const grp = el('grpEngine');
  const badge = el('gpuBadge');
  const statusEl = el('remoteProbeStatus');
  const engines = Array.isArray(s.remoteEngines) ? s.remoteEngines : [];
  const activeEngine = s.renderEngine || 'local';

  grp.innerHTML = '';
  const localBtn = document.createElement('button');
  localBtn.className = 'btn sm engine-btn' + (activeEngine === 'local' ? ' active' : '');
  localBtn.dataset.v = 'local';
  localBtn.innerHTML = '<span>头显本地</span><span class="engine-sub">免主机</span>';
  localBtn.onclick = ()=> patchCfg({renderEngine:'local'}, true);
  grp.appendChild(localBtn);

  engines.forEach(eng=>{
    const b = document.createElement('button');
    b.className = 'btn sm engine-btn' + (activeEngine === eng.id ? ' active' : '');
    b.dataset.v = eng.id;
    const lbl = document.createElement('span');
    lbl.textContent = eng.label || eng.wireId;
    const sub = document.createElement('span');
    sub.className = 'engine-sub';
    sub.textContent = eng.ready ? '已就绪' : '未就绪';
    b.appendChild(lbl);
    b.appendChild(sub);
    b.onclick = ()=> patchCfg({renderEngine: eng.id}, true);
    grp.appendChild(b);
  });

  if(badge){
    badge.classList.remove('ok','warn','danger');
    if(activeEngine === 'local'){
      badge.textContent = s.remoteReachable && s.remoteGpuName ? ('本地 · 远端可用 ' + s.remoteGpuName) : '头显本地';
      if(s.remoteReachable) badge.classList.add('ok');
    } else if(s.remoteReachable){
      badge.textContent = (s.remoteGpuName || '远程 GPU') + ' · 已就绪';
      badge.classList.add('ok');
    } else if(!s.remoteConfigured){
      badge.textContent = '未配置远程主机';
      badge.classList.add('warn');
    } else {
      badge.textContent = '远程主机不可用';
      badge.classList.add('danger');
    }
  }

  if(statusEl){
    statusEl.classList.remove('ok','err');
    if(!s.remoteConfigured){
      statusEl.textContent = '未配置远程 GPU 主机，当前仅使用头显本地渲染。';
    } else if(s.remoteReachable){
      const readyCount = engines.filter(e=>e.ready).length;
      const gpuLabel = s.remoteGpuName ? ('显卡：' + s.remoteGpuName + ' · ') : '';
      statusEl.textContent = '远程主机在线 · ' + gpuLabel + '可用引擎 ' + readyCount + ' / ' + engines.length;
      statusEl.classList.add('ok');
    } else if(s.remoteError === 'probing'){
      statusEl.textContent = '正在后台探测远程 GPU 主机状态…';
    } else if(s.remoteError === 'auth_required'){
      statusEl.textContent = '远程主机需要鉴权令牌，请填写正确访问令牌后点击测试连接。';
      statusEl.classList.add('err');
    } else {
      statusEl.textContent = '远程主机暂不可达（' + (s.remoteError || '连接失败') + '），播放时将自动保持本地安全回退。';
      statusEl.classList.add('err');
    }
  }

  const tokInput = el('inpOffloadToken');
  const clrBtn = el('btnClearToken');
  if(tokInput){
    tokInput.placeholder = s.offloadTokenSet ? '已保存访问令牌（留空保持不变）' : '可选，留空表示无鉴权';
  }
  if(clrBtn){
    clrBtn.style.display = s.offloadTokenSet ? '' : 'none';
  }
}

async function saveRemoteHostSettings(){
  const host = el('inpOffloadHost').value.trim();
  const tok = el('inpOffloadToken').value.trim();
  const payload = { offloadHost: host };
  if(tok) payload.offloadToken = tok;
  await patchCfg(payload, true);
  el('inpOffloadToken').value = '';
  if(host){
    setTimeout(()=>probeRemoteHost(), 150);
  }
}

async function clearRemoteToken(){
  await patchCfg({ clearOffloadToken: true }, true);
  el('inpOffloadToken').value = '';
  showToast('已清除远程访问令牌');
}

async function probeRemoteHost(){
  const btn = el('btnProbeRemote');
  const statusEl = el('remoteProbeStatus');
  const host = el('inpOffloadHost').value.trim();
  const tok = el('inpOffloadToken').value.trim();
  if(btn) btn.disabled = true;
  if(statusEl){
    statusEl.classList.remove('ok','err');
    statusEl.textContent = '正在探测远程 GPU 主机…';
  }
  try{
    const body = { offloadHost: host };
    if(tok) body.offloadToken = tok;
    const r = await api('/api/remote/probe',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
    const merged = {
      ...(lastSettingsSnapshot || {}),
      remoteConfigured: !!r.configured,
      remoteReachable: !!r.reachable,
      remoteGpuName: r.gpuName || null,
      remoteDefaultEngine: r.defaultEngine || null,
      remoteEngines: r.engines || [],
      remoteVsrReady: !!r.vsrReady,
      remoteVfiReady: !!r.vfiReady,
      remoteError: r.error || null,
    };
    lastSettingsSnapshot = merged;
    renderRemoteGpuSection(merged);
    const cur = currentEnhanceValues();
    syncEnhanceControls(cur.vsr, cur.vfi, cur.sgsr, merged);
    showToast(r.reachable ? ('已连接：' + (r.gpuName || '远程 GPU')) : ('连接失败：' + (r.error || '不可达')));
  }catch(_){
    if(statusEl){
      statusEl.classList.add('err');
      statusEl.textContent = '探测请求失败，请检查头显与局域网连接。';
    }
  }finally{
    if(btn) btn.disabled = false;
  }
}

async function loadSettings(quiet=false){
  try{
    const s = await api('/api/settings');
    if(!s.ok) return;
    lastSettingsSnapshot = s;
    el('rngDepthMult').value = Math.round(multToU(s.depthMultiplier)*1000);
    el('valDepthMult').textContent = fmtMult(s.depthMultiplier);
    syncDepthHighlights(s.depthMultiplier);
    el('rngPopout').value = Math.round(s.popoutOffset*100);
    el('valPopout').textContent = fmtPopout(s.popoutOffset);
    markGroup('grpStereoFmt', s.stereoFormat);
    if(document.activeElement !== el('inpOffloadHost')){
      el('inpOffloadHost').value = s.offloadHost || '';
    }
    renderRemoteGpuSection(s);
    syncEnhanceControls(s.offloadVsrMode || 'off', s.offloadVfiMode || 'off', !!s.proxy4kFusion, s);
    el('chkOffloadInpaint').checked = !!s.offloadInpaint;
    el('rngBtDelay').value = s.btDelayMs || 0; el('valBtDelay').textContent = (s.btDelayMs||0)+' ms';
    markGroup('grpEnv', s.environment);
    el('rngDist').value = Math.round((s.screenDistM||3)*10); el('valDist').textContent = (s.screenDistM||3).toFixed(1)+' m';
    el('rngFov').value = Math.round(s.screenFovDeg||50); el('valFov').textContent = Math.round(s.screenFovDeg||50)+'°';
    el('rngCurve').value = s.screenCurvaturePct||0; el('valCurve').textContent = (s.screenCurvaturePct||0)+'%';
    el('rngIpd').value = Math.round((s.ipdOffsetMm||0)*10); el('valIpd').textContent = (s.ipdOffsetMm||0).toFixed(1)+' mm';
    el('chkAmbi').checked = !!s.ambilight;
    el('rngAmbiLvl').value = s.ambilightLevel||50; el('valAmbiLvl').textContent = (s.ambilightLevel||50)+'%';
    el('chkDmOn').checked = !!s.danmakuOn;
    el('selDmPos').value = s.danmakuPosition || 'ABOVE';
    el('selDmArea').value = s.danmakuArea || 'HALF';
    el('selDmSize').value = s.danmakuSize || 'MEDIUM';
    el('selDmSpeed').value = s.danmakuSpeed || 'NORMAL';
    el('rngDmOp').value = s.danmakuOpacityPct || 80; el('valDmOp').textContent = (s.danmakuOpacityPct||80)+'%';
    el('rngDmFloat').value = s.floatPct || 35; el('valDmFloat').textContent = (s.floatPct||35)+'%';
    el('chkDmMerge').checked = !!s.danmakuMergeDuplicates;
    el('selSubSize').value = s.subtitleTextSize || 'MEDIUM';
    el('selSubPos').value = s.subtitlePosition || 'BELOW';
    el('rngSubOff').value = s.subtitleOffsetMs || 0;
    const so = ((s.subtitleOffsetMs||0)/1000).toFixed(1);
    el('valSubOff').textContent = (so>0?'+':'')+so+' s';
  }catch(_){}
}

// Dynamic Media Sources CRUD + Interactive QR/DEVICE Auth
let pluginCatalog = [], pluginInstances = [], editingInstanceId = '';
let activeAuthOpId = '', activeAuthParams = null, authPollTimer = null, authCountdownTimer = null, authRemainingSec = 0;

function setFormNotice(text, kind='info'){
  const n = el('sourceFormNotice');
  if(!n) return;
  if(!text){ n.className = 'form-notice'; n.textContent = ''; return; }
  n.className = 'form-notice show ' + kind;
  n.textContent = text;
}

function authBadgeMeta(inst, plugin){
  const st = String(inst.authState || '').toUpperCase();
  const mode = String(inst.authMode || (plugin && plugin.auth) || 'none').toLowerCase();
  if(st === 'AUTHENTICATED'){
    const who = inst.authUserName ? (' · ' + inst.authUserName) : '';
    return { text: '已登录' + who, cls: 'pill ok' };
  }
  if(mode === 'none' || st === 'NONE' || st === 'READY'){
    const who = inst.authUserName ? (' · ' + inst.authUserName) : '';
    return { text: '就绪' + who, cls: 'pill ok' };
  }
  if(st === 'NEEDS_AUTH'){
    return { text: mode === 'qr' ? '待扫码登录' : (mode === 'device' ? '待设备码授权' : '待登录'), cls: 'pill warn' };
  }
  return { text: st || '鉴权失效', cls: 'pill danger' };
}

function updateSourceFormControls(){
  const pid = el('selPluginType').value;
  const p = pluginCatalog.find(x=>x.id===pid);
  const saveBtn = el('btnSaveSource');
  const qrBtn = el('btnFormQrAuth');
  const cancelBtn = el('btnCancelEdit');
  const isEdit = !!editingInstanceId;
  const isInteractive = p && (p.auth === 'qr' || p.auth === 'device');

  el('selPluginType').disabled = isEdit;
  if(cancelBtn) cancelBtn.style.display = isEdit ? '' : 'none';

  if(isInteractive){
    if(isEdit){
      saveBtn.textContent = '保存配置';
      qrBtn.style.display = '';
      qrBtn.textContent = p.auth === 'qr' ? '重新扫码' : '重新授权';
    } else {
      saveBtn.textContent = p.auth === 'qr' ? '扫码登录并添加' : '设备码授权并添加';
      qrBtn.style.display = 'none';
    }
  } else {
    saveBtn.textContent = isEdit ? '保存并验证修改' : '保存并验证';
    qrBtn.style.display = 'none';
  }
}

function enterEditMode(inst, autoRedirected=false){
  editingInstanceId = inst.instanceId;
  el('formTitle').textContent = '正在编辑：' + inst.displayName;
  el('selPluginType').value = inst.pluginId;
  el('inpInstName').value = inst.displayName;
  renderPluginFields(inst.config || {});
  updateSourceFormControls();
  if(autoRedirected){
    setFormNotice('该片源仅支持单实例，已自动切换为编辑现有配置。', 'info');
  } else {
    setFormNotice('', 'info');
  }
  const card = el('sourceFormCard');
  if(card && card.scrollIntoView){
    card.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }
}

function onPluginTypeChanged(){
  if(editingInstanceId) return;
  setFormNotice('', 'info');
  const pid = el('selPluginType').value;
  const p = pluginCatalog.find(x=>x.id===pid);
  if(p && p.multiInstance === false){
    const existing = pluginInstances.find(x=>x.pluginId === pid);
    if(existing){
      enterEditMode(existing, true);
      return;
    }
  }
  renderPluginFields({});
  updateSourceFormControls();
}

async function loadPlugins(){
  try{
    const d = await api('/api/plugins');
    if(!d.ok) return;
    pluginCatalog = d.plugins || [];
    pluginInstances = d.instances || [];
    const sel = el('selPluginType');
    const prev = sel.value;
    sel.innerHTML = pluginCatalog.map(p=>{
      const singleExist = p.multiInstance === false && pluginInstances.some(x=>x.pluginId === p.id);
      const suffix = singleExist ? ' · 已添加（点此编辑）' : '';
      return '<option value="'+escAttr(p.id)+'">'+escHtml(p.name)+suffix+'</option>';
    }).join('');
    if(editingInstanceId){
      const curInst = pluginInstances.find(x=>x.instanceId === editingInstanceId);
      if(curInst){
        sel.value = curInst.pluginId;
      } else {
        resetPluginForm();
      }
    } else if(prev && pluginCatalog.some(p=>p.id===prev)){
      sel.value = prev;
    } else {
      const firstAddable = pluginCatalog.find(p=>!(p.multiInstance === false && pluginInstances.some(x=>x.pluginId === p.id)));
      if(firstAddable) sel.value = firstAddable.id;
    }
    if(!editingInstanceId){
      renderPluginFields({});
      updateSourceFormControls();
    }

    const list = el('instList');
    if(!pluginInstances.length){
      list.innerHTML = '<div class="empty-note">暂无已配置播放源，在右侧选择类型新增或扫码登录。</div>';
      return;
    }
    list.innerHTML = '';
    pluginInstances.forEach(inst=>{
      const p = pluginCatalog.find(x=>x.id===inst.pluginId);
      const mode = String(inst.authMode || (p && p.auth) || 'none').toLowerCase();
      const isInteractive = mode === 'qr' || mode === 'device';
      const isAuthed = String(inst.authState || '').toUpperCase() === 'AUTHENTICATED';
      const badge = authBadgeMeta(inst, p);

      const div = document.createElement('div');
      div.className = 'inst-card';

      const top = document.createElement('div');
      top.className = 'inst-top';
      const meta = document.createElement('div');
      meta.className = 'inst-meta';
      const nameEl = document.createElement('div');
      nameEl.className = 'inst-name';
      nameEl.textContent = inst.displayName;
      const subEl = document.createElement('div');
      subEl.className = 'inst-sub';
      subEl.textContent = p ? p.name : inst.pluginId;
      meta.appendChild(nameEl);
      meta.appendChild(subEl);

      const pill = document.createElement('span');
      pill.className = badge.cls;
      pill.textContent = badge.text;
      top.appendChild(meta);
      top.appendChild(pill);
      div.appendChild(top);

      const acts = document.createElement('div');
      acts.className = 'inst-actions';

      if(isInteractive){
        const authBtn = document.createElement('button');
        authBtn.className = 'btn sm' + (!isAuthed ? ' primary' : '');
        authBtn.textContent = isAuthed ? (mode === 'qr' ? '重新扫码' : '重新授权') : (mode === 'qr' ? '扫码登录' : '设备码授权');
        authBtn.onclick = ()=> startInteractiveAuth({
          pluginId: inst.pluginId,
          instanceId: inst.instanceId,
          displayName: inst.displayName,
          config: inst.config || {},
        });
        acts.appendChild(authBtn);
      }

      const editBtn = document.createElement('button');
      editBtn.className = 'btn sm';
      editBtn.textContent = '编辑';
      editBtn.onclick = ()=> enterEditMode(inst, false);
      acts.appendChild(editBtn);

      if(isInteractive && isAuthed){
        const logoutBtn = document.createElement('button');
        logoutBtn.className = 'btn sm';
        logoutBtn.textContent = '退出登录';
        logoutBtn.onclick = async ()=>{
          if(!confirm('确定退出「'+inst.displayName+'」当前账号？')) return;
          const j = await api('/api/plugins/auth/logout',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({instanceId:inst.instanceId})});
          showToast(j.message || j.error || (j.ok ? '已退出登录' : '退出失败'));
          await Promise.all([loadPlugins(), loadCatalogSources()]);
        };
        acts.appendChild(logoutBtn);
      }

      const delBtn = document.createElement('button');
      delBtn.className = 'btn sm danger';
      delBtn.textContent = '删除';
      delBtn.onclick = async ()=>{
        if(!confirm('确定删除「'+inst.displayName+'」？删除后将同步清理该片源索引。')) return;
        const j = await api('/api/plugins/delete',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pluginId:inst.pluginId,instanceId:inst.instanceId})});
        showToast(j.message || j.error || (j.ok ? '已删除' : '删除失败'));
        if(j.ok){
          if(editingInstanceId === inst.instanceId) resetPluginForm();
          await Promise.all([loadPlugins(), loadCatalogSources()]);
        }
      };
      acts.appendChild(delBtn);

      div.appendChild(acts);
      list.appendChild(div);
    });
  }catch(_){}
}

function renderPluginFields(prefill={}){
  const pid = el('selPluginType').value;
  const p = pluginCatalog.find(x=>x.id===pid);
  const box = el('dynamicFields'); box.innerHTML = '';
  if(!p) return;
  (p.fields || []).forEach(f=>{
    const isToggle = f.type === 'boolean' || f.type === 'toggle';
    const wrap = document.createElement('div');
    wrap.className = isToggle ? 'switch-row' : 'field';
    const lbl = document.createElement('span');
    lbl.style.cssText = isToggle ? 'font-size:13px;color:var(--text);' : 'font-size:12px;color:var(--muted);';
    lbl.textContent = f.label + (f.required ? ' *' : '');
    wrap.appendChild(lbl);
    let inp;
    const hasPrefill = Object.prototype.hasOwnProperty.call(prefill, f.key) && prefill[f.key] !== undefined && prefill[f.key] !== null;
    const rawVal = hasPrefill ? prefill[f.key] : (f.default !== undefined ? f.default : '');
    if(f.type === 'select' && f.options && f.options.length){
      inp = document.createElement('select');
      f.options.forEach(o=>{
        const opt = document.createElement('option'); opt.value=o.value; opt.textContent=o.label; inp.appendChild(opt);
      });
      inp.value = String(rawVal === '' ? f.options[0].value : rawVal);
    } else if(isToggle){
      inp = document.createElement('input');
      inp.type = 'checkbox';
      inp.checked = (rawVal === true || rawVal === 'true');
    } else {
      inp = document.createElement('input');
      inp.type = f.type === 'password' ? 'password' : (f.type === 'number' ? 'number' : (f.type === 'url' ? 'url' : 'text'));
      inp.placeholder = (f.type === 'password' && editingInstanceId) ? '留空保持原密码' : (f.placeholder || '');
      inp.value = f.type === 'password' ? '' : String(rawVal);
    }
    inp.dataset.key = f.key; inp.dataset.ftype = f.type;
    wrap.appendChild(inp); box.appendChild(wrap);
  });
}

function collectFormConfig(){
  const cfg = {};
  el('dynamicFields').querySelectorAll('[data-key]').forEach(inp=>{
    const k = inp.dataset.key, t = inp.dataset.ftype;
    if(t === 'boolean' || t === 'toggle') cfg[k] = !!inp.checked;
    else if(t === 'number') cfg[k] = inp.value === '' ? '' : Number(inp.value);
    else cfg[k] = inp.value;
  });
  return cfg;
}

function resetPluginForm(){
  editingInstanceId = '';
  el('formTitle').textContent = '新建播放源（免头显敲字）';
  el('inpInstName').value = '';
  el('selPluginType').disabled = false;
  setFormNotice('', 'info');
  renderPluginFields({});
  updateSourceFormControls();
}

async function savePluginForm(){
  const pid = el('selPluginType').value;
  const p = pluginCatalog.find(x=>x.id===pid);
  const cfg = collectFormConfig();
  const displayName = el('inpInstName').value.trim();

  if(!editingInstanceId && p && (p.auth === 'qr' || p.auth === 'device')){
    await startInteractiveAuth({ pluginId: pid, instanceId: '', displayName, config: cfg });
    return;
  }

  const btn = el('btnSaveSource');
  btn.disabled = true;
  setFormNotice('正在保存并验证连接…', 'info');
  try{
    const j = await api('/api/plugins/save',{
      method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({ pluginId: pid, instanceId: editingInstanceId, displayName, config: cfg }),
    });
    if(j.ok){
      setFormNotice('', 'info');
      showToast(j.message || '已保存并验证');
      resetPluginForm();
      await Promise.all([loadPlugins(), loadCatalogSources()]);
    } else {
      // Keep user form inputs intact on failure
      setFormNotice(j.error || j.message || '保存失败，请检查配置与网络连接', 'err');
      showToast(j.error || j.message || '保存失败');
    }
  }catch(_){
    setFormNotice('请求头显失败，请检查网络连接后重试', 'err');
  }finally{
    btn.disabled = false;
  }
}

async function startInteractiveAuthFromForm(){
  const pid = el('selPluginType').value;
  await startInteractiveAuth({
    pluginId: pid,
    instanceId: editingInstanceId,
    displayName: el('inpInstName').value.trim(),
    config: collectFormConfig(),
  });
}

function stopAuthTimers(){
  clearInterval(authPollTimer); authPollTimer = null;
  clearInterval(authCountdownTimer); authCountdownTimer = null;
}

function closeQrModalUi(){
  stopAuthTimers();
  el('qrAuthOverlay').classList.add('hide');
  el('qrSvgBox').innerHTML = '';
  el('qrSvgBox').style.display = 'none';
  el('deviceCodeBox').textContent = '';
  el('deviceCodeBox').style.display = 'none';
  el('qrAuthLink').style.display = 'none';
  el('qrAuthLink').removeAttribute('href');
}

async function startInteractiveAuth(params){
  stopAuthTimers();
  activeAuthParams = params;
  setFormNotice('正在向片源申请授权二维码…', 'info');
  try{
    const j = await api('/api/plugins/auth/start',{
      method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify(params),
    });
    if(!j.ok){
      setFormNotice(j.error || '启动授权失败', 'err');
      showToast(j.error || '启动授权失败');
      return;
    }
    setFormNotice('', 'info');
    activeAuthOpId = j.authOpId;
    authRemainingSec = Number(j.expiresInSec || 180);

    el('qrPluginLabel').textContent = (j.pluginName || j.pluginId) + (j.isReauth ? ' · 重新授权（取消保留原账号）' : ' · 新建授权');
    el('qrModalTitle').textContent = j.authMode === 'device' ? '输入设备码完成授权' : '扫码完成登录';
    el('qrHintText').textContent = j.hint || (j.authMode === 'device' ? '打开下方链接并输入设备码完成绑定。' : '使用对应 App 扫描下方二维码，或直接点击下方按钮在手机中打开授权。');

    const svgBox = el('qrSvgBox');
    if(j.qrSvg && j.qrSvg.startsWith('<svg')){
      svgBox.innerHTML = j.qrSvg;
      svgBox.style.display = 'flex';
    } else {
      svgBox.innerHTML = '';
      svgBox.style.display = 'none';
    }

    const codeBox = el('deviceCodeBox');
    if(j.authMode === 'device' && j.userCode){
      codeBox.textContent = j.userCode;
      codeBox.style.display = 'block';
    } else {
      codeBox.style.display = 'none';
    }

    const linkEl = el('qrAuthLink');
    if(j.authUrl && /^https?:\/\//i.test(j.authUrl)){
      linkEl.href = j.authUrl;
      linkEl.style.display = 'inline-flex';
    } else {
      linkEl.style.display = 'none';
      linkEl.removeAttribute('href');
    }

    el('qrStatusLine').textContent = '等待扫码确认…';
    el('qrCountdown').textContent = authRemainingSec + 's 后过期';
    el('qrAuthOverlay').classList.remove('hide');

    authCountdownTimer = setInterval(()=>{
      authRemainingSec = Math.max(0, authRemainingSec - 1);
      el('qrCountdown').textContent = authRemainingSec > 0 ? (authRemainingSec + 's 后过期') : '已过期';
      if(authRemainingSec <= 0){
        stopAuthTimers();
        el('qrStatusLine').textContent = '授权已过期，请点击「刷新二维码」重试';
      }
    }, 1000);

    authPollTimer = setInterval(()=> pollInteractiveAuth(), 2000);
  }catch(_){
    setFormNotice('请求授权失败，请检查网络连接', 'err');
  }
}

async function pollInteractiveAuth(){
  if(!activeAuthOpId) return;
  try{
    const j = await api('/api/plugins/auth/poll',{
      method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({ authOpId: activeAuthOpId }),
    });
    if(!j.ok){
      stopAuthTimers();
      el('qrStatusLine').textContent = j.error || '授权已中断';
      return;
    }
    if(typeof j.remainingSec === 'number'){
      authRemainingSec = j.remainingSec;
    }
    if(j.status === 'scanned'){
      el('qrStatusLine').textContent = '已扫码，请在手机端确认登录…';
    } else if(j.status === 'expired'){
      stopAuthTimers();
      activeAuthOpId = '';
      el('qrStatusLine').textContent = '二维码已过期，请点击「刷新二维码」';
      el('qrCountdown').textContent = '已过期';
    } else if(j.status === 'done'){
      activeAuthOpId = '';
      closeQrModalUi();
      showToast(j.message || '登录成功');
      resetPluginForm();
      await Promise.all([loadPlugins(), loadCatalogSources()]);
    }
  }catch(_){}
}

async function refreshInteractiveAuth(){
  if(!activeAuthParams) return;
  await startInteractiveAuth(activeAuthParams);
}

async function cancelInteractiveAuth(){
  const opId = activeAuthOpId;
  activeAuthOpId = '';
  closeQrModalUi();
  if(opId){
    try{
      await api('/api/plugins/auth/cancel',{
        method:'POST',
        headers:{'Content-Type':'application/json'},
        body:JSON.stringify({ authOpId: opId }),
      });
      showToast('已取消授权（原账号配置不受影响）');
    }catch(_){}
  }
}

window.addEventListener('beforeunload', ()=>{
  if(activeAuthOpId && navigator.sendBeacon){
    navigator.sendBeacon('/api/plugins/auth/cancel', new Blob([JSON.stringify({authOpId: activeAuthOpId})], {type:'application/json'}));
  }
});

function fmtTime(ms){
  const s = Math.max(0, Math.floor(ms/1000)), m = Math.floor(s/60), r = s%60;
  return String(m).padStart(2,'0')+':'+String(r).padStart(2,'0');
}
function markSpeed(spd){
  const g = el('grpSpeed'); if(!g) return;
  const cur = Number(spd || 1.0);
  g.querySelectorAll('button[data-spd]').forEach(b=>{
    b.classList.toggle('active', Math.abs(Number(b.dataset.spd) - cur) < 0.04);
  });
}
async function pollState(){
  try{
    const s = await api('/api/state');
    el('pairOverlay').classList.add('hide');
    el('connPill').textContent = '已连接'; el('connPill').classList.add('ok');
    el('nowTitle').textContent = s.title || '未在播放（可随时搜片、改配置与播放源）';
    el('playBtn').textContent = s.playing ? '暂停' : '播放';
    el('timeLabel').textContent = fmtTime(s.positionMs||0)+' / '+fmtTime(s.durationMs||0);
    if(s.durationMs > 0) el('seekBar').value = Math.round((s.positionMs||0)*1000/s.durationMs);
    if(typeof s.seatPreset === 'number') markGroup('grpSeat', String(s.seatPreset));
    if(typeof s.speed === 'number') markSpeed(s.speed);
    if(typeof s.aspectRatio === 'string' && s.aspectRatio) markGroup('grpAspectRatio', s.aspectRatio);
    if(el('chkSingleLoop') && typeof s.singleLoop === 'boolean') el('chkSingleLoop').checked = s.singleLoop;
    renderQualities(s.qualities, s.activeQualityId || '', s.resolutionBadge || '');
    renderEpisodes(s.episodes, s.activeEpisodeIndex);
    renderTracks(s.audioTracks, s.activeAudioId || '', s.subtitleTracks, s.activeSubtitleId || '');
  }catch(_){}
}
function refreshAll(){ pollState(); loadSettings(); loadPlugins(); loadCatalogSources(); }
pollState();
loadSettings(true);
setInterval(pollState, 2500);
"""
}
