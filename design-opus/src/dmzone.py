"""Danmaku zone (弹幕区): cross-screen danmaku that float in front of the picture, plus the above / below / inside
placements. See ux-spec.md section 6.13.

Head-view states use the usual VR canvas (80 x 50 degrees, 1 degree = 20 px, gaze centre at 800, 500);
`presets`, `depth` and `limits` use other scales, written in each state. Palette pages are drawn at texture size
(1024 x 768) and scaled, exactly like vr-palette.html, and reuse its row helpers."""
import math

from lib import ic, scene, page, ROOM, row, seg
from vr import screen, subt, bar, ray
from palette import (CSS as PAL_CSS, sprite, pal, r_seg, r_cont, r_why, r_link, r_msg, _row, mz)

DEG = 20                    # px per degree on the head view
CX, CY = 800, 500           # gaze centre
PITCH = 36.4                # track pitch: 1.4 deg x 1.3 = 1.82 deg
TRACK0 = 10                 # first track 0.5 deg under the zone top
FEATHER = 80                # 4 deg feather at each end of the zone
LAYER = ('远', '中', '近', '中')              # tracks cycle far, mid, near, mid
LSCALE = {'远': .92, '中': 1.0, '近': 1.08}   # per-layer text size (speed uses 0.9 / 1.0 / 1.1)
LDIST = {'远': '2.25 m', '中': '1.95 m', '近': '1.65 m'}   # 3 m screen, float 35 %, layering mid


def X(th):
    return CX + th * DEG


def Y(el):
    return CY - el * DEG


CSS = PAL_CSS + """
body[data-state=adjust] .vr .dimmer{opacity:.14}
body[data-state=passthrough] .vr .dimmer{opacity:0}
body[data-state=presets] .vr .dimmer,body[data-state=limits] .vr .dimmer,body[data-state=pal1] .vr .dimmer,
body[data-state=pal2] .vr .dimmer,body[data-state=depth] .vr .dimmer{opacity:.9}
.vshift{position:absolute;inset:0;z-index:2}
/* the zone: comments clipped and feathered at both ends only; outline and backing drawn separately */
.zn{position:absolute;overflow:hidden;z-index:4}
.zn .dmi{position:absolute}
.zo{position:absolute;z-index:5;border:2px dashed rgba(255,255,255,.45);border-radius:2px;pointer-events:none}
.zo.hov{border-style:solid;border-color:rgba(255,255,255,.7)}
.zo.grab{border:2px solid #fff}
.zo.grab i{position:absolute;width:20px;height:20px;border-color:#fff;border-style:solid;border-width:0}
.zo.grab i.a{left:-6px;top:-6px;border-left-width:5px;border-top-width:5px}
.zo.grab i.b{right:-6px;top:-6px;border-right-width:5px;border-top-width:5px}
.zo.grab i.c{left:-6px;bottom:-6px;border-left-width:5px;border-bottom-width:5px}
.zo.grab i.d{right:-6px;bottom:-6px;border-right-width:5px;border-bottom-width:5px}
.zbk{position:absolute;z-index:3;background:#0E0F12;border-radius:20px;filter:blur(14px)}
/* the picture edge, marked on the head view */
.pe{position:absolute;z-index:6;width:0;border-left:2px dashed rgba(127,215,255,.75)}
/* readout in the toast slot (24 x 2.8 deg) */
.rdo{position:absolute;height:56px;border-radius:28px;display:flex;align-items:center;gap:12px;padding:0 22px;white-space:nowrap;
  font-size:22px;font-weight:500;background:rgba(18,19,23,.92);color:var(--text);z-index:6}
.rdo b{font-weight:600}
.rdo .ic{width:24px;height:24px}
/* palette: second-page nav row split into two halves */
.pal .lk2{position:absolute;left:0;right:0;top:0;height:144px;display:flex}
.pal .lk2 span{flex:1;display:flex;align-items:center;gap:8px;padding:0 32px;font-size:56px;font-weight:500;color:var(--text-2);white-space:nowrap}
.pal .lk2 span+span{justify-content:flex-end;box-shadow:inset 3px 0 0 rgba(255,255,255,.14)}
.pal .lk2 .ic{width:52px;height:52px}
.pal .rw.chg{background:rgba(255,255,255,.14)}
/* mini overview views */
.mini{position:absolute;z-index:11;border-radius:10px;background:#15171b;overflow:hidden}
.mini .pic{position:absolute;overflow:hidden;border-radius:2px}
.mini .zr{position:absolute;background:rgba(127,215,255,.16);border:2px dashed #7FD7FF}
.mini .zr i{position:absolute;height:4px;border-radius:2px;background:rgba(243,243,241,.85)}
.mini .zr.clip{border-color:#EE8577;background:rgba(238,133,119,.12)}
.mini .cb{position:absolute;border-radius:6px;background:rgba(160,164,172,.55)}
.mini .fov{position:absolute;top:0;bottom:0;width:0;border-left:2px dotted rgba(255,255,255,.22)}
.mini .eye{position:absolute;left:0;right:0;height:0;border-top:1px solid rgba(255,255,255,.12)}
.mini .ok{position:absolute;right:10px;top:8px;font:600 15px/1.4 "PingFang SC","Noto Sans SC",sans-serif;padding:2px 8px;border-radius:6px}
.mini .ok.y{background:rgba(143,227,176,.18);color:#8FE3B0}
.mini .ok.n{background:rgba(255,255,255,.08);color:#a6a9b0}
/* edge comparison crops on the cross-screen state */
.crop{position:absolute;z-index:8;height:80px;border-radius:10px;overflow:hidden;background:#1b1d22;box-shadow:0 0 0 1px rgba(255,255,255,.1)}
.crop .pc{position:absolute;left:0;top:0;bottom:0;overflow:hidden;background:linear-gradient(100deg,#4d5a63,#6f7f86 60%,#8c989c)}
.crop .dmi{top:22px}
/* 2D settings rows */
.sl2{position:relative;width:240px;height:6px;border-radius:3px;background:rgba(255,255,255,.22);flex:none}
.sl2 b{position:absolute;left:0;top:0;bottom:0;border-radius:3px;background:rgba(236,236,238,.72)}
.sl2 u{position:absolute;top:-11px;width:28px;height:28px;margin-left:-14px;border-radius:14px;background:var(--text)}
.sl2 i{position:absolute;top:-7px;width:3px;height:20px;margin-left:-1px;border-radius:2px;background:rgba(255,255,255,.35)}
.row .vnum{font-size:26px;font-weight:600;min-width:120px;text-align:right;white-space:nowrap}
.row.dis .label,.row.dis .vnum{color:var(--text-3)}
"""

# ------------------------------------------------------------------ head-view pieces


def _mask(w, feather):
    g = f'linear-gradient(90deg,transparent 0,#000 {feather}px,#000 {w - feather:.0f}px,transparent {w:.0f}px)'
    return f'-webkit-mask-image:{g};mask-image:{g}'


def _outline(x, y, w, h, outline):
    if not outline:
        return ''
    corners = '<i class="a"></i><i class="b"></i><i class="c"></i><i class="d"></i>' if outline == 'grab' else ''
    cls = {'idle': 'zo', 'hov': 'zo hov', 'grab': 'zo grab'}[outline]
    return f'<div class="{cls}" style="left:{x - 4:.0f}px;top:{y - 4:.0f}px;width:{w + 8:.0f}px;height:{h + 8:.0f}px">{corners}</div>'


def zone(th_half, el_top, rows, items, outline='idle', backing=0.0, feather=FEATHER, top_fixed=None):
    """An off-picture danmaku zone (above / below) centred on the screen azimuth. el_top is its upper edge in degrees.
    items: (row, x inside the zone in px, text, colour). backing: 0..1 opacity of the soft dark backing."""
    x, w = X(-th_half), th_half * 2 * DEG
    y, h = Y(el_top), rows * PITCH + 10
    out = ''
    if backing:
        out += (f'<div class="zbk" style="left:{x - 10:.0f}px;top:{y - 8:.0f}px;width:{w + 20:.0f}px;height:{h + 16:.0f}px;'
                f'opacity:{backing}"></div>')
    spans = ''
    for r, ix, t, col in items:
        c = f';color:{col}' if col else ''
        spans += f'<span class="dmi" style="left:{ix}px;top:{5 + r * PITCH:.0f}px{c}">{t}</span>'
    if top_fixed:
        spans += f'<span class="dmi fx" style="left:{w / 2:.0f}px;top:5px;color:#FFD86B">{top_fixed}</span>'
    out += f'<div class="zn" style="left:{x:.0f}px;top:{y:.0f}px;width:{w:.0f}px;height:{h:.0f}px;{_mask(w, feather)}">{spans}</div>'
    return out + _outline(x, y, w, h, outline)


def xzone(th_half, items, rows=7, outline=None, top_fixed=None, backing=None, layer_tags=False, edges=False):
    """The cross-screen zone: over the picture vertically (half screen = 7 tracks from the picture top),
    wider than the picture horizontally. Not clipped by the picture frame; feathered only at its own two ends.
    Text size follows the track's layer (far 0.92, mid 1.0, near 1.08). backing: (opacity_left, opacity_right)
    for the two overhangs, drawn only outside the picture."""
    x, w = X(-th_half), th_half * 2 * DEG
    y, h = 221, TRACK0 + rows * PITCH + 6
    out = ''
    if backing:
        for side, op in zip((-1, 1), backing):
            if not op:
                continue
            x0 = X(-th_half) if side < 0 else X(25)
            out += (f'<div class="zbk" style="left:{x0 - 6:.0f}px;top:{y - 8:.0f}px;width:{(th_half - 25) * DEG + 12:.0f}px;'
                    f'height:{h + 16:.0f}px;opacity:{op}"></div>')
    spans = ''
    for r, ix, t, col in items:
        L = LAYER[r % 4]
        c = f';color:{col}' if col else ''
        fs = 28 * LSCALE[L]
        spans += (f'<span class="dmi" style="left:{ix}px;top:{TRACK0 + r * PITCH + (28 - fs) / 2:.0f}px;'
                  f'font-size:{fs:.1f}px{c}">{t}</span>')
    if top_fixed:
        spans += (f'<span class="dmi fx" style="left:{w / 2:.0f}px;top:{TRACK0 - 1}px;font-size:{28 * 1.08:.1f}px;'
                  f'color:#FFD86B">{top_fixed}</span>')
    out += f'<div class="zn" style="left:{x:.0f}px;top:{y:.0f}px;width:{w:.0f}px;height:{h:.0f}px;{_mask(w, FEATHER)}">{spans}</div>'
    if layer_tags:
        for r in range(rows):
            L = LAYER[r % 4]
            out += mz(X(th_half) + 10, y + TRACK0 + r * PITCH + 4, f'{L} {LDIST[L]}', fs=13)
    if edges:
        for th in (-25, 25):
            out += f'<div class="pe" style="left:{X(th) - 1:.0f}px;top:{y - 18}px;height:{h + 30:.0f}px"></div>'
    return out + _outline(x, y, w, h, outline)


ABOVE_ITEMS = [
    (0, 40, '这雾拍得太绝了', None), (0, 900, '灯塔那段', None),
    (1, 160, 'BGM 是什么', None), (1, 610, '这个构图像油画', '#8FE3B0'),
    (2, 10, '从片头追到这里', None), (2, 380, '哈哈哈哈哈 ×12', None), (2, 820, '老船长好帅', None),
]

# x inside a 70 deg zone (1400 px): the picture spans 200 ... 1200, the ends fade over 0 ... 80 and 1320 ... 1400
CROSS_ITEMS = [
    (0, 20, '灯塔那段', None), (0, 330, '第三刷打卡', None), (0, 1150, '这雾拍得太绝了', None),
    (1, 140, '老船长好帅', None), (1, 690, '这个构图像油画', '#8FE3B0'), (1, 1290, 'BGM 是什么', None),
    (2, 250, '哈哈哈哈哈 ×12', None), (2, 870, '从片头追到这里', None),
    (3, 420, '下集预告呢', None), (3, 1225, '有人 2026 年还在看吗', None),
    (4, 80, '镜头一直在晃', None), (4, 760, '原来他早就知道', '#FFA8BA'),
    (5, 560, '这里配乐绝了', None), (5, 1110, '好安静的一段', None),
    (6, 330, '泪目', None), (6, 960, '雾里那盏灯是关键', None),
]

SAMPLES = [(0, 700, '弹幕预览', None), (1, 360, '从右边飞进来', None), (2, 90, '这一行离你最近', None)]
XSAMPLES = [(0, 980, '弹幕预览', None), (1, 1180, '从右边飞进来', None), (2, 640, '这一行离你最近', None)]


def readout(x, y, icon, main, rest, w=None):
    st = f'left:{x}px;top:{y}px' + (f';width:{w}px' if w else '')
    return f'<div class="rdo" style="{st}">{ic(icon, 24)}<b>{main}</b><span class="c2">{rest}</span></div>'


# ------------------------------------------------------------------ palette pages (texture px)

POS = ('跨屏', '上方', '下方', '屏内')


def r_split(i, left, right, hov=None):
    return _row(i, f'<div class="lk2"><span>{ic("chev-l")} {left}</span><span>{right} {ic("chev-r")}</span></div>', hov is not None)


def page_3d(hov=2, pct=35):
    return [r_seg(0, '强度', ('关闭', '柔和', '标准', '强烈'), '标准'),
            r_seg(1, '片源', ('自动', '左右', '上下'), '自动'),
            r_cont(2, '漂浮感', f'{pct}%', pct / 50, ticks=(0, .2, .7), chip=('自动', True), reset=pct != 35, hov=hov == 2),
            r_seg(3, '层次', ('关', '浅', '中', '深'), '中', hov=hov == 3)]


def page_p1(hov=1, pos='跨屏', hv='上方', no_source=False):
    first = (r_msg(0, '这个片源没有弹幕 · 下面的设置对所有片子生效', strong=True) if no_source else
             r_seg(0, '弹幕', ('开', '关'), '开'))
    return [first,
            r_seg(1, '位置', POS, pos, hv=hv if hov == 1 else None, reset=pos != '跨屏', hov=hov == 1),
            r_cont(2, '不透明', '80%', .75, ticks=(.75,), hov=hov == 2),
            r_link(3, '更多：弹幕区 · 字号 · 屏蔽', hov=hov == 3)]


def page_p2(hov=0, pos='跨屏', width='70°', wfrac=12 / 42, gap='1.0°', gap_frac=4 / 9, changing=None):
    if pos == '屏内':
        rows = [r_why(0, '宽度', '屏内时和屏幕一样宽'),
                r_seg(1, '区域', ('全屏', '半屏', '1/4'), '半屏', hov=hov == 1),
                r_why(2, '深度', '屏内最多浮 10%'),
                r_split(3, '返回', '字号 · 速度')]
    elif pos == '跨屏':
        rows = [r_cont(0, '宽度', width, wfrac, ticks=(0, 12 / 42, 1), reset=width != '70°', hov=hov == 0),
                r_seg(1, '区域', ('全屏', '半屏', '1/4'), '半屏', hov=hov == 1),
                r_why(2, '深度', '在画面前面 · 去 3D 页调'),
                r_split(3, '返回', '字号 · 速度')]
    else:
        rows = [r_cont(0, '宽度', width, wfrac, ticks=(0, 32 / 42, 1), hov=hov == 0),
                r_cont(1, '离画面', gap, gap_frac, ticks=(1 / 3, 4 / 9), reset=gap != '1.0°', hov=hov == 1),
                r_cont(2, '行数', '3 行', .5, ticks=(0, .25, .5, .75, 1), hov=hov == 2),
                r_split(3, '返回', '字号 · 速度')]
    if changing is not None:
        rows[changing] = rows[changing].replace('class="rw', 'class="rw chg', 1)
    return rows


def page_p3():
    return [r_seg(0, '字号', ('小', '中', '大'), '中'),
            r_seg(1, '速度', ('慢', '标准', '快'), '标准'),
            r_seg(2, '屏蔽', ('滚动', '顶部', '底部', '彩色'), None),
            r_link(3, '', back=True)]


# ------------------------------------------------------------------ states


def st_cross():
    h = screen() + subt()
    h += xzone(35, CROSS_ITEMS, top_fixed='前方高能预警', layer_tags=True, edges=True)
    h += (mz(X(-35), 150, '跨屏（出厂）：宽 70° = 屏幕 50° + 两边各 10° · 竖直仍是半屏 7 条轨道 · 画框不切字')
          + mz(X(-35), 178, '蓝虚线 = 画框左右边。弹幕从右边画框外飞进来，在画面前面飞过，从左边画框外飞出去')
          + mz(X(35) + 10, 194, '每行的层', fs=13)
          + mz(X(-35), 500, '多出 10°', fs=13) + mz(X(-35), 522, '两端 4° 淡入淡出', fs=13)
          + mz(X(-35), 544, '画框外 6° 已满不透明', fs=13)
          + mz(X(25) + 10, 500, '从这里飞进来', fs=13) + mz(X(25) + 10, 522, '约 1.3 s 后到画框', fs=13)
          + mz(X(25) + 10, 544, '近层快 10%、字大 8%', fs=13)
          + mz(X(25) + 10, 566, '远层慢 10%、字小 8%', fs=13))
    # edge crops: the same comment crossing the picture's right edge, inside vs cross
    def crop(x, clip, title, lines):
        w, edge = 560, 300
        txt = '<span class="dmi" style="left:{l}px">这雾拍得太绝了</span>'
        if clip:
            inner = (f'<div class="pc" style="width:{edge}px">'
                     f'<div class="abs" style="left:0;top:0;width:{edge}px;height:80px;'
                     f'-webkit-mask-image:linear-gradient(90deg,#000 {edge - 30}px,transparent {edge}px);'
                     f'mask-image:linear-gradient(90deg,#000 {edge - 30}px,transparent {edge}px)">{txt.format(l=200)}</div></div>')
        else:
            inner = f'<div class="pc" style="width:{edge}px"></div>{txt.format(l=200)}'
        inner += f'<div class="pe" style="left:{edge - 1}px;top:0;height:80px"></div>'
        out = f'<div class="crop" style="left:{x}px;top:818px;width:{w}px">{inner}</div>'
        out += f'<div class="cap" style="left:{x}px;top:788px;width:{w}px"><b>{title}</b></div>'
        out += ''.join(mz(x + w + 14, 818 + 24 * k, t, fs=13) for k, t in enumerate(lines))
        return out
    h += crop(40, True, '屏内（今天）：字到画框边就被切掉', ('浮在前面的字被画框挡住', '→ 大脑把它放回框里', '→ 视差被压回屏幕'))
    h += crop(820, False, '跨屏：字整条越过画框', ('画框比字远，挡不到它', '→ 没有窗口冲突', '→ 字一直浮在前面'))
    return h


def st_depth():
    T = 'stroke="#0f1013" stroke-width="5" paint-order="stroke" stroke-linejoin="round"'
    sv = ['<svg class="diag" width="1600" height="1000" style="z-index:11">', '<rect width="1600" height="1000" fill="#0f1013"/>']
    # ---- top view: eye at (520, 940), 1 m = 200 px
    ex, ey, m = 520, 940, 200
    pt = lambda a, r: (ex + r * m * math.sin(math.radians(a)), ey - r * m * math.cos(math.radians(a)))

    def arc(r, a0, a1, col, w, dash='', op=1):
        p0, p1 = pt(a0, r), pt(a1, r)
        da = f' stroke-dasharray="{dash}"' if dash else ''
        return (f'<path d="M{p0[0]:.0f} {p0[1]:.0f} A{r * m:.0f} {r * m:.0f} 0 0 1 {p1[0]:.0f} {p1[1]:.0f}" fill="none" '
                f'stroke="{col}" stroke-width="{w}" stroke-opacity="{op}"{da}/>')

    def ln(a, r, col, w=1.5, dash=''):
        x2, y2 = pt(a, r)
        da = f' stroke-dasharray="{dash}"' if dash else ''
        return f'<line x1="{ex}" y1="{ey}" x2="{x2:.0f}" y2="{y2:.0f}" stroke="{col}" stroke-width="{w}"{da}/>'

    def tx(x, y, col, t, anc='start', fs=15):
        return f'<text x="{x:.0f}" y="{y:.0f}" fill="{col}" font-size="{fs}" text-anchor="{anc}" {T}>{t}</text>'
    sv.append('<text x="40" y="104" fill="#fff" font-size="22" font-weight="600">纵深 · 俯视（50° 屏幕，3 m，漂浮感 35%，层次中）</text>')
    sv.append('<text x="40" y="132" fill="#a6a9b0" font-size="15">1 m = 200 px。中层是真实几何（以人为中心的柱面，r = 1.95 m）；远、近两层靠视差在它前后 30 cm</text>')
    for a in (-35, 35):
        sv.append(ln(a, 3.05, '#7FD7FF', 1.5, '6 6'))
    for a in (-25, 25):
        sv.append(ln(a, 3.31, '#5d6068', 1.5))
    hw = 3 * math.tan(math.radians(25))
    sv.append(f'<line x1="{ex - hw * m:.0f}" y1="{ey - 3 * m}" x2="{ex + hw * m:.0f}" y2="{ey - 3 * m}" stroke="#8d9aa6" stroke-width="8"/>')
    sv.append(f'<rect x="{ex - 60}" y="{ey - 2.93 * m - 3:.0f}" width="120" height="6" rx="3" fill="#FFD86B"/>')
    for r in (2.77, 2.48, 2.25):
        sv.append(arc(r, -8, 8, '#a6a9b0', 2, '2 5', .55))
    sv.append(arc(2.25, -35, 35, '#F3F3F1', 2, '3 6', .6))
    sv.append(arc(1.95, -35, 35, '#F3F3F1', 5))
    sv.append(arc(1.65, -35, 35, '#F3F3F1', 2, '3 6', .6))
    for r, spots in ((2.25, (-29, -6, 17)), (1.95, (-20, 4, 22)), (1.65, (-26, -12, 12))):
        for a in spots:
            sv.append(arc(r, a, a + 7, '#F3F3F1', 8, '', .95))
    for a0, a1 in ((-35, -31), (31, 35)):
        sv.append(arc(1.95, a0, a1, '#7FD7FF', 8))
    sv.append(arc(1.5, -42, 42, '#EE8577', 2, '8 6'))
    bw = 1.4 * math.tan(math.radians(20))
    sv.append(f'<line x1="{ex - bw * m:.0f}" y1="{ey - 1.4 * m:.0f}" x2="{ex + bw * m:.0f}" y2="{ey - 1.4 * m:.0f}" stroke="#a6a9b0" stroke-width="6"/>')
    sv.append(f'<circle cx="{ex - 7}" cy="{ey}" r="5" fill="#ECECEE"/><circle cx="{ex + 7}" cy="{ey}" r="5" fill="#ECECEE"/>')
    # labels: distances on the left end of each arc
    for r, col, t in ((2.25, '#F3F3F1', '远层 2.25 m · 0.40° · 前 75 cm'), (1.95, '#F3F3F1', '中层 1.95 m · 0.65° · 前 1.05 m'),
                      (1.65, '#F3F3F1', '近层 1.65 m · 0.98° · 前 1.35 m')):
        x, y = pt(-35, r)
        sv.append(tx(x - 14, y + 5, col, t, 'end'))
    x, y = pt(-42, 1.5)
    sv.append(tx(x - 10, y + 10, '#EE8577', '下限 1.5 m（且 ≤ 1.5°）', 'end'))
    sv.append(tx(ex, ey - 1.4 * m + 28, '#a6a9b0', '控制条 1.4 m', 'middle'))
    sv.append(tx(ex - hw * m - 12, ey - 3 * m + 5, '#8d9aa6', '画面 3.0 m', 'end'))
    sv.append(tx(ex, ey - 2.93 * m + 26, '#FFD86B', '字幕：贴着画面（内容 + 0.10°）', 'middle', 14))
    sv.append(tx(ex, ey - 2.62 * m + 22, '#a6a9b0', '点线 = 旧出厂 2.77 / 2.48 / 2.25 m', 'middle', 14))
    x, y = pt(35, 3.05)
    sv.append(tx(x + 4, y - 6, '#7FD7FF', '弹幕区 ±35°', 'middle', 14))
    x, y = pt(25, 3.31)
    sv.append(tx(x + 10, y - 16, '#a6a9b0', '画框 ±25°', 'middle', 14))
    x, y = pt(35, 1.95)
    sv.append(tx(x + 14, y + 5, '#7FD7FF', '两端 4° 羽化', 'start', 14))
    # ---- right: the same default at 2 / 3 / 5 m, metres to scale (1 m = 115 px)
    nx, nm = 950, 115
    sv.append(f'<text x="{nx - 30}" y="104" fill="#fff" font-size="22" font-weight="600">2 / 3 / 5 m 的出厂值（同一个 35%）</text>')
    sv.append(f'<text x="{nx - 30}" y="132" fill="#a6a9b0" font-size="15">人（左）到画面（右），1 m = 115 px · 实心 = 新 · 空心 = 旧 · 红 = 1.5 m 下限</text>')
    rowsd = [(2, (1.70, 1.60, 1.50), (1.90, 1.76, 1.64), '1.70 / 1.60 / 1.50 m', '0.32° / 0.45° / 0.60°',
              '下限挡住：层次减半，三层在 15 / 20 / 25%'),
             (3, (2.25, 1.95, 1.65), (2.77, 2.48, 2.25), '2.25 / 1.95 / 1.65 m', '0.40° / 0.65° / 0.98°',
              '中层在画面前 1.05 m（约三分之一）'),
             (5, (3.75, 3.25, 2.75), (4.39, 3.71, 3.22), '3.75 / 3.25 / 2.75 m', '0.24° / 0.39° / 0.59°',
              '离画面 1.25–2.25 m')]
    for k, (D, new, old, dl, pl, note) in enumerate(rowsd):
        y = 210 + k * 112
        sv.append(f'<text x="{nx - 30}" y="{y - 26}" fill="#fff" font-size="16" font-weight="600">{D} m</text>')
        sv.append(f'<text x="{nx + 10}" y="{y - 26}" fill="#a6a9b0" font-size="14">{note}</text>')
        sv.append(f'<line x1="{nx}" y1="{y}" x2="{nx + D * nm}" y2="{y}" stroke="#3a3d43" stroke-width="2"/>')
        sv.append(f'<circle cx="{nx}" cy="{y}" r="6" fill="#ECECEE"/>')
        sv.append(f'<line x1="{nx + D * nm}" y1="{y - 14}" x2="{nx + D * nm}" y2="{y + 14}" stroke="#8d9aa6" stroke-width="6"/>')
        sv.append(f'<line x1="{nx + 1.5 * nm}" y1="{y - 16}" x2="{nx + 1.5 * nm}" y2="{y + 16}" stroke="#EE8577" stroke-width="2" stroke-dasharray="4 3"/>')
        for d in old:
            sv.append(f'<circle cx="{nx + d * nm:.0f}" cy="{y}" r="5" fill="none" stroke="#a6a9b0" stroke-width="1.5"/>')
        for d in new:
            sv.append(f'<circle cx="{nx + d * nm:.0f}" cy="{y}" r="6" fill="#F3F3F1"/>')
        mid = max(nx + new[1] * nm, nx + 90)
        sv.append(f'<text x="{mid:.0f}" y="{y + 32}" fill="#F3F3F1" font-size="14" text-anchor="middle" {T}>{dl}</text>')
        sv.append(f'<text x="{mid:.0f}" y="{y + 50}" fill="#a6a9b0" font-size="13" text-anchor="middle" {T}>{pl}</text>')
    sv.append('</svg>')
    card = ('<h3>漂浮感 = 浮到屏幕到人这段距离的几成</h3>'
            '<p><span class="k">d = D × (1 − f)　φ = IPD ÷ D × f ÷ (1 − f)</span><br>'
            '远层 f − s，中层 f，近层 f + s。出厂 f = 35%（0–50%，每格 5%）；层次 s：关 0 / 浅 5 / <b>中 10</b> / 深 15%。</p>'
            '<table class="num"><tr><td>下限</td><td>近层 ≥ 1.5 m 且 ≤ 1.5°。放不下：层次减半 → 三层后退 → 叠在下限上</td></tr>'
            '<tr><td>自动</td><td>远层至少在画面内容前 0.15°：画面凸出来时三层一起往前推，弹幕不沉到画面后面</td></tr>'
            '<tr><td>线索</td><td>几何放在中层的真实距离上（头动有真实视差）；近层字 ×1.08、快 10%，远层 ×0.92、慢 10%；影子可选</td></tr>'
            '<tr><td>屏内</td><td>最多 10%、层次最多浅：被画框切的字浮得越高越难看</td></tr></table>')
    return ''.join(sv) + f'<div class="spec sm" style="left:920px;top:550px;width:650px">{card}</div>'


def mini(x, y, kind):
    """Overview at 1 deg = 5 px over a 110 x 64 deg field; centre of the screen at (275, 160)."""
    s = 5
    mx = lambda th: 275 + th * s
    my = lambda el: 160 - el * s
    h = (f'<div class="eye" style="top:160px"></div>'
         f'<div class="fov" style="left:{mx(-52.5):.0f}px"></div><div class="fov" style="left:{mx(52.5):.0f}px"></div>'
         f'<div class="pic" style="left:{mx(-25):.0f}px;top:{my(14):.0f}px;width:{50 * s}px;height:{28 * s}px">{scene("harbor")}</div>')

    def zr(th, top, bot, n, cls=''):
        lines = ''.join(f'<i style="left:{12 + (j * 67) % (th * 2 * s - 90):.0f}px;top:{4 + (j % n) * 9.1:.0f}px;width:{38 + (j * 23) % 40}px"></i>'
                        for j in range(n * 3))
        return (f'<div class="zr{cls}" style="left:{mx(-th):.0f}px;top:{my(top):.0f}px;width:{th * 2 * s:.0f}px;'
                f'height:{(top - bot) * s:.0f}px">{lines}</div>')
    bar_top = -15.3
    if kind == 'cross':
        h += zr(35, 14, 0, 7)
    elif kind == 'inside':
        h += zr(25, 14, 0, 7, ' clip')
    elif kind == 'above':
        h += zr(29, 21, 15, 3)
    else:
        h += zr(29, -15, -21, 3)
        bar_top = -22.3
    h += f'<div class="cb" style="left:{mx(-20):.0f}px;top:{my(bar_top):.0f}px;width:{40 * s}px;height:{5.6 * s:.0f}px"></div>'
    ok = {'cross': '<span class="ok y">跨过画框 · 浮在前面</span>', 'inside': '<span class="ok n">被画框切 · 只浮一点</span>',
          'above': '<span class="ok y">不挡画面</span>', 'below': '<span class="ok y">不挡画面</span>'}[kind]
    return f'<div class="mini" style="left:{x}px;top:{y}px;width:550px;height:320px">{h}{ok}</div>'


def st_presets():
    xs, ys = (40, 620), (96, 520)
    data = [
        ('cross', '跨屏（出厂）', '竖直在上半屏，左右越过画框各 10°，宽 70°。浮在画面前 0.75–1.35 m。'),
        ('above', '上方', '画面上沿外 1°：+15° 到 +21°，宽 58°，可拉到 100°，3 行。'),
        ('below', '下方', '画面下沿外 1°：−15° 到 −21°，3 行。控制条跟着下沉 7°（灰条）。'),
        ('inside', '屏内', '今天的样子：到画框为止（红框 = 被画框切），最多浮 10%。'),
    ]
    h = ''
    for k, (kind, name, note) in enumerate(data):
        x, y = xs[k % 2], ys[k // 2]
        h += mini(x, y, kind)
        h += f'<div class="cap" style="left:{x}px;top:{y + 328}px;width:550px"><b>{name}</b> · {note}</div>'
    h += mz(40, 62, '每格 1° = 5 px · 视野画 110° × 64° · 点线 = PICO 4 水平视场 ±52.5° · 灰条 = 控制条')
    card = ('<h3>四个位置</h3>'
            '<table class="num"><tr><th></th><th>宽</th><th>竖直</th><th>深度</th></tr>'
            '<tr><td>跨屏</td><td>S + 20°</td><td>区域</td><td>35%</td></tr>'
            '<tr><td>上方</td><td>S + 8°</td><td>3 行</td><td>35%</td></tr>'
            '<tr><td>下方</td><td>S + 8°</td><td>3 行</td><td>35%</td></tr>'
            '<tr><td>屏内</td><td>= S</td><td>区域</td><td>≤ 10%</td></tr></table>'
            '<p style="margin-top:8px">S = 屏幕宽。区域 = 全屏 / 半屏 / 1/4，跨屏和屏内共用。</p>'
            '<h4>为什么跨屏是出厂</h4><p>浮在前面的字被画框切断，大脑只能把它放回框里，视差被压回屏幕。'
            '跨屏让字在画框外进出，画框永远切不到它。</p>'
            '<h4>环绕去哪了</h4><p>并进宽度：上方能拉到 100°。单列一个位置只是多一个名字。</p>'
            '<h4>每个位置记住自己的微调</h4><p>跨屏存宽度；上方、下方各存宽度、离画面、行数。</p>')
    h += f'<div class="spec" style="left:1196px;top:84px;width:374px">{card}</div>'
    return h


def st_above():
    v = 40
    h = screen() + subt()
    h += zone(29, 20.96, 3, ABOVE_ITEMS, outline=None, top_fixed='前方高能预警')
    h += (mz(X(29) + 12, Y(20.96) - 2, '+21.0°') + mz(X(29) + 12, Y(15) - 22, '+15.0°')
          + mz(X(25) + 12, Y(14) + 4, '画面上沿 +14°')
          + mz(X(-29), Y(20.96) - 34, '宽 58° = 屏幕 50° + 两边各 4°；可以一直拉到 100°（原来的「环绕」并进这里）')
          + mz(60, Y(15) + 14, '三层深度（3 m）：') + mz(60, Y(15) + 40, '远 2.25 m') + mz(60, Y(15) + 66, '中 1.95 m')
          + mz(60, Y(15) + 92, '近 1.65 m'))
    h += (mz(940, 640, '画面完全露出来：弹幕都在上沿外面')
          + mz(940, 668, '深度和跨屏同一组：漂浮感 35%、层次中')
          + mz(940, 696, '整条在画面外：「内容」按 0，只按漂浮感放，不往前推')
          + mz(304, 800, '字幕留在画面里（下沿上方 2°），贴着画面')
          + mz(X(-29), Y(15) + 10, '顶部弹幕：从第 1 行往下排，以屏幕中心为中'))
    return f'<div class="vshift" style="transform:translateY({v}px)">{h}</div>'


def st_below():
    v = -120
    items = [(0, 120, '这里配乐绝了', None), (0, 640, '下集预告呢', None),
             (1, 20, '有人 2026 年还在看吗', None), (1, 560, '原来他早就知道', '#FFA8BA'), (1, 980, '泪目', None),
             (2, 300, '镜头一直在晃', None), (2, 760, '好安静的一段', None)]
    h = screen() + subt()
    h += zone(29, -15, 3, items, outline=None)
    h += f'<div class="abs" style="left:0;top:0;width:1600px;height:1000px;transform:translateY({7 * DEG}px);z-index:6">{bar(dm="on", src="小站")}</div>'
    h += (mz(X(29) + 12, Y(-15) - 6, '−15.0°') + mz(X(29) + 12, Y(-20.96) - 14, '−21.0°')
          + mz(X(20) + 12, Y(-22.3) + 4, '控制条 −22.3° … −27.9°（原来 −15.3° … −20.9°）')
          + mz(X(20) + 12, Y(-22.3) + 32, '俯角限制 10–30° 不变；下沿下限 −23° 就是为了它')
          + mz(X(-29), Y(-15) - 34, '离画面 1.0° · 下方不能往画面里压：那里是字幕'))
    h += (mz(980, Y(14) + 20, '视线在这张图里往下移了 6°（画面整体上移）')
          + mz(980, Y(14) + 48, '自然视线本来就在平视以下 10–15°：下方最省力')
          + mz(40, 300, '提示 / 读数槽位：') + mz(40, 326, '降到弹幕区下沿下 2.7°')
          + mz(40, 352, '弹出卡片跟控制条下沉'))
    return f'<div class="vshift" style="transform:translateY({v}px)">{h}</div>'


def st_pal1():
    p = pal('弹幕', page_p1(hov=1), 40, 100, s=.6)
    p += pal('3D', page_3d(hov=2), 40, 600, s=.36)
    p += readout(430, 672, 'dist', '漂浮感 35%', '· 中层 1.95 m · 画面 3.0 m')
    meas = (mz(40, 66, '弹幕 · 第 1 页 · 贴图按 0.6 显示 · 射线在「上方」上')
            + mz(40, 568, '3D 页 · 漂浮感（0.36）')
            + mz(430, 748, '改漂浮感、层次时：读数在提示槽位，写中层离眼几米')
            + mz(430, 776, '同时远、中、近各放一条会动的预览')
            + mz(430, 804, '刻度在 0、10%（屏内上限）、35%（出厂）')
            + mz(430, 832, '屏内时显示 10%，读数写「屏内上限」，存的值不变'))
    card = ('<h3>弹幕 · 第 1 页</h3>'
            '<table><tr><td>弹幕</td><td>开 / 关（不变）</td></tr>'
            '<tr><td>位置</td><td><b>跨屏</b> / 上方 / 下方 / 屏内。4 个选项各 142 texel，每个 2 个字。改了立即生效：'
            '正在飞的弹幕 200 ms 淡出，新的按新位置出发。不在跨屏时有复位钮，按下回到跨屏</td></tr>'
            '<tr><td>不透明</td><td>20–100%（不变）</td></tr>'
            '<tr><td>更多</td><td>进第 2 页「弹幕区」</td></tr></table>'
            '<h4>远近在 3D 页</h4><p>漂浮感（自动 + 0–50%）和层次（关 / 浅 / 中 / 深）留在 3D 页：它们本身就是纵深，'
            '而且「自动」跟 3D 强度联动。漂浮感现在的单位是「浮到屏幕到人这段距离的几成」，同一个 35% 在 2 / 3 / 5 m 下看起来一样。</p>'
            '<h4>三页</h4><p>1 常用 → 2 弹幕区 → 3 外观（字号 · 速度 · 屏蔽）。左手摇杆上下按顺序翻页，到头连振两下。</p>'
            '<h4>片源没有弹幕</h4><p>第 1 行写「这个片源没有弹幕 · 下面的设置对所有片子生效」，其余行照常能改，并出预览。</p>')
    return p + meas + f'<div class="spec" style="left:880px;top:84px;width:690px">{card}</div>'


def st_pal2():
    p = pal('弹幕', page_p2(hov=0), 40, 100, s=.6)
    p += pal('弹幕', page_p2(hov=-1, pos='上方', width='58°', wfrac=0), 40, 600, s=.36)
    p += pal('弹幕', page_p2(hov=-1, pos='屏内'), 430, 600, s=.36)
    caps = (mz(40, 66, '第 2 页 · 弹幕区（跨屏）· 贴图按 0.6 显示')
            + mz(40, 568, '上方 / 下方时')
            + mz(430, 568, '屏内时')
            + mz(40, 886, '第 4 行分两半，各 488 × 144：左回第 1 页，右去第 3 页（字号 · 速度 · 屏蔽）'))
    card = ('<h3>弹幕 · 第 2 页「弹幕区」</h3>'
            '<table class="num"><tr><th></th><th>跨屏</th><th>上方 / 下方</th><th>屏内</th></tr>'
            '<tr><td>1</td><td>宽度 70°</td><td>宽度 58°</td><td>灰</td></tr>'
            '<tr><td>2</td><td>区域</td><td>离画面 1.0°</td><td>区域</td></tr>'
            '<tr><td>3</td><td>灰：深度</td><td>行数 3</td><td>灰：深度</td></tr></table>'
            '<p style="margin-top:8px">宽度 S + 8° … min(S + 50°, 100°)，每格 2°。跨屏刻度在 S + 8、S + 20（出厂）、最宽；'
            '上方、下方在 S + 8（出厂）、S + 40、最宽。离画面：上方 −3.0 … +6.0°，下方 +0.5 … +6.0°。行数 1–5。</p>'
            '<h4>跨屏为什么最窄 S + 8°</h4><p>两端各 4° 淡入淡出，再窄字就要在画框边上才出现，又被画框切。</p>'
            '<h4>复位</h4><p>每一行复位回到<b>当前位置的预设值</b>（跨屏宽度回到 S + 20°）。右手摇杆按下也是复位。</p>'
            '<h4>被夹住时</h4><p>显示实际值，存的值不变：「60° · 不支持曲面」「压住 2.6° · 屏幕太大」。</p>'
            '<h4>距离仍不单设</h4><p>远近就是 3D 页的漂浮感，读数直接写米。再加一个距离，就有两个旋钮改同一件事。</p>')
    return p + caps + f'<div class="spec" style="left:830px;top:84px;width:740px">{card}</div>'


def st_adjust():
    h = screen()
    h += xzone(37, XSAMPLES, outline='grab', edges=True)
    h += readout(560, Y(-18) - 28, 'size', '宽 74°', '· 跨屏 · 半屏', w=480)
    h += pal('弹幕', page_p2(hov=-1, width='74°', wfrac=16 / 42, changing=0), 20, 560, s=.37, hb='pinned')
    h += ray(X(31), Y(8))
    h += (mz(X(-37), 150, '拖着：白色实线 + 四角角标。暂停中，每行一条预览，按各自层的速度移动')
          + mz(X(-37), 178, '跨屏只能改宽度：竖直由区域决定（在调色板里改）')
          + mz(X(31) - 380, Y(8) + 26, '射线在伸出画框的那段上 · 按住握把或扳机')
          + mz(X(31) - 380, Y(8) + 54, '右摇杆左右 = 宽度（满推 20°/s）· 松开保存 · B 撤销')
          + mz(940, 560, '只有调色板停在弹幕标签时，弹幕区才接受射线')
          + mz(940, 588, '和画面重叠的部分算画面：扳机单击照样暂停')
          + mz(940, 616, '经过 S + 8、S + 20、最宽：15 ms 振动并停 300 ms')
          + mz(1050, Y(-18) - 24, '读数在提示槽位；控制条隐藏')
          + mz(410, 700, '正在改的那一行提亮，数值跟着变'))
    return h


def st_passthrough():
    h = screen() + subt()
    h += xzone(35, CROSS_ITEMS, top_fixed='前方高能预警', backing=(0, .40), edges=True)
    h += (mz(X(-35), 150, '← 左边衬底关：窗户前、白墙前读不清')
          + mz(X(25), 150, '自动衬底 40%，只画在画框外的那段 →'))
    card = ('<h3>透视时，伸出画框的那两段要垫底</h3>'
            '<table><tr><th>环境</th><th>自动衬底</th></tr>'
            '<tr><td>透视</td><td><b>40%</b>：#0E0F12，四边 2° 软边，只画在画面外的部分（跨屏时是两端，上方、下方时是整条）</td></tr>'
            '<tr><td>调暗</td><td>播放时 0（调暗层 58% 已经压住房间）；暂停时调暗层降到 14%，衬底升到 30%</td></tr>'
            '<tr><td>影院 / 纯黑</td><td>0：背景本来就暗</td></tr></table>'
            '<p>不透明度 = 40% × (1 − 调暗层 ÷ 58%)，和调暗层一起 300 ms 过渡。画进弹幕自己的两张贴图，不加层。'
            '画面上那段不垫：画面本身就是底。设置里可以改成「关」或「开」（固定 40%）。</p>')
    return h + f'<div class="spec sm" style="left:20px;top:640px;width:1000px">{card}</div>'


def st_limits():
    T = 'stroke="#0f1013" stroke-width="5" paint-order="stroke" stroke-linejoin="round"'
    sv = ['<svg class="diag" width="1600" height="1000" style="z-index:11">',
          '<rect width="1600" height="1000" fill="#0f1013"/>']
    t = lambda a: math.tan(math.radians(a))

    def tx(x, y, col, s, anc='start', fs=15):
        return f'<text x="{x:.0f}" y="{y:.0f}" fill="{col}" font-size="{fs}" text-anchor="{anc}" {T}>{s}</text>'
    # ---- side view: eye at (60, 520), 1 m = 180 px
    ex, ey, m = 60, 520, 180

    def ray_line(a, d, col, w=1.5, dash=''):
        da = f' stroke-dasharray="{dash}"' if dash else ''
        return f'<line x1="{ex}" y1="{ey}" x2="{ex + d * m:.0f}" y2="{ey - d * m * t(a):.0f}" stroke="{col}" stroke-width="{w}"{da}/>'

    def vseg(d, a0, a1, col, w, dash=''):
        da = f' stroke-dasharray="{dash}"' if dash else ''
        return (f'<line x1="{ex + d * m:.0f}" y1="{ey - d * m * t(a0):.0f}" x2="{ex + d * m:.0f}" y2="{ey - d * m * t(a1):.0f}" '
                f'stroke="{col}" stroke-width="{w}" stroke-linecap="round"{da}/>')
    X = lambda d: ex + d * m
    Yd = lambda d, a: ey - d * m * t(a)
    sv.append('<text x="40" y="104" fill="#fff" font-size="22" font-weight="600">侧视：上下和远近（50° 屏幕，3 m）</text>')
    sv.append('<text x="40" y="132" fill="#a6a9b0" font-size="15">角度从屏幕中心方向量起。1 m = 180 px</text>')
    sv.append(ray_line(0, 3.1, '#3a3d43', 1, '4 5'))
    sv.append(ray_line(24, 3.1, '#EE8577', 2, '8 6'))
    sv.append(ray_line(-23, 3.1, '#EE8577', 2, '8 6'))
    sv.append(ray_line(-30, 2.0, '#a6a9b0', 1.5, '3 5'))
    sv.append(vseg(1.5, 30, -30, '#EE8577', 2, '4 4'))
    sv.append(vseg(3.0, 14, -14, '#8d9aa6', 8))
    for d in (2.25, 1.65):
        sv.append(vseg(d, 0.7, 13.5, '#F3F3F1', 2, '3 5'))
    sv.append(vseg(1.95, 0.7, 13.5, '#F3F3F1', 6))
    sv.append(vseg(1.95, 15, 20.96, '#7FD7FF', 4, '6 5'))
    sv.append(vseg(1.95, -15, -20.96, '#7FD7FF', 4, '6 5'))
    sv.append(vseg(1.4, -15.3, -20.9, '#5d6068', 6))
    sv.append(f'<circle cx="{ex}" cy="{ey}" r="7" fill="#ECECEE"/>')
    sv.append(tx(X(3.1) + 8, Yd(3.1, 24) + 4, '#EE8577', '上方上沿 ≤ +24°'))
    sv.append(tx(X(3.1) + 8, Yd(3.1, -23) + 4, '#EE8577', '下方下沿 ≥ −23°'))
    sv.append(tx(X(3.0) + 12, ey + 5, '#8d9aa6', '画面 ±14°，3 m'))
    sv.append(tx(X(1.5), Yd(1.5, 30) - 10, '#EE8577', '近层下限 1.5 m', 'middle'))
    sv.append(tx(X(1.95) + 12, Yd(1.95, 18) + 5, '#7FD7FF', '上方 +15° … +21°'))
    sv.append(tx(X(1.95) + 12, Yd(1.95, -18) + 5, '#7FD7FF', '下方 −15° … −21°'))
    sv.append(tx(X(1.65) - 2, ey + 28, '#F3F3F1', '跨屏三层 1.65 / 1.95 / 2.25 m'))
    sv.append(tx(X(1.4) + 10, Yd(1.4, -15.3) + 4, '#a6a9b0', '控制条 1.4 m', 'start', 14))
    sv.append(tx(X(2.0) - 6, Yd(2.0, -30) + 22, '#a6a9b0', '俯角 30°', 'middle', 14))
    # ---- top view: eye at (1215, 930), 1 m = 130 px
    tx0, ty0, mm = 1215, 930, 130
    sv.append(f'<text x="880" y="{ty0 - 3 * mm - 40:.0f}" fill="#fff" font-size="22" font-weight="600">俯视：宽度和形状</text>')
    pt = lambda a, r: (tx0 + r * mm * math.sin(math.radians(a)), ty0 - r * mm * math.cos(math.radians(a)))

    def arc(r, a0, a1, col, w, dash=''):
        q0, q1 = pt(a0, r), pt(a1, r)
        da = f' stroke-dasharray="{dash}"' if dash else ''
        return (f'<path d="M{q0[0]:.0f} {q0[1]:.0f} A{r * mm:.0f} {r * mm:.0f} 0 0 1 {q1[0]:.0f} {q1[1]:.0f}" fill="none" '
                f'stroke="{col}" stroke-width="{w}"{da}/>')
    for a, col, dash in ((-52.5, '#a6a9b0', '3 5'), (52.5, '#a6a9b0', '3 5'), (-50, '#EE8577', '8 6'), (50, '#EE8577', '8 6')):
        x2, y2 = pt(a, 2.6)
        sv.append(f'<line x1="{tx0}" y1="{ty0}" x2="{x2:.0f}" y2="{y2:.0f}" stroke="{col}" stroke-width="1.5" stroke-dasharray="{dash}"/>')
    hw = 3 * t(25)
    sv.append(f'<line x1="{tx0 - hw * mm:.0f}" y1="{ty0 - 3 * mm}" x2="{tx0 + hw * mm:.0f}" y2="{ty0 - 3 * mm}" stroke="#8d9aa6" stroke-width="7"/>')
    r = 1.95
    sv.append(arc(r, -50, 50, '#7FD7FF', 2, '6 5'))
    fw = r * t(35)
    sv.append(f'<line x1="{tx0 - fw * mm:.0f}" y1="{ty0 - r * mm:.0f}" x2="{tx0 + fw * mm:.0f}" y2="{ty0 - r * mm:.0f}" '
              'stroke="#EE8577" stroke-width="2" stroke-dasharray="4 5"/>')
    sv.append(arc(r, -35, 35, '#F3F3F1', 5))
    for a0, a1 in ((-35, -31), (31, 35)):
        sv.append(arc(r, a0, a1, '#7FD7FF', 8))
    sv.append(arc(1.5, -45, 45, '#EE8577', 1.5, '3 4'))
    sv.append(f'<circle cx="{tx0}" cy="{ty0}" r="7" fill="#ECECEE"/>')
    q = pt(-50, 2.6)
    sv.append(tx(q[0] - 8, q[1] + 4, '#EE8577', '上限 ±50°', 'end'))
    q = pt(52.5, 2.6)
    sv.append(tx(q[0] + 8, q[1] + 4, '#a6a9b0', '视场 ±52.5°'))
    sv.append(tx(tx0, ty0 - 3 * mm - 16, '#8d9aa6', '画面 50°，3 m（平面）', 'middle'))
    sv.append(tx(tx0, ty0 - r * mm - 12, '#EE8577', '换成平面：两端 2.38 m，远 22%', 'middle', 14))
    sv.append(tx(tx0, ty0 - r * mm - 38, '#F3F3F1', '跨屏 70°：以人为中心的柱面，r = 1.95 m', 'middle'))
    sv.append(tx(tx0 - 105, ty0 - 1.5 * mm + 12, '#7FD7FF', '上方最宽 100°', 'middle', 14))
    sv.append(tx(tx0 + 137, ty0 - 1.5 * mm + 18, '#7FD7FF', '两端 4° 羽化', 'end', 14))
    sv.append(tx(tx0, ty0 - 1.5 * mm + 24, '#EE8577', '1.5 m', 'middle', 14))
    sv.append('</svg>')
    card = ('<h3>舒适限制（硬限制，超过就夹住）</h3>'
            '<table class="num"><tr><td>近层</td><td colspan="3">≥ 1.5 m 且相对画面 ≤ 1.5°（原来 1.6 m / 1.0°）</td></tr>'
            '<tr><td>宽度</td><td>≤ 100°；跨屏 ≥ S + 8°</td><td>羽化</td><td>两端各 4°</td></tr>'
            '<tr><td>上沿</td><td>上方 ≤ +24°；轨道 ≤ +18°</td><td>下沿</td><td>下方 ≥ −23°</td></tr>'
            '<tr><td>速度</td><td>中层按屏幕宽算；近层 ≤ 12°/s</td><td>行数</td><td>≤ 5</td></tr></table>'
            '<p style="margin-top:6px">深度放不下：层次减半 → 三层后退 → 叠在下限上。上方、下方放不下：宽度 → 2 行 → 离画面 0 → 压进画面 3° → 1 行。'
            '跨屏放不下：只收宽度。都只改显示，存的值不变。</p>')
    return ''.join(sv) + f'<div class="spec sm" style="left:860px;top:96px;width:710px">{card}</div>'


def st_settings():
    def sl(frac, ticks=()):
        tk = ''.join(f'<i style="left:{f * 100:.1f}%"></i>' for f in ticks)
        return f'<span class="sl2"><b style="width:{frac * 100:.1f}%"></b>{tk}<u style="left:{frac * 100:.1f}%"></u></span>'

    def ctl(v, frac, ticks=()):
        return f'<span class="vnum">{v}</span>{sl(frac, ticks)}'
    cats = ['播放与 3D', '屏幕与环境', '弹幕与字幕', '投屏', '手柄与手势', '播放源', '隐私', '关于']
    side = ('<div class="abs list" style="left:40px;top:40px;width:344px">'
            + ''.join(row(c, None, None, '', cls='c ' + ('sel' if c == '弹幕与字幕' else '')) for c in cats) + '</div>')
    rows = (row('弹幕位置', '跨屏从画框外飞进来', None, seg(list(POS), '跨屏', '上方'), cls='is-hover')
            + row('宽度', '越宽，弹幕从越远处飞进来', None, ctl('70°', 12 / 42, (0, 12 / 42, 1)))
            + row('区域', '上方、下方时换成离画面、行数', None, seg(['全屏', '半屏', '1/4'], '半屏'))
            + row('离屏衬底', '透视时垫一层淡暗底', None, seg(['自动', '关', '开'], '自动'))
            + row('弹幕影子', '在画面上投一层淡影子，浮起来更明显', None, '<span class="tog"></span>')
            + row('恢复弹幕位置默认', '回到跨屏，清掉各位置的微调', None, '<span class="btn sm">恢复</span>'))
    pane = (f'<div class="abs t-head" style="left:456px;top:40px">弹幕与字幕</div>'
            f'<div class="abs list" style="left:432px;top:100px;width:808px">{rows}</div>')
    panel = f'<div class="stage" style="z-index:5"><div class="panel">{side}{pane}</div><div class="handle"></div></div>'
    notes = (mz(160, 96, '2D 设置页 · 右栏「弹幕与字幕」：「弹幕」开关下面这 6 行（不透明、字号、速度、密度、屏蔽、字幕各项不变）')
             + mz(160, 870, '宽度、区域 / 离画面、行数改的是当前选中那个位置的值，和调色板同一个值；宽度按当前屏幕大小显示度数')
             + mz(160, 898, '「播放与 3D」里：漂浮感（自动 · 35%）、层次（中）。字幕贴着画面，不跟漂浮感'))
    return panel + notes


STATES = [
    ('cross', '跨屏', '跨屏（出厂）：弹幕从画框外飞进来，在画面前面飞过，画框不切字。'),
    ('depth', '纵深', '漂浮感 35%：3 m 屏幕时三层在 2.25 / 1.95 / 1.65 m。'),
    ('presets', '四个位置', '跨屏（出厂）、上方、下方、屏内。环绕并进宽度。'),
    ('above', '上方', '上方：画面上沿外 1°，3 行，宽 58°。画面完全露出来。'),
    ('below', '下方', '下方：最省力的不挡画面位置；控制条跟着下沉。'),
    ('pal1', '调色板 1', '弹幕第 1 页「位置」，和 3D 页的漂浮感。'),
    ('pal2', '调色板 2', '弹幕第 2 页「弹幕区」：三种位置下的三行。'),
    ('adjust', '调整中', '跨屏时拖伸出画框的那段：只改宽度。'),
    ('passthrough', '透视', '透视时伸出画框的那两段：自动衬底。'),
    ('limits', '舒适限制', '上下、远近、左右的硬限制，和柱面的理由。'),
    ('settings', '设置页', '2D 设置页「弹幕与字幕」里的同一组值。'),
]

LAYERS = {
    'cross': '6 / 16：调暗 1 · 画面 2 · 弹幕 2（几何在中层 1.95 m）· 字幕 1',
    'above': '6 / 16：调暗 1 · 画面 2 · 弹幕 2 · 字幕 1',
    'below': '10 / 16：调暗 1 · 画面 2 · 弹幕 2 · 字幕 1 · 控制条 1 · 射线 2 · 手柄 1',
    'adjust': '10 / 16：调暗 1 · 画面 2 · 弹幕 2（外框、预览画在里面）· 调色板 1 · 读数 1 · 射线 2 · 手柄 1',
    'passthrough': '5 / 16：画面 2 · 弹幕 2（衬底画在里面）· 字幕 1；透视时没有调暗层',
}


def dmzone_page():
    S = {
        'cross': st_cross(), 'depth': st_depth(), 'presets': st_presets(), 'above': st_above(), 'below': st_below(),
        'pal1': st_pal1(), 'pal2': st_pal2(), 'adjust': st_adjust(), 'passthrough': st_passthrough(),
        'limits': st_limits(), 'settings': st_settings(),
    }
    body = sprite() + ROOM + '<div class="vr"><div class="dimmer"></div>'
    for sid, html in S.items():
        html = html.replace('id="rg"', f'id="rg-{sid}"').replace('url(#rg)', f'url(#rg-{sid})')
        body += f'<div data-st="{sid}">{html}</div>'
    body += '</div>'
    links = ''.join(f'<a href="#{sid}">{label}</a>' for sid, label, _ in STATES)
    body += ('<div class="anno t"><b>弹幕区 · 跨屏与立体弹幕</b> <span>· ux-spec.md §6.13 · 头显视野 1° = 20 px（另有标注的除外）</span></div>'
             '<a class="anno home" href="index.html">总览</a>'
             + ''.join(f'<div class="anno layers" data-st="{k}">图层 {v}</div>' for k, v in LAYERS.items()) +
             f'<div class="anno st">状态：{links}</div>'
             + ''.join(f'<div class="anno note" data-st="{sid}">{n}</div>' for sid, _, n in STATES))
    return page('depth3d · 弹幕区（跨屏与立体弹幕）', body, 'cross', CSS)
