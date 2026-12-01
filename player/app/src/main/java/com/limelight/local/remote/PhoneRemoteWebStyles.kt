package com.limelight.local.remote

/**
 * Responsive dark-OLED stylesheet for the `:9978` smartphone & desktop companion console.
 * Mobile (`< 900px`) uses a single-column thumb-friendly stack; desktop (`>= 900px`)
 * expands cleanly to a `1120px` two-column dashboard.
 */
internal object PhoneRemoteWebStyles {
    const val CSS: String = """
  :root{--bg:#0A0A0D;--card:#13151B;--card2:#1A1D26;--line:#252936;--text:#F4F6FA;--muted:#8C94A8;--accent:#F5A623;--accent2:#FFD27D;--danger:#F25F5C;--ok:#36C987;}
  *{box-sizing:border-box;-webkit-tap-highlight-color:transparent;}
  html,body{margin:0;padding:0;background:var(--bg);color:var(--text);font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Noto Sans SC",sans-serif;overscroll-behavior:none;}
  .app{max-width:580px;margin:0 auto;padding:14px 14px 40px;display:flex;flex-direction:column;gap:12px;}
  header{display:flex;align-items:center;justify-content:space-between;gap:12px;}
  .title-wrap{min-width:0;}
  .brand{font-size:11px;letter-spacing:.1em;color:var(--accent);text-transform:uppercase;font-weight:700;}
  .now-title{font-size:15px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-top:2px;}
  .pill{font-size:11px;padding:4px 10px;border-radius:999px;background:var(--card2);color:var(--muted);border:1px solid var(--line);white-space:nowrap;}
  .pill.ok{color:var(--ok);border-color:rgba(54,201,135,.35);}
  .tabs{display:grid;grid-template-columns:repeat(5,1fr);gap:6px;background:var(--card);padding:5px;border-radius:14px;border:1px solid var(--line);position:sticky;top:6px;z-index:20;}
  .tab{padding:9px 4px;border:none;border-radius:10px;background:transparent;color:var(--muted);font-size:13px;font-weight:600;cursor:pointer;transition:background .15s,color .15s;}
  .tab.active{background:var(--accent);color:#111;}
  .pane{display:none;flex-direction:column;gap:12px;}
  .pane.active{display:flex;}
  .pane-grid{display:flex;flex-direction:column;gap:12px;}
  .col-stack{display:flex;flex-direction:column;gap:12px;min-width:0;}
  .card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:14px;display:flex;flex-direction:column;gap:10px;min-width:0;}
  .card-title{font-size:12px;color:var(--muted);font-weight:700;letter-spacing:.04em;display:flex;justify-content:space-between;align-items:center;gap:8px;}
  .row{display:flex;gap:8px;align-items:center;flex-wrap:wrap;}
  .grid2{display:grid;grid-template-columns:1fr 1fr;gap:8px;}
  .grid3{display:grid;grid-template-columns:repeat(3,1fr);gap:7px;}
  .grid4{display:grid;grid-template-columns:repeat(4,1fr);gap:7px;}
  .grid5{display:grid;grid-template-columns:1fr 1fr 1.35fr 1fr 1fr;gap:7px;}
  .preset-grid{display:grid;grid-template-columns:repeat(4,1fr);gap:7px;}
  .btn{background:var(--card2);color:var(--text);border:1px solid var(--line);border-radius:11px;padding:10px 8px;font-size:13px;font-weight:600;text-align:center;cursor:pointer;user-select:none;transition:background .12s,border-color .12s;}
  .btn:active{transform:scale(.97);}
  .btn.active,.btn.primary{background:var(--accent);color:#111;border-color:var(--accent);}
  .btn.danger{color:var(--danger);border-color:rgba(242,95,92,.35);}
  .btn.sm{padding:7px 9px;font-size:12px;}
  .chip-wrap{display:flex;flex-wrap:wrap;gap:7px;}
  .chip{background:var(--card2);color:var(--text);border:1px solid var(--line);border-radius:999px;padding:6px 12px;font-size:12px;font-weight:600;cursor:pointer;user-select:none;max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}
  .chip.active{background:var(--accent);color:#111;border-color:var(--accent);}
  .ep-grid{display:grid;grid-template-columns:repeat(3,1fr);gap:7px;}
  .ep-btn{background:var(--card2);color:var(--text);border:1px solid var(--line);border-radius:10px;padding:8px 9px;font-size:12px;font-weight:600;text-align:left;cursor:pointer;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}
  .ep-btn.active{background:var(--accent);color:#111;border-color:var(--accent);}
  .ep-ranges{display:flex;gap:6px;flex-wrap:wrap;}
  .touchpad{height:158px;border-radius:16px;background:radial-gradient(circle at 50% 0%,rgba(245,166,35,.12),transparent 70%),var(--card);border:1px solid var(--line);display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;touch-action:none;user-select:none;position:relative;}
  .touchpad .big{font-size:17px;font-weight:700;color:var(--text);}
  .touchpad .hint{font-size:11px;color:var(--muted);margin-top:6px;line-height:1.5;}
  .touchpad .live{position:absolute;top:10px;right:12px;font-size:12px;font-weight:700;color:var(--accent2);}
  .field{display:flex;flex-direction:column;gap:5px;min-width:0;}
  .field-hdr{display:flex;justify-content:space-between;align-items:center;font-size:13px;gap:8px;}
  .field-val{color:var(--accent2);font-weight:700;font-variant-numeric:tabular-nums;white-space:nowrap;}
  input[type=range]{width:100%;accent-color:var(--accent);height:26px;}
  input[type=text],input[type=password],input[type=url],input[type=number],input[type=search],select{width:100%;background:var(--card2);color:var(--text);border:1px solid var(--line);border-radius:10px;padding:10px 11px;font-size:13px;outline:none;}
  input[type=checkbox]{appearance:none;-webkit-appearance:none;width:44px;height:24px;border-radius:999px;background:var(--card2);border:1px solid var(--line);position:relative;cursor:pointer;flex-shrink:0;transition:background .18s,border-color .18s;}
  input[type=checkbox]::after{content:"";position:absolute;top:2px;left:2px;width:18px;height:18px;border-radius:50%;background:var(--muted);transition:transform .18s,background .18s;}
  input[type=checkbox]:checked{background:rgba(245,166,35,.28);border-color:var(--accent);}
  input[type=checkbox]:checked::after{transform:translateX(20px);background:var(--accent);}
  input[type=file]{background:var(--card2);color:var(--muted);border:1px solid var(--line);border-radius:10px;padding:6px 8px;font-size:12px;}
  input[type=file]::file-selector-button{background:var(--card);color:var(--text);border:1px solid var(--line);border-radius:8px;padding:6px 10px;margin-right:10px;font-size:12px;font-weight:600;cursor:pointer;}
  input:focus,select:focus{border-color:var(--accent);}
  .ticks{display:flex;justify-content:space-between;font-size:10px;color:var(--muted);margin-top:-4px;padding:0 2px;}
  .ticks span.active{color:var(--accent);font-weight:700;}
  .switch-row{display:flex;justify-content:space-between;align-items:center;padding:4px 0;gap:12px;}
  .inst-card{background:var(--card2);border:1px solid var(--line);border-radius:12px;padding:11px;display:flex;justify-content:space-between;align-items:center;gap:8px;}
  .inst-meta{min-width:0;}
  .inst-name{font-size:14px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}
  .inst-sub{font-size:11px;color:var(--muted);margin-top:2px;}
  .res-grid{display:grid;grid-template-columns:1fr;gap:9px;}
  .res-card{background:var(--card2);border:1px solid var(--line);border-radius:12px;padding:11px 12px;display:flex;flex-direction:column;gap:8px;}
  .res-head{display:flex;justify-content:space-between;align-items:flex-start;gap:8px;}
  .res-title{font-size:14px;font-weight:600;line-height:1.35;color:var(--text);}
  .res-sub{font-size:11px;color:var(--muted);margin-top:2px;}
  .res-actions{display:flex;gap:7px;flex-wrap:wrap;}
  .filter-box{background:rgba(255,255,255,.02);border:1px solid var(--line);border-radius:12px;padding:11px;display:flex;flex-direction:column;gap:9px;}
  .empty-note{font-size:12px;color:var(--muted);padding:4px 0;}
  .keymap-grid{display:flex;flex-direction:column;gap:0;}
  .keymap-row{display:flex;justify-content:space-between;gap:10px;padding:8px 0;border-bottom:1px solid rgba(255,255,255,.06);font-size:13px;}
  .keymap-row:last-child{border-bottom:none;}
  .keymap-key{color:var(--accent2);font-weight:700;white-space:nowrap;}
  .keymap-desc{color:var(--text);text-align:right;}
  .toast{position:fixed;left:50%;bottom:20px;transform:translateX(-50%);background:#1E222D;color:var(--text);border:1px solid var(--accent);padding:9px 16px;border-radius:999px;font-size:13px;font-weight:600;opacity:0;pointer-events:none;transition:opacity .18s;z-index:100;max-width:90vw;text-align:center;}
  .toast.show{opacity:1;}
  .overlay{position:fixed;inset:0;background:rgba(6,7,10,.92);display:flex;align-items:center;justify-content:center;padding:20px;z-index:200;}
  .overlay.hide{display:none;}
  .pin-box{width:100%;max-width:340px;background:var(--card);border:1px solid var(--line);border-radius:18px;padding:22px;display:flex;flex-direction:column;gap:14px;text-align:center;}
  .pin-box input{text-align:center;font-size:24px;letter-spacing:.35em;font-weight:700;}
  @media (min-width:900px){
    .app{max-width:1120px;padding:20px 24px 44px;gap:14px;}
    .pane-grid{display:grid;grid-template-columns:1fr 1fr;gap:14px;align-items:start;}
    .res-grid{grid-template-columns:repeat(2,1fr);}
    .ep-grid{grid-template-columns:repeat(4,1fr);}
    .keymap-grid{display:grid;grid-template-columns:1fr 1fr;column-gap:28px;}
  }
"""
}
