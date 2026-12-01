package com.limelight.local.remote

/**
 * Full-featured `:9978` dark-OLED smartphone & desktop console:
 * 1. 播控中心 (盲滑触控板、对称播控、剧集选集、音轨/字幕切换、四排换座、推链与字幕上传)
 * 2. 搜片推屏 (手机输入中文跨源搜片、按源筛选浏览、一键头显直播/看详情/推筛选)
 * 3. 全量配置 (3D 深度非线性倍率 0.0x-5.0x 含 1.5x、出屏焦点、通用远程 GPU 渲染探测、剧场/银幕/弹幕/字幕全参)
 * 4. 播放源管理 (全插件 + WebDAV + SMB 新增/编辑/删除 + QR 扫码 / Device 设备码授权登录与退出)
 * 5. Quest 3S 全键位速查表
 */
internal object PhoneRemoteWebUi {
    private const val REMOTE_EXTRA_CSS = """
  .pill.warn{color:var(--accent2);border-color:rgba(245,166,35,.4);background:rgba(245,166,35,.08);}
  .pill.danger{color:var(--danger);border-color:rgba(242,95,92,.4);background:rgba(242,95,92,.08);}
  .card-title{flex-wrap:wrap;}
  .card-title .pill{max-width:100%;overflow:hidden;text-overflow:ellipsis;}
  .remote-status{font-size:12px;color:var(--muted);background:var(--card2);border:1px solid var(--line);border-radius:10px;padding:9px 11px;line-height:1.45;}
  .remote-status.ok{color:var(--ok);border-color:rgba(54,201,135,.32);}
  .remote-status.err{color:var(--danger);border-color:rgba(242,95,92,.35);}
  .engine-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(130px,1fr));gap:7px;}
  .engine-btn{display:flex;flex-direction:column;align-items:center;gap:2px;padding:9px 8px;}
  .engine-sub{font-size:10px;font-weight:500;opacity:.75;}
  .inst-card{flex-direction:column;align-items:stretch;gap:9px;padding:12px 13px;}
  .inst-top{display:flex;justify-content:space-between;align-items:flex-start;gap:10px;}
  .inst-actions{display:flex;gap:7px;flex-wrap:wrap;}
  .form-notice{display:none;font-size:12px;line-height:1.45;padding:9px 11px;border-radius:10px;border:1px solid var(--line);background:var(--card2);color:var(--text);}
  .form-notice.show{display:block;}
  .form-notice.err{color:var(--danger);border-color:rgba(242,95,92,.4);background:rgba(242,95,92,.08);}
  .form-notice.info{color:var(--accent2);border-color:rgba(245,166,35,.35);background:rgba(245,166,35,.07);}
  .auth-modal{width:100%;max-width:390px;background:var(--card);border:1px solid var(--line);border-radius:18px;padding:22px;display:flex;flex-direction:column;gap:14px;text-align:center;}
  .qr-stage{width:228px;height:228px;margin:0 auto;padding:10px;border-radius:14px;background:#FFFFFF;display:flex;align-items:center;justify-content:center;box-shadow:0 8px 28px rgba(0,0,0,.4);}
  .qr-stage svg{width:100%;height:100%;display:block;}
  .device-code{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:28px;font-weight:700;letter-spacing:.22em;padding:12px 16px;border-radius:12px;background:var(--card2);border:1px solid var(--accent);color:var(--accent2);}
  .auth-link{display:inline-flex;align-items:center;justify-content:center;text-decoration:none;}
  .auth-meta{display:flex;justify-content:space-between;align-items:center;gap:8px;font-size:12px;color:var(--muted);}
  select:disabled{opacity:.65;cursor:not-allowed;}
  .btn:disabled{opacity:.5;cursor:not-allowed;}
"""

    fun renderIndexHtml(deviceTitle: String): String = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />
<meta name="theme-color" content="#0A0A0D" />
<title>${escapeHtml(deviceTitle)} · 全能控制台</title>
<style>${PhoneRemoteWebStyles.CSS}$REMOTE_EXTRA_CSS</style>
</head>
<body>
<div class="overlay" id="pairOverlay">
  <div class="pin-box">
    <div class="brand">Dreama VR · :9978 控制台</div>
    <div style="font-size:17px;font-weight:700;">输入头显上的 4 位配对码</div>
    <input id="pinInput" type="number" inputmode="numeric" maxlength="4" placeholder="••••" />
    <button class="btn primary" id="pairBtn">连接头显</button>
    <div id="pairErr" style="font-size:12px;color:var(--danger);min-height:16px;"></div>
  </div>
</div>

<div class="overlay hide" id="qrAuthOverlay">
  <div class="auth-modal">
    <div class="brand" id="qrPluginLabel">账号授权登录</div>
    <div style="font-size:16px;font-weight:700;" id="qrModalTitle">扫码或跳转授权</div>
    <div class="qr-stage" id="qrSvgBox" style="display:none;"></div>
    <div class="device-code" id="deviceCodeBox" style="display:none;"></div>
    <div style="font-size:12px;color:var(--muted);line-height:1.5;" id="qrHintText"></div>
    <a class="btn primary auth-link" id="qrAuthLink" target="_blank" rel="noopener noreferrer" style="display:none;">在手机 App / 浏览器中打开授权</a>
    <div class="auth-meta">
      <span id="qrStatusLine">等待扫码…</span>
      <span id="qrCountdown"></span>
    </div>
    <div class="row">
      <button class="btn sm" style="flex:1;" id="btnRefreshQr" onclick="refreshInteractiveAuth()">刷新二维码</button>
      <button class="btn sm danger" style="flex:1;" id="btnCancelQr" onclick="cancelInteractiveAuth()">取消</button>
    </div>
  </div>
</div>

<div class="app">
  <header>
    <div class="title-wrap">
      <div class="brand">${escapeHtml(deviceTitle)}</div>
      <div class="now-title" id="nowTitle">未在播放（可随时搜片、改配置与播放源）</div>
    </div>
    <div class="pill" id="connPill">等待配对</div>
  </header>

  <nav class="tabs">
    <button class="tab active" data-tab="ctrl">播控</button>
    <button class="tab" data-tab="discover">搜片</button>
    <button class="tab" data-tab="cfg">全量配置</button>
    <button class="tab" data-tab="src">播放源</button>
    <button class="tab" data-tab="keys">键位</button>
  </nav>

  <!-- TAB 1: PLAYBACK CONTROL (2-col on desktop >=900px) -->
  <section class="pane active" id="pane-ctrl">
    <div class="pane-grid">
      <div class="col-stack">
        <div class="touchpad" id="touchpad">
          <div class="live" id="padLive"></div>
          <div class="big">盲滑触控板</div>
          <div class="hint">单击暂停/播放 · 左右滑动进退 · 上下滑动调透视压暗<br />长按 2.0x 临时倍速</div>
        </div>

        <div class="card">
          <div class="card-title"><span>播放与进度</span><span id="timeLabel">00:00 / 00:00</span></div>
          <input type="range" id="seekBar" min="0" max="1000" value="0" />
          <div class="grid5">
            <button class="btn sm" onclick="cmd('episode_prev')">上一集</button>
            <button class="btn sm" onclick="cmd('seek_delta','-30')">-30s</button>
            <button class="btn primary" id="playBtn" onclick="cmd('toggle_play')">播放 / 暂停</button>
            <button class="btn sm" onclick="cmd('seek_delta','30')">+30s</button>
            <button class="btn sm" onclick="cmd('episode_next')">下一集</button>
          </div>
          <div class="grid4">
            <button class="btn sm" onclick="cmd('volume_delta','-1')">音量 -</button>
            <button class="btn sm" onclick="cmd('volume_delta','1')">音量 +</button>
            <button class="btn sm" onclick="cmd('recenter')">一键回正</button>
            <button class="btn sm" onclick="cmd('skip_intro')">跳过片头</button>
          </div>
          <div class="grid5" id="grpSpeed">
            <button class="btn sm" data-spd="0.75" onclick="cmd('speed','0.75')">0.75x</button>
            <button class="btn sm" data-spd="1.0" onclick="cmd('speed','1.0')">1.0x</button>
            <button class="btn sm" data-spd="1.25" onclick="cmd('speed','1.25')">1.25x</button>
            <button class="btn sm" data-spd="1.5" onclick="cmd('speed','1.5')">1.5x</button>
            <button class="btn sm" data-spd="2.0" onclick="cmd('speed','2.0')">2.0x</button>
          </div>
          <div class="switch-row">
            <span>单集循环播放</span>
            <input type="checkbox" id="chkSingleLoop" onchange="toggleSingleLoopRemote(this.checked)" />
          </div>
        </div>

        <div class="card">
          <div class="card-title"><span>影院换座与画面比例</span></div>
          <div class="grid4" id="grpSeat">
            <button class="btn sm" data-v="1" onclick="cmd('seat','1')">前排沉浸</button>
            <button class="btn sm" data-v="0" onclick="cmd('seat','0')">皇帝位</button>
            <button class="btn sm" data-v="2" onclick="cmd('seat','2')">后排全景</button>
            <button class="btn sm" data-v="3" onclick="cmd('seat','3')">躺平仰视</button>
          </div>
          <div class="field">
            <span style="font-size:12px;color:var(--muted);">画面比例</span>
            <div class="grid4" id="grpAspectRatio">
              <button class="btn sm active" data-v="AUTO" onclick="setAspectRatioRemote('AUTO')">自适应</button>
              <button class="btn sm" data-v="16:9" onclick="setAspectRatioRemote('16:9')">16:9</button>
              <button class="btn sm" data-v="21:9" onclick="setAspectRatioRemote('21:9')">21:9</button>
              <button class="btn sm" data-v="4:3" onclick="setAspectRatioRemote('4:3')">4:3</button>
            </div>
          </div>
        </div>
      </div>

      <div class="col-stack">
        <div class="card" id="episodesCard" style="display:none;">
          <div class="card-title"><span>剧集选集</span><span class="pill" id="epMeta"></span></div>
          <div class="ep-ranges" id="epRanges"></div>
          <div class="ep-grid" id="epGrid"></div>
        </div>

        <div class="card" id="qualityCard">
          <div class="card-title"><span>清晰度 / 分辨率</span><span class="pill" id="resolutionBadge">原画</span></div>
          <div class="chip-wrap" id="qualityChips"></div>
        </div>

        <div class="card" id="tracksCard" style="display:none;">
          <div class="card-title"><span>音轨与字幕切换</span></div>
          <div class="field">
            <span style="font-size:12px;color:var(--muted);">音轨</span>
            <div class="chip-wrap" id="audioTrackChips"></div>
          </div>
          <div class="field">
            <span style="font-size:12px;color:var(--muted);">字幕</span>
            <div class="chip-wrap" id="subtitleTrackChips"></div>
          </div>
        </div>

        <div class="card" id="quickEnhanceCard">
          <div class="card-title"><span>画质增强（超分 &amp; 插帧）</span><span class="pill" id="quickEnhanceBadge">头显本地</span></div>
          <div class="field">
            <div class="field-hdr"><span style="font-size:12px;color:var(--muted);">远程 GPU 实时超分</span><span class="field-val" id="valQuickVsr">关闭</span></div>
            <div class="grid3" id="grpQuickVsr">
              <button class="btn sm active" data-v="off" onclick="setQuickVsr('off')">关闭</button>
              <button class="btn sm" data-v="auto" onclick="setQuickVsr('auto')">自动</button>
              <button class="btn sm" data-v="fast" onclick="setQuickVsr('fast')">极速</button>
              <button class="btn sm" data-v="live_action" onclick="setQuickVsr('live_action')">真人 SPAN</button>
              <button class="btn sm" data-v="anime" onclick="setQuickVsr('anime')">2D 番剧</button>
              <button class="btn sm" data-v="cg" onclick="setQuickVsr('cg')">3D 动画</button>
            </div>
          </div>
          <div class="switch-row">
            <span>RIFE 2× 实时插帧（切镜保护 48/60fps）</span>
            <input type="checkbox" id="chkQuickVfi" onchange="setQuickVfi(this.checked)" />
          </div>
          <div class="switch-row">
            <span>头显本地超分（Qualcomm SGSR v1）</span>
            <input type="checkbox" id="chkQuickSgsr" onchange="setQuickSgsr(this.checked)" />
          </div>
        </div>

        <div class="card">
          <div class="card-title"><span>手机推链与字幕上传</span></div>
          <div class="row">
            <input id="pushUrl" type="url" placeholder="粘贴视频直链 / B站 BV 号" style="flex:1;" />
            <button class="btn primary sm" onclick="pushLink()">推送</button>
          </div>
          <div class="row">
            <input id="subFile" type="file" accept=".srt,.ass,.ssa,.vtt" style="flex:1;" />
            <button class="btn sm" onclick="uploadSub()">上传字幕</button>
          </div>
        </div>
      </div>
    </div>
  </section>

  <!-- TAB 2: SEARCH & PUSH TO HEADSET -->
  <section class="pane" id="pane-discover">
    <div class="card">
      <div class="card-title"><span>手机跨源搜片与筛选推屏</span><button class="btn sm" onclick="loadCatalogSources()">刷新源</button></div>
      <div class="field">
        <span style="font-size:12px;color:var(--muted);">目标片库 / 播放源</span>
        <select id="selDiscoverSource" onchange="onDiscoverSourceChanged()">
          <option value="all">全部可搜源（合并库 + 插件）</option>
        </select>
      </div>
      <div class="row">
        <input id="inpDiscoverQuery" type="search" placeholder="输入中文/英文片名、演员或关键词" style="flex:1;" onkeydown="if(event.key==='Enter') runDiscoverSearch()" />
        <button class="btn primary sm" onclick="runDiscoverSearch()">搜片</button>
      </div>
      <div class="row">
        <button class="btn sm" onclick="pushSearchToHeadset()">推词到头显搜</button>
        <button class="btn sm" id="btnPushBrowse" style="display:none;" onclick="pushBrowseToHeadset()">推筛选到头显</button>
      </div>
      <div class="filter-box" id="discoverFilterBox" style="display:none;"></div>
    </div>

    <div class="card">
      <div class="card-title"><span>检索结果</span><span id="discoverStatus" style="font-weight:500;">输入关键词或选择源筛选</span></div>
      <div class="res-grid" id="discoverResults">
        <div class="empty-note">用手机打字搜片，一键推上头显直播或查看详情。</div>
      </div>
    </div>
  </section>

  <!-- TAB 3: FULL SETTINGS (2-col on desktop >=900px) -->
  <section class="pane" id="pane-cfg">
    <div class="pane-grid">
      <div class="col-stack">
        <div class="card">
          <div class="card-title"><span>3D 立体与远程 GPU 渲染</span><span id="gpuBadge" class="pill">头显本地</span></div>
          <div class="field">
            <div class="field-hdr"><span>3D 深度倍率（分段非线性）</span><span class="field-val" id="valDepthMult">1.0x 标准</span></div>
            <input type="range" id="rngDepthMult" min="0" max="1000" value="400" />
            <div class="ticks" id="depthTicks">
              <span data-m="0">0.0x</span><span data-m="0.5">0.5x</span><span data-m="1" class="active">1.0x</span><span data-m="1.5">1.5x</span><span data-m="2">2.0x</span><span data-m="3">3.0x</span><span data-m="5">5.0x</span>
            </div>
          </div>
          <div class="preset-grid" id="grpDepthPresets">
            <button class="btn sm" data-m="0" onclick="setDepthPreset(0)">0.0x 关</button>
            <button class="btn sm" data-m="0.5" onclick="setDepthPreset(0.5)">0.5x 柔</button>
            <button class="btn sm active" data-m="1.0" onclick="setDepthPreset(1.0)">1.0x 标</button>
            <button class="btn sm" data-m="1.5" onclick="setDepthPreset(1.5)">1.5x 增</button>
            <button class="btn sm" data-m="2.0" onclick="setDepthPreset(2.0)">2.0x 强</button>
            <button class="btn sm" data-m="3.0" onclick="setDepthPreset(3.0)">3.0x 超强</button>
            <button class="btn sm" data-m="5.0" onclick="setDepthPreset(5.0)">5.0x 出屏</button>
          </div>
          <div class="field">
            <div class="field-hdr"><span>出屏焦点（-1.0 远凹 ~ +1.0 贴脸）</span><span class="field-val" id="valPopout">齐平 0.00</span></div>
            <input type="range" id="rngPopout" min="-100" max="100" step="5" value="0" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>3D 格式</span></div>
            <div class="grid4" id="grpStereoFmt">
              <button class="btn sm" data-v="AUTO" onclick="patchCfg({stereoFormat:'AUTO'})">自动</button>
              <button class="btn sm" data-v="OFF" onclick="patchCfg({stereoFormat:'OFF'})">2D</button>
              <button class="btn sm" data-v="SBS" onclick="patchCfg({stereoFormat:'SBS'})">SBS 左右</button>
              <button class="btn sm" data-v="OU" onclick="patchCfg({stereoFormat:'OU'})">OU 上下</button>
            </div>
          </div>
          <div class="field">
            <div class="field-hdr"><span>深度渲染端（本地 / 远程 GPU）</span></div>
            <div class="engine-grid" id="grpEngine">
              <button class="btn sm engine-btn active" data-v="local" onclick="patchCfg({renderEngine:'local'}, true)"><span>头显本地</span><span class="engine-sub">免主机</span></button>
            </div>
          </div>
          <div class="field">
            <span style="font-size:12px;color:var(--muted);">远程 GPU 服务地址（可选，部署 stereo-server 后填写）</span>
            <input id="inpOffloadHost" type="url" placeholder="http://192.0.2.50:9979" />
          </div>
          <div class="field">
            <span style="font-size:12px;color:var(--muted);">访问令牌（如服务端启用鉴权）</span>
            <input id="inpOffloadToken" type="password" placeholder="可选，留空表示无鉴权" />
          </div>
          <div class="row">
            <button class="btn sm primary" onclick="saveRemoteHostSettings()">保存地址</button>
            <button class="btn sm" id="btnProbeRemote" onclick="probeRemoteHost()">测试连接</button>
            <button class="btn sm danger" id="btnClearToken" style="display:none;" onclick="clearRemoteToken()">清除令牌</button>
          </div>
          <div class="remote-status" id="remoteProbeStatus">未配置远程 GPU 主机，当前仅使用头显本地渲染。</div>
          <div class="switch-row">
            <span>头显本地超分（Qualcomm SGSR v1 + 4K 硬件超采）</span>
            <input type="checkbox" id="chk4kFusion" onchange="setQuickSgsr(this.checked)" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>远程 GPU 实时超分（SPAN / UltraCompact）</span><span class="field-val" id="valRemoteVsr">关闭</span></div>
            <div class="grid3" id="grpRemoteVsr">
              <button class="btn sm active" data-v="off" onclick="setQuickVsr('off')">关闭</button>
              <button class="btn sm" data-v="auto" onclick="setQuickVsr('auto')">自动</button>
              <button class="btn sm" data-v="fast" onclick="setQuickVsr('fast')">极速</button>
              <button class="btn sm" data-v="live_action" onclick="setQuickVsr('live_action')">真人 SPAN</button>
              <button class="btn sm" data-v="anime" onclick="setQuickVsr('anime')">2D 番剧</button>
              <button class="btn sm" data-v="cg" onclick="setQuickVsr('cg')">3D 动画</button>
            </div>
          </div>
          <div class="switch-row">
            <span>远程 GPU 2× 实时插帧（RIFE · 切镜保护 24/30→60fps）</span>
            <input type="checkbox" id="chkOffloadVfi" onchange="setQuickVfi(this.checked)" />
          </div>
          <div class="switch-row">
            <span>远程空洞修复（Inpaint，实验性）</span>
            <input type="checkbox" id="chkOffloadInpaint" onchange="patchCfg({offloadInpaint:this.checked})" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>蓝牙音频延迟（音画+字幕+弹幕同步）</span><span class="field-val" id="valBtDelay">0 ms</span></div>
            <input type="range" id="rngBtDelay" min="-500" max="500" step="25" value="0" />
            <div class="grid4">
              <button class="btn sm" onclick="stepBtDelay(-25)">-25ms</button>
              <button class="btn sm" onclick="setBtDelay(0)">0 归零</button>
              <button class="btn sm" onclick="stepBtDelay(25)">+25ms</button>
              <button class="btn sm" onclick="setBtDelay(180)">180 蓝牙</button>
            </div>
          </div>
        </div>
      </div>

      <div class="col-stack">
        <div class="card">
          <div class="card-title"><span>剧场场景与银幕参数</span></div>
          <div class="grid3" id="grpEnv">
            <button class="btn sm" data-v="GIANT" onclick="patchCfg({environment:'GIANT'})">巨幕剧场</button>
            <button class="btn sm" data-v="THEATER" onclick="patchCfg({environment:'THEATER'})">私人影厅</button>
            <button class="btn sm" data-v="STARLAKE" onclick="patchCfg({environment:'STARLAKE'})">星夜镜湖</button>
            <button class="btn sm" data-v="SYNTHWAVE" onclick="patchCfg({environment:'SYNTHWAVE'})">合成波</button>
            <button class="btn sm" data-v="DIM" onclick="patchCfg({environment:'DIM'})">彩透压暗</button>
            <button class="btn sm" data-v="VOID" onclick="patchCfg({environment:'VOID'})">纯黑虚空</button>
          </div>
          <div class="field">
            <div class="field-hdr"><span>银幕距离</span><span class="field-val" id="valDist">3.0 m</span></div>
            <input type="range" id="rngDist" min="5" max="400" step="1" value="30" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>银幕视角尺寸</span><span class="field-val" id="valFov">50°</span></div>
            <input type="range" id="rngFov" min="30" max="105" step="1" value="50" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>银幕曲率</span><span class="field-val" id="valCurve">0%</span></div>
            <input type="range" id="rngCurve" min="0" max="100" step="5" value="0" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>双目合像 IPD 微调</span><span class="field-val" id="valIpd">0.0 mm</span></div>
            <input type="range" id="rngIpd" min="-30" max="30" step="2" value="0" />
          </div>
          <div class="switch-row">
            <span>环境光溢色（Ambilight）</span>
            <input type="checkbox" id="chkAmbi" onchange="patchCfg({ambilight:this.checked})" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>环境光亮度</span><span class="field-val" id="valAmbiLvl">50%</span></div>
            <input type="range" id="rngAmbiLvl" min="0" max="100" step="5" value="50" />
          </div>
        </div>

        <div class="card">
          <div class="card-title"><span>弹幕与字幕全参</span></div>
          <div class="switch-row">
            <span>弹幕总开关</span>
            <input type="checkbox" id="chkDmOn" onchange="patchCfg({danmakuOn:this.checked})" />
          </div>
          <div class="grid2">
            <div class="field"><span style="font-size:12px;color:var(--muted);">弹幕位置</span>
              <select id="selDmPos" onchange="patchCfg({danmakuPosition:this.value})">
                <option value="ABOVE">上方</option><option value="BELOW">下方</option><option value="CROSS">跨屏</option><option value="SURROUND">环绕</option><option value="INSIDE">屏内</option>
              </select>
            </div>
            <div class="field"><span style="font-size:12px;color:var(--muted);">弹幕区域</span>
              <select id="selDmArea" onchange="patchCfg({danmakuArea:this.value})">
                <option value="QUARTER">1/4 屏</option><option value="HALF">半屏</option><option value="FULL">全屏</option>
              </select>
            </div>
            <div class="field"><span style="font-size:12px;color:var(--muted);">弹幕字号</span>
              <select id="selDmSize" onchange="patchCfg({danmakuSize:this.value})">
                <option value="SMALL">小</option><option value="MEDIUM">中</option><option value="LARGE">大</option>
              </select>
            </div>
            <div class="field"><span style="font-size:12px;color:var(--muted);">弹幕速度</span>
              <select id="selDmSpeed" onchange="patchCfg({danmakuSpeed:this.value})">
                <option value="SLOW">慢</option><option value="NORMAL">标准</option><option value="FAST">快</option>
              </select>
            </div>
          </div>
          <div class="field">
            <div class="field-hdr"><span>弹幕透明度</span><span class="field-val" id="valDmOp">80%</span></div>
            <input type="range" id="rngDmOp" min="20" max="100" step="5" value="80" />
          </div>
          <div class="field">
            <div class="field-hdr"><span>弹幕漂浮感</span><span class="field-val" id="valDmFloat">35%</span></div>
            <input type="range" id="rngDmFloat" min="0" max="50" step="5" value="35" />
          </div>
          <div class="switch-row">
            <span>弹幕智能去重</span>
            <input type="checkbox" id="chkDmMerge" onchange="patchCfg({danmakuMergeDuplicates:this.checked})" />
          </div>
          <div class="grid2">
            <div class="field"><span style="font-size:12px;color:var(--muted);">字幕字号</span>
              <select id="selSubSize" onchange="patchCfg({subtitleTextSize:this.value})">
                <option value="SMALL">小</option><option value="MEDIUM">中</option><option value="LARGE">大</option>
              </select>
            </div>
            <div class="field"><span style="font-size:12px;color:var(--muted);">字幕位置</span>
              <select id="selSubPos" onchange="patchCfg({subtitlePosition:this.value})">
                <option value="BELOW">屏幕下方</option><option value="INSIDE">画面内</option>
              </select>
            </div>
          </div>
          <div class="field">
            <div class="field-hdr"><span>字幕时间轴偏移</span><span class="field-val" id="valSubOff">0.0 s</span></div>
            <input type="range" id="rngSubOff" min="-5000" max="5000" step="200" value="0" />
          </div>
        </div>
      </div>
    </div>
  </section>

  <!-- TAB 4: MEDIA SOURCES / PLUGINS -->
  <section class="pane" id="pane-src">
    <div class="pane-grid">
      <div class="card">
        <div class="card-title"><span>已配置播放源</span><button class="btn sm" onclick="loadPlugins()">刷新</button></div>
        <div id="instList" style="display:flex;flex-direction:column;gap:8px;"></div>
      </div>
      <div class="card" id="sourceFormCard">
        <div class="card-title">
          <span id="formTitle">新建播放源（免头显敲字）</span>
          <button class="btn sm" id="btnCancelEdit" style="display:none;" onclick="resetPluginForm()">取消编辑</button>
        </div>
        <div class="form-notice" id="sourceFormNotice"></div>
        <div class="field">
          <span style="font-size:12px;color:var(--muted);">选择片源类型</span>
          <select id="selPluginType" onchange="onPluginTypeChanged()"></select>
        </div>
        <div class="field">
          <span style="font-size:12px;color:var(--muted);">显示名称</span>
          <input id="inpInstName" type="text" placeholder="如：家里 Jellyfin / 客厅 NAS / 开源动画馆" />
        </div>
        <div id="dynamicFields" style="display:flex;flex-direction:column;gap:9px;"></div>
        <div class="row">
          <button class="btn primary" style="flex:1;" id="btnSaveSource" onclick="savePluginForm()">保存并验证</button>
          <button class="btn sm" id="btnFormQrAuth" style="display:none;" onclick="startInteractiveAuthFromForm()">扫码登录</button>
          <button class="btn sm" onclick="resetPluginForm()">重置</button>
        </div>
      </div>
    </div>
  </section>

  <!-- TAB 5: QUEST 3S KEYMAP -->
  <section class="pane" id="pane-keys">
    <div class="card">
      <div class="card-title"><span>Quest 3S 全键位速查表</span></div>
      <div class="keymap-grid">
        <div class="keymap-row"><span class="keymap-key">按住左/右侧握键 (Grip)</span><span class="keymap-desc">前后推拉屏距 (0.8–22m) / 拖屏换位 / 推摇杆调距与尺寸</span></div>
        <div class="keymap-row"><span class="keymap-key">双侧握键同时按住</span><span class="keymap-desc">双手开合缩放画幅尺寸 (30°–105°)，剧场房间内也生效</span></div>
        <div class="keymap-row"><span class="keymap-key">双击侧握键 (&lt;400ms)</span><span class="keymap-desc">影院房间一键归位默认银幕框</span></div>
        <div class="keymap-row"><span class="keymap-key">左摇杆 上 / 下</span><span class="keymap-desc">直接微调 3D 深度倍率 (±0.1x, 0.0x–5.0x)</span></div>
        <div class="keymap-row"><span class="keymap-key">左摇杆 左 / 右</span><span class="keymap-desc">切换上一集 / 下一集</span></div>
        <div class="keymap-row"><span class="keymap-key">L3（左摇杆按下）</span><span class="keymap-desc">一键视线回正居中（躺平神器）</span></div>
        <div class="keymap-row"><span class="keymap-key">右摇杆 上 / 下</span><span class="keymap-desc">实时调节音量 (±5%)</span></div>
        <div class="keymap-row"><span class="keymap-key">右摇杆 左 / 右</span><span class="keymap-desc">快退 / 快进 10 秒（长推右 = 2.0x 倍速）</span></div>
        <div class="keymap-row"><span class="keymap-key">R3（右摇杆按下）</span><span class="keymap-desc">切影院四排座位（控制台打开时 = 重置当前行）</span></div>
        <div class="keymap-row"><span class="keymap-key">A / X / Y 键</span><span class="keymap-desc">A 暂停/长按 2.0x · X 播放暂停 · Y 开关弹幕</span></div>
        <div class="keymap-row"><span class="keymap-key">B 键</span><span class="keymap-desc">撤销调屏 → 关悬浮台 → 双击退出播放</span></div>
        <div class="keymap-row"><span class="keymap-key">左手 Menu / 播控条「调整」</span><span class="keymap-desc">呼出或收起眼前稳态悬浮控制台</span></div>
      </div>
    </div>
  </section>
</div>
<div class="toast" id="toast"></div>
<script>${PhoneRemoteWebScript.JS}</script>
</body>
</html>"""

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
