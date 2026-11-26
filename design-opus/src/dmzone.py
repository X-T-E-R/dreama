"""Danmaku zone (弹幕区): danmaku placed off the picture, above / below / around the screen. See ux-spec.md section 6.13.

Head-view states use the usual VR canvas (80 x 50 degrees, 1 degree = 20 px, gaze centre at 800, 500);
`wrap` and `presets` use a wider field at a smaller scale, written in each state. Palette pages are drawn at
texture size (1024 x 768) and scaled, exactly like vr-palette.html, and reuse its row helpers."""
from lib import ic, scene, page, ROOM, row, seg
from vr import screen, subt, bar, ray
from palette import (CSS as PAL_CSS, sprite, pal, r_seg, r_cont, r_why, r_link, r_msg, _row, mz, mzb)

DEG = 20                    # px per degree on the head view
CX, CY = 800, 500           # gaze centre
PITCH = 36.4                # track pitch: 1.4 deg x 1.3 = 1.82 deg
FEATHER = 80                # 4 deg feather at each end of an off-picture zone


def X(th):
    return CX + th * DEG


def Y(el):
    return CY - el * DEG


CSS = PAL_CSS + """
body[data-state=adjust] .vr .dimmer{opacity:.14}
body[data-state=passthrough] .vr .dimmer{opacity:0}
body[data-state=presets] .vr .dimmer,body[data-state=limits] .vr .dimmer,body[data-state=pal1] .vr .dimmer,
body[data-state=pal2] .vr .dimmer{opacity:.9}
.vshift{position:absolute;inset:0;z-index:2}
/* the zone: comments clipped and feathered at both ends; outline and backing drawn separately */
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
.ghostline{position:absolute;z-index:39;height:0;border-top:2px dashed #EE8577}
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
.mini .cb{position:absolute;border-radius:6px;background:rgba(160,164,172,.55)}
.mini .fov{position:absolute;top:0;bottom:0;width:0;border-left:2px dotted rgba(255,255,255,.22)}
.mini .eye{position:absolute;left:0;right:0;height:0;border-top:1px solid rgba(255,255,255,.12)}
.mini .ok{position:absolute;right:10px;top:8px;font:600 15px/1.4 "PingFang SC","Noto Sans SC",sans-serif;padding:2px 8px;border-radius:6px}
.mini .ok.y{background:rgba(143,227,176,.18);color:#8FE3B0}
.mini .ok.n{background:rgba(255,255,255,.08);color:#a6a9b0}
/* 2D settings rows */
.sl2{position:relative;width:240px;height:6px;border-radius:3px;background:rgba(255,255,255,.22);flex:none}
.sl2 b{position:absolute;left:0;top:0;bottom:0;border-radius:3px;background:rgba(236,236,238,.72)}
.sl2 u{position:absolute;top:-11px;width:28px;height:28px;margin-left:-14px;border-radius:14px;background:var(--text)}
.sl2 i{position:absolute;top:-7px;width:3px;height:20px;margin-left:-1px;border-radius:2px;background:rgba(255,255,255,.35)}
.row .vnum{font-size:26px;font-weight:600;min-width:120px;text-align:right;white-space:nowrap}
.row.dis .label,.row.dis .vnum{color:var(--text-3)}
"""

# ------------------------------------------------------------------ head-view pieces


def zone(th_half, el_top, rows, items, outline='idle', backing=0.0, feather=FEATHER, top_fixed=None, split_backing=None):
    """A danmaku zone centred on the screen azimuth. el_top is the zone's upper edge in degrees.
    items: (row, x inside the zone in px, text, colour). backing: 0..1 opacity of the soft dark backing.
    split_backing: draw the backing only on the right half (left half = backing off), for comparisons."""
    x, w = X(-th_half), th_half * 2 * DEG
    y, h = Y(el_top), rows * PITCH + 10
    out = ''
    if backing:
        if split_backing:
            out += (f'<div class="zbk" style="left:{x + w / 2 + 10:.0f}px;top:{y - 8:.0f}px;width:{w / 2 - 10:.0f}px;'
                    f'height:{h + 16:.0f}px;opacity:{backing}"></div>')
        else:
            out += (f'<div class="zbk" style="left:{x - 10:.0f}px;top:{y - 8:.0f}px;width:{w + 20:.0f}px;height:{h + 16:.0f}px;'
                    f'opacity:{backing}"></div>')
    mask = (f'-webkit-mask-image:linear-gradient(90deg,transparent 0,#000 {feather}px,#000 {w - feather:.0f}px,transparent {w:.0f}px);'
            f'mask-image:linear-gradient(90deg,transparent 0,#000 {feather}px,#000 {w - feather:.0f}px,transparent {w:.0f}px)')
    spans = ''
    for r, ix, t, col in items:
        c = f';color:{col}' if col else ''
        spans += f'<span class="dmi" style="left:{ix}px;top:{5 + r * PITCH:.0f}px{c}">{t}</span>'
    if top_fixed:
        spans += (f'<span class="dmi fx" style="left:{w / 2:.0f}px;top:5px;color:#FFD86B">{top_fixed}</span>')
    out += f'<div class="zn" style="left:{x:.0f}px;top:{y:.0f}px;width:{w:.0f}px;height:{h:.0f}px;{mask}">{spans}</div>'
    if outline:
        corners = '<i class="a"></i><i class="b"></i><i class="c"></i><i class="d"></i>' if outline == 'grab' else ''
        cls = {'idle': 'zo', 'hov': 'zo hov', 'grab': 'zo grab'}[outline]
        out += f'<div class="{cls}" style="left:{x - 4:.0f}px;top:{y - 4:.0f}px;width:{w + 8:.0f}px;height:{h + 8:.0f}px">{corners}</div>'
    return out


ABOVE_ITEMS = [
    (0, 40, '这雾拍得太绝了', None), (0, 900, '灯塔那段', None),
    (1, 160, 'BGM 是什么', None), (1, 610, '这个构图像油画', '#8FE3B0'),
    (2, 10, '从片头追到这里', None), (2, 380, '哈哈哈哈哈 ×12', None), (2, 820, '老船长好帅', None),
]

SAMPLES = [(0, 700, '弹幕预览', None), (1, 360, '从右边飞进来', None), (2, 90, '这一行离你最近', None)]


def readout(x, y, icon, main, rest, w=None):
    st = f'left:{x}px;top:{y}px' + (f';width:{w}px' if w else '')
    return f'<div class="rdo" style="{st}">{ic(icon, 24)}<b>{main}</b><span class="c2">{rest}</span></div>'


# ------------------------------------------------------------------ palette pages (texture px)


def r_split(i, left, right, hov=None):
    return _row(i, f'<div class="lk2"><span>{ic("chev-l")} {left}</span><span>{right} {ic("chev-r")}</span></div>', hov is not None)


def page_p1(hov=1, pos='上方', no_source=False):
    first = (r_msg(0, '这个片源没有弹幕 · 下面的设置对所有片子生效', strong=True) if no_source else
             r_seg(0, '弹幕', ('开', '关'), '开'))
    return [first,
            r_seg(1, '位置', ('屏内', '上方', '下方', '环绕'), pos, hv='环绕' if hov == 1 else None,
                  reset=pos != '屏内', hov=hov == 1),
            r_cont(2, '不透明', '80%', .75, ticks=(.75,), hov=hov == 2),
            r_link(3, '更多：弹幕区 · 字号 · 屏蔽', hov=hov == 3)]


def page_p2(hov=1, pos='上方', gap='1.5°', gap_frac=.5, changing=None):
    if pos == '屏内':
        return [r_why(0, '宽度', '屏内时和屏幕一样宽'),
                r_why(1, '离画面', '屏内时在画面里'),
                r_seg(2, '区域', ('全屏', '半屏', '1/4'), '半屏', hov=hov == 2),
                r_split(3, '返回', '字号 · 速度')]
    rows = [r_cont(0, '宽度', '58°', .16, ticks=(0, .16, .8, 1), hov=hov == 0),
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


def mini(x, y, kind):
    """Overview at 1 deg = 5 px over a 110 x 64 deg field; centre of the screen at (275, 160)."""
    s = 5
    mx = lambda th: 275 + th * s
    my = lambda el: 160 - el * s
    h = (f'<div class="eye" style="top:160px"></div>'
         f'<div class="fov" style="left:{mx(-52.5):.0f}px"></div><div class="fov" style="left:{mx(52.5):.0f}px"></div>'
         f'<div class="pic" style="left:{mx(-25):.0f}px;top:{my(14):.0f}px;width:{50 * s}px;height:{28 * s}px">{scene("harbor")}</div>')

    def zr(th, top, bot, n):
        lines = ''.join(f'<i style="left:{12 + (j * 67) % (th * 2 * s - 90):.0f}px;top:{4 + (j % n) * 9.1:.0f}px;width:{38 + (j * 23) % 40}px"></i>'
                        for j in range(n * 3))
        return (f'<div class="zr" style="left:{mx(-th):.0f}px;top:{my(top):.0f}px;width:{th * 2 * s:.0f}px;'
                f'height:{(top - bot) * s:.0f}px">{lines}</div>')
    bar_top = -15.3
    if kind == 'inside':
        h += zr(25, 14, 0, 7)
    elif kind == 'above':
        h += zr(29, 21, 15, 3)
    elif kind == 'below':
        h += zr(29, -15, -21, 3)
        bar_top = -22.3
    else:
        h += zr(45, 21, 15, 3)
    h += f'<div class="cb" style="left:{mx(-20):.0f}px;top:{my(bar_top):.0f}px;width:{40 * s}px;height:{5.6 * s:.0f}px"></div>'
    ok = '<span class="ok n">挡上半屏</span>' if kind == 'inside' else '<span class="ok y">不挡画面</span>'
    return f'<div class="mini" style="left:{x}px;top:{y}px;width:550px;height:320px">{h}{ok}</div>'


def st_presets():
    xs, ys = (40, 620), (96, 520)
    data = [
        ('inside', '屏内（出厂）', '和现在一样：画面上半屏，7 条轨道（50° 屏幕）。'),
        ('above', '上方', '画面上沿外 1°：+15° 到 +21°，宽 58°（屏幕 + 两边各 4°），3 行。'),
        ('below', '下方', '画面下沿外 1°：−15° 到 −21°，3 行。控制条跟着下沉 7°（灰条）。'),
        ('wrap', '环绕', '和上方同高，宽 90°（屏幕 + 两边各 20°）：从视野边上飞进来。'),
    ]
    h = ''
    for k, (kind, name, note) in enumerate(data):
        x, y = xs[k % 2], ys[k // 2]
        h += mini(x, y, kind)
        h += f'<div class="cap" style="left:{x}px;top:{y + 328}px;width:550px"><b>{name}</b> · {note}</div>'
    h += mz(40, 62, '每格 1° = 5 px · 视野画 110° × 64° · 点线 = PICO 4 水平视场 ±52.5° · 灰条 = 控制条')
    card = ('<h3>四个位置</h3>'
            '<p>弹幕画在一块独立的「弹幕区」里，挂在屏幕上。屏内是出厂值，其余三个都在画面外面，<b>不挡画面</b>。</p>'
            '<table class="num"><tr><th></th><th>宽</th><th>离画面</th><th>行</th></tr>'
            '<tr><td>屏内</td><td>= 屏幕</td><td>—</td><td>半屏</td></tr>'
            '<tr><td>上方</td><td>S + 8°</td><td>+1.0°</td><td>3</td></tr>'
            '<tr><td>下方</td><td>S + 8°</td><td>+1.0°</td><td>3</td></tr>'
            '<tr><td>环绕</td><td>S + 40°</td><td>+1.0°</td><td>3</td></tr></table>'
            '<p style="margin-top:8px">S = 屏幕宽。宽度存成「每边多出多少」，所以屏幕变大变小，弹幕区跟着变。宽度最多 100°。</p>'
            '<h4>为什么叫「屏内」</h4><p>调色板一行放 4 个选项，每个只有 142 texel，放得下 2 个字。'
            '「贴屏」已经是漂浮感里「深度贴着画面」的意思，不能再用。</p>'
            '<h4>每个位置记住自己的微调</h4><p>上方改成 4 行，换到下方再换回来，还是 4 行。环绕和上方各记一份。</p>'
            '<h4>容量</h4><p>每行每秒能进几条，只看速度和弹幕长度，和宽度无关。3 行大约是半屏 7 行的 3/7，'
            '热闹的片子会多丢一些（等 1 s 没有空轨道就丢，§6.10）。</p>')
    h += f'<div class="spec" style="left:1196px;top:84px;width:374px">{card}</div>'
    return h


def st_above():
    v = 40
    h = screen() + subt()
    h += zone(29, 20.96, 3, ABOVE_ITEMS, outline=None, top_fixed='前方高能预警')
    h += (mz(X(29) + 12, Y(20.96) - 2, '+21.0°') + mz(X(29) + 12, Y(15) - 22, '+15.0°')
          + mz(X(25) + 12, Y(14) + 4, '画面上沿 +14°')
          + mz(X(-29), Y(20.96) - 34, '宽 58° = 屏幕 50° + 两边各 4°；两端各 4° 羽化（正好是多出来的那段）')
          + mz(60, Y(15) + 14, '弹幕区三层深度：') + mz(60, Y(15) + 40, '远 2.77 m') + mz(60, Y(15) + 66, '中 2.48 m') + mz(60, Y(15) + 92, '近 2.25 m'))
    h += (mz(940, 640, '画面完全露出来：弹幕都在上沿外面')
          + mz(940, 668, '离屏时「内容」项取 0：弹幕区深度固定，不读深度图')
          + mz(940, 696, '远层 φ 0.10°（漂浮感自动 +0），层次中 → 近层 0.40°')
          + mz(304, 800, '字幕留在画面里（下沿上方 2°），规则不变')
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


def st_wrap():
    """Wide field: 1 deg = 11 px, centre (800, 440)."""
    s, cx, cy = 11, 800, 440
    wx = lambda th: cx + th * s
    wy = lambda el: cy - el * s
    h = (f'<div class="abs" style="left:{wx(-25):.0f}px;top:{wy(14):.0f}px;width:{50 * s}px;height:{28 * s}px;overflow:hidden;'
         f'border-radius:3px;z-index:2">{scene("harbor")}'
         f'<div class="subt" style="left:0;width:{50 * s}px;top:{(28 - 2 - 1.6) * s:.0f}px;font-size:18px">雾再大，灯也得亮着。</div></div>')
    # the zone, drawn at this scale: 1.4 deg text = 15 px
    zl, zt, zw, zh = wx(-45), wy(20.96), 90 * s, 3 * 1.82 * s + 0.5 * s
    fe = 4 * s
    items = [(0, 30, '第三刷打卡'), (0, 300, '这雾拍得太绝了'), (0, 640, '灯塔那段'), (0, 860, '从片头追到这里'),
             (1, 120, '前面那段铺垫好长'), (1, 470, 'BGM 是什么'), (1, 760, '这个构图像油画'),
             (2, 10, '哈哈哈哈哈 ×12'), (2, 260, '老船长好帅'), (2, 560, '原来他早就知道'), (2, 900, '泪目')]
    spans = ''.join(f'<span style="position:absolute;left:{ix}px;top:{3 + r * 1.82 * s:.0f}px;font-size:15px;line-height:20px;'
                    f'font-weight:700;color:#F3F3F1;opacity:.8;white-space:nowrap;text-shadow:0 0 1px #0E0F12,1px 1px 1px #0E0F12,'
                    f'-1px -1px 1px #0E0F12">{t}</span>' for r, ix, t in items)
    mask = (f'-webkit-mask-image:linear-gradient(90deg,transparent 0,#000 {fe}px,#000 {zw - fe}px,transparent {zw}px);'
            f'mask-image:linear-gradient(90deg,transparent 0,#000 {fe}px,#000 {zw - fe}px,transparent {zw}px)')
    h += f'<div class="zn" style="left:{zl:.0f}px;top:{zt:.0f}px;width:{zw}px;height:{zh:.0f}px;{mask}">{spans}</div>'
    # field marks
    sv = ['<svg class="diag" width="1600" height="1000" style="z-index:12">',
          '<defs><marker id="awr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse">'
          '<path d="M0 0 L10 5 L0 10 z" fill="#7FD7FF"/></marker></defs>']
    for th, col, lab, dy in ((-52.5, '#a6a9b0', 'PICO 4 视场 ±52.5°', 0), (52.5, '#a6a9b0', '', 0),
                             (-50, '#EE8577', '宽度上限 100°', 22), (50, '#EE8577', '', 0)):
        sv.append(f'<line x1="{wx(th):.0f}" y1="90" x2="{wx(th):.0f}" y2="840" stroke="{col}" stroke-opacity=".55" stroke-width="2" stroke-dasharray="6 6"/>')
        if lab:
            sv.append(f'<text x="{wx(th) + 8:.0f}" y="{112 + dy}" fill="{col}" font-size="15">{lab}</text>')
    # lead-in: from the zone's right end to the screen's right edge azimuth
    yl = wy(23)
    sv.append(f'<line x1="{wx(45):.0f}" y1="{yl:.0f}" x2="{wx(25):.0f}" y2="{yl:.0f}" stroke="#7FD7FF" stroke-width="2.5" marker-end="url(#awr)"/>')
    sv.append(f'<line x1="{wx(25):.0f}" y1="{yl - 8:.0f}" x2="{wx(25):.0f}" y2="{wy(14):.0f}" stroke="#7FD7FF" stroke-opacity=".5" stroke-dasharray="3 4"/>')
    sv.append(f'<text x="{wx(35):.0f}" y="{yl - 12:.0f}" fill="#7FD7FF" font-size="15" text-anchor="middle">多走 20° ≈ 2.7 s</text>')
    sv.append('</svg>')
    h += ''.join(sv)
    h += (mz(wx(-45), wy(20.96) - 34, '环绕：宽 90°（屏幕 50° + 两边各 20°），以人为中心的柱面，两端各 4° 羽化')
          + mz(wx(25) + 10, wy(14) + 8, '弹幕按 timeMs − 20° ÷ v 提前出发，在 timeMs 正好到屏幕右缘的方位')
          + mz(wx(25) + 10, wy(14) + 36, '速度按屏幕宽算（8 s 横穿 50°），不按弹幕区宽：宽了不会变快')
          + mz(wx(-45), wy(-15) + 10, '每格 1° = 11 px · 视野画 145° × 80°，比头显宽，为了看到弹幕区两端')
          + mz(wx(-45), wy(-15) + 38, '整条弹幕区在视场里：看着屏幕中心时，弹幕不会从视野外或身后冒出来')
          + mz(wx(-45), wy(-15) + 66, '宽 > S + 10° 时改用以人为中心的柱面：平面两端会远出 40% 以上，字变小、深度跑到画面后面'))
    return h


def st_pal1():
    X0, Y0, S = 60, 120, .75
    p = pal('弹幕', page_p1(hov=1), X0, Y0)
    meas = (mz(60, 712, '第 2 行原来是「区域」，换成「位置」：选一个位置 = 换一组值（宽度、离画面、行数）')
            + mz(60, 742, '4 个选项各 142 texel：每个最多 2 个字（56 texel 的字）')
            + mz(60, 772, '复位钮：不在屏内时出现，按下回到屏内；各位置记住的微调不丢')
            + mz(60, 802, '射线在「环绕」上：悬停提亮。右手摇杆左右 = 走一个选项'))
    card = ('<h3>弹幕 · 第 1 页</h3>'
            '<table><tr><td>弹幕</td><td>开 / 关（不变）</td></tr>'
            '<tr><td>位置</td><td><b>屏内</b> / 上方 / 下方 / 环绕。改了立即生效：屏幕上正在飞的弹幕 200 ms 淡出，新的按新位置出发</td></tr>'
            '<tr><td>不透明</td><td>20–100%（不变）</td></tr>'
            '<tr><td>更多</td><td>进第 2 页「弹幕区」：宽度 · 离画面 · 行数</td></tr></table>'
            '<h4>三页</h4><p>1 常用 → 2 弹幕区 → 3 外观（字号 · 速度 · 屏蔽）。左手摇杆上下按顺序翻页，到头连振两下。'
            '切到别的标签再回来，回到第 1 页。</p>'
            '<h4>「区域」去哪了</h4><p>在第 2 页第 3 行：屏内时是「区域：全屏 / 半屏 / 1/4」，其余位置是「行数」。'
            '位置本身已经说了弹幕在哪，区域只是屏内的细分。</p>'
            '<h4>调的时候看得见</h4><p>弹幕标签开着时，头显里画出弹幕区的外框；暂停、这一段没人发或片源没有弹幕时，'
            '每行放一条会动的预览（见「调整中」）。</p>'
            '<h4>片源没有弹幕</h4><p>第 1 行写「这个片源没有弹幕 · 下面的设置对所有片子生效」，其余行照常能改，并出预览。</p>')
    body = p + meas + f'<div class="spec" style="left:880px;top:84px;width:690px">{card}</div>'
    return body


def st_pal2():
    p = pal('弹幕', page_p2(hov=1, gap='1.0°', gap_frac=4 / 9), 40, 100, s=.6)
    p += pal('弹幕', page_p2(hov=2, pos='屏内'), 40, 600, s=.36)
    p += pal('弹幕', page_p3(), 430, 600, s=.36)
    caps = (mz(40, 66, '第 2 页 · 弹幕区（上方）· 贴图按 0.6 显示')
            + mz(40, 568, '屏内时：宽度、离画面变灰并写原因')
            + mz(430, 568, '第 3 页 · 外观（原来的第 2 页）')
            + mz(40, 886, '第 4 行分两半，各 488 × 144（9.5 × 2.8 cm）：左回第 1 页，右去第 3 页'))
    card = ('<h3>弹幕 · 第 2 页「弹幕区」</h3>'
            '<table class="num"><tr><th></th><th>范围</th><th>每格</th><th>档位</th></tr>'
            '<tr><td>宽度</td><td>S … min(S + 50°, 100°)</td><td>2°</td><td>S · S + 8 · S + 40</td></tr>'
            '<tr><td>离画面</td><td>上方、环绕 −3.0 … +6.0°<br>下方 +0.5 … +6.0°</td><td>0.5°</td><td>0 · 1.0°</td></tr>'
            '<tr><td>行数</td><td>1–5 行</td><td>1</td><td>每格都是</td></tr></table>'
            '<p style="margin-top:8px">数值：宽度写「58°」；离画面写「1.0°」，往画面里压时写「压住 2.0°」；行数写「3 行」。</p>'
            '<h4>复位</h4><p>每一行复位回到<b>当前位置的预设值</b>（上方的宽度回到 S + 8°）。右手摇杆按下也是复位。</p>'
            '<h4>距离不单设</h4><p>弹幕按角度定大小，拉近不会变大，也不会更清楚，只改聚散。远近用 3D 页的「漂浮感」：'
            '离屏时「内容」项取 0，远层就是 0.10° + k × 0.05°，固定不跳。再加一个距离，就有两个旋钮改同一件事。</p>'
            '<h4>被夹住时</h4><p>屏幕太大、房间放不下时，显示的是实际值，存的值不变：'
            '离画面那一行写「压住 2.6° · 屏幕太大」，屏幕调小后自己恢复。</p>'
            '<h4>屏内时</h4><p>第 3 行换成原来的「区域：全屏 / 半屏 / 1/4」，第 1、2 行变灰，没有复位钮。</p>')
    return p + caps + f'<div class="spec" style="left:830px;top:84px;width:740px">{card}</div>'


def st_adjust():
    v = 30
    h = screen()
    # stored position is +1.0 deg; being dragged up to +1.5 deg
    h += zone(29, 21.46, 3, SAMPLES, outline='grab')
    # readout: toast slot, centred 18 deg below gaze
    h += readout(560, Y(-18) - 28, 'dist', '离画面 1.5°', '· 宽 58° · 3 行', w=480)
    h += pal('弹幕', page_p2(hov=-1, gap='1.5°', gap_frac=4.5 / 9, changing=1), 20, 520, s=.37, hb='pinned')
    h += ray(1100, Y(18.5))
    h += (mz(X(-29), Y(21.46) + 3 * PITCH + 22, '拖着：白色实线 + 四角角标。暂停中，每行一条预览，按真实速度移动')
          + mz(1110, Y(18.5) + 18, '射线在弹幕区上 · 右握把按住 · 上下移动 = 离画面')
          + mz(1110, Y(18.5) + 46, '按住时右摇杆：左右 = 宽度 · 上下 = 行数（锁轴）')
          + mz(1110, Y(18.5) + 74, '松开 = 保存 · B = 撤销这次')
          + mz(940, 560, '只有调色板停在弹幕标签时，弹幕区才接受射线')
          + mz(940, 588, '和画面重叠的部分算画面：扳机单击照样暂停')
          + mz(940, 616, '射线先打最近的：调色板 > 控制条 > 弹幕区 > 画面')
          + mz(1050, Y(-18) - 24, '读数在提示槽位；控制条隐藏')
          + mz(390, 660, '正在改的那一行提亮，数值跟着变'))
    return f'<div class="vshift" style="transform:translateY({v}px)">{h}</div>'


def st_passthrough():
    v = 40
    h = screen()
    h += zone(29, 20.96, 3, ABOVE_ITEMS, outline=None, backing=.40, split_backing=True, top_fixed='前方高能预警')
    h += (f'<div class="abs" style="left:{CX - 1}px;top:{Y(22.5):.0f}px;width:2px;height:{7.5 * DEG:.0f}px;background:#7FD7FF;z-index:39"></div>'
          + mz(CX - 250, Y(22.5) - 30, '← 衬底关：窗户前读不清') + mz(CX + 12, Y(22.5) - 30, '自动衬底 40% →'))
    card = ('<h3>透视时，画面外的弹幕要垫底</h3>'
            '<table><tr><th>环境</th><th>自动衬底</th></tr>'
            '<tr><td>透视</td><td><b>40%</b>：#0E0F12，四边 2° 软边，只画在画面外的部分</td></tr>'
            '<tr><td>调暗</td><td>播放时 0（调暗层 58% 已经压住房间）；暂停时调暗层降到 14%，衬底升到 30%</td></tr>'
            '<tr><td>影院 / 纯黑</td><td>0：背景本来就暗</td></tr></table>'
            '<p>不透明度 = 40% × (1 − 调暗层 ÷ 58%)，和调暗层一起 300 ms 过渡。画进弹幕自己的两张贴图，在远层的视差上，不加层。'
            '不给每条弹幕单独加底：几十个小黑块在房间里比一条淡暗带更乱。设置里可以改成「关」或「开」（固定 40%）。</p>')
    return (f'<div class="vshift" style="transform:translateY({v}px)">{h}</div>'
            f'<div class="spec sm" style="left:20px;top:630px;width:1000px">{card}</div>')


def st_limits():
    import math
    T = 'stroke="#0f1013" stroke-width="5" paint-order="stroke" stroke-linejoin="round"'
    sv = ['<svg class="diag" width="1600" height="1000" style="z-index:11">',
          '<rect width="1600" height="1000" fill="#0f1013"/>']
    # ---- side view: eye at (120, 430), 1 m = 150 px
    ex, ey, m = 120, 430, 150
    t = lambda a: math.tan(math.radians(a))

    def ray_line(a, d, col, w=1.5, dash=''):
        da = f' stroke-dasharray="{dash}"' if dash else ''
        return f'<line x1="{ex}" y1="{ey}" x2="{ex + d * m:.0f}" y2="{ey - d * m * t(a):.0f}" stroke="{col}" stroke-width="{w}"{da}/>'

    def vseg(d, a0, a1, col, w):
        return (f'<line x1="{ex + d * m:.0f}" y1="{ey - d * m * t(a0):.0f}" x2="{ex + d * m:.0f}" y2="{ey - d * m * t(a1):.0f}" '
                f'stroke="{col}" stroke-width="{w}" stroke-linecap="round"/>')
    sv.append('<text x="40" y="96" fill="#fff" font-size="22" font-weight="600">侧视：上下限制（50° 屏幕，3 m）</text>')
    sv.append('<text x="40" y="124" fill="#a6a9b0" font-size="15">角度从屏幕中心方向量起；屏幕挪高（躺着看）时，限制跟着屏幕走。1 m = 150 px</text>')
    sv.append(ray_line(0, 3.3, '#3a3d43', 1, '4 5'))
    sv.append(ray_line(24, 3.3, '#EE8577', 2, '8 6'))
    sv.append(ray_line(-23, 3.3, '#EE8577', 2, '8 6'))
    sv.append(ray_line(-30, 2.2, '#a6a9b0', 1.5, '3 5'))
    sv.append(vseg(3.0, 14, -14, '#8d9aa6', 8))
    sv.append(vseg(2.77, 15, 20.96, '#F3F3F1', 6))
    sv.append(vseg(2.77, -15, -20.96, '#F3F3F1', 6))
    sv.append(vseg(1.4, -15.3, -20.9, '#5d6068', 6))
    sv.append(vseg(1.4, -22.3, -27.9, '#a6a9b0', 6))
    sv.append(f'<circle cx="{ex}" cy="{ey}" r="7" fill="#ECECEE"/>')
    lab = [(3.35, 24, '#EE8577', '上沿上限 +24°（离屏）'),
           (3.05, 17.5, '#F3F3F1', '上方 / 环绕 +15° … +21°（3 行）'),
           (3.05, 0, '#8d9aa6', '画面 ±14°，3 m'),
           (3.05, -18.5, '#F3F3F1', '下方 −15° … −21°'),
           (3.35, -23, '#EE8577', '下沿下限 −23°'),
           (1.45, -17.5, '#8d9aa6', '控制条原位 −15.3° … −20.9°'),
           (1.45, -26, '#a6a9b0', '下方时沉到 −22.3° … −27.9°'),
           (2.25, -30, '#a6a9b0', '控制条最低 −30°')]
    for d, a, col, tx in lab:
        sv.append(f'<text x="{ex + d * m + 14:.0f}" y="{ey - d * m * t(a) + 5:.0f}" fill="{col}" font-size="15" {T}>{tx}</text>')
    # ---- top view: eye at (1080, 920), 1 m = 95 px
    tx0, ty0, mm = 1080, 920, 95
    sv.append(f'<text x="820" y="{ty0 - 3.6 * mm - 70:.0f}" fill="#fff" font-size="22" font-weight="600">俯视：宽度和形状（环绕 90°）</text>')
    pt = lambda a, r: (tx0 + r * mm * math.sin(math.radians(a)), ty0 - r * mm * math.cos(math.radians(a)))
    for a, col, dash in ((-52.5, '#a6a9b0', '3 5'), (52.5, '#a6a9b0', '3 5'), (-50, '#EE8577', '8 6'), (50, '#EE8577', '8 6')):
        x2, y2 = pt(a, 3.6)
        sv.append(f'<line x1="{tx0}" y1="{ty0}" x2="{x2:.0f}" y2="{y2:.0f}" stroke="{col}" stroke-width="1.5" stroke-dasharray="{dash}"/>')
    hw = 3 * t(25)
    sv.append(f'<line x1="{tx0 - hw * mm:.0f}" y1="{ty0 - 3 * mm}" x2="{tx0 + hw * mm:.0f}" y2="{ty0 - 3 * mm}" stroke="#8d9aa6" stroke-width="7"/>')
    r = 2.77
    fw = r * t(45)
    sv.append(f'<line x1="{tx0 - fw * mm:.0f}" y1="{ty0 - r * mm:.0f}" x2="{tx0 + fw * mm:.0f}" y2="{ty0 - r * mm:.0f}" '
              'stroke="#EE8577" stroke-width="2" stroke-dasharray="4 5"/>')
    p0, p1 = pt(-45, r), pt(45, r)
    sv.append(f'<path d="M{p0[0]:.0f} {p0[1]:.0f} A{r * mm:.0f} {r * mm:.0f} 0 0 1 {p1[0]:.0f} {p1[1]:.0f}" fill="none" stroke="#F3F3F1" stroke-width="4"/>')
    for a0, a1 in ((-45, -41), (41, 45)):
        q0, q1 = pt(a0, r), pt(a1, r)
        sv.append(f'<path d="M{q0[0]:.0f} {q0[1]:.0f} A{r * mm:.0f} {r * mm:.0f} 0 0 1 {q1[0]:.0f} {q1[1]:.0f}" fill="none" stroke="#7FD7FF" stroke-width="7"/>')
    sv.append(f'<circle cx="{tx0}" cy="{ty0}" r="7" fill="#ECECEE"/>')
    for x, y, col, tx, anc in ((tx0, ty0 - 3 * mm - 14, '#8d9aa6', '画面 50°，3 m（平面）', 'middle'),
                               (tx0, ty0 - r * mm + 46, '#F3F3F1', '环绕：以人为中心的柱面，r = 2.77 m', 'middle'),
                               (tx0 + fw * mm + 10, ty0 - r * mm + 5, '#EE8577', '平面：两端 3.9 m（远 41%）', 'start'),
                               (p1[0] + 14, p1[1] + 22, '#7FD7FF', '两端 4° 羽化', 'start'),
                               (pt(-52.5, 3.6)[0] - 8, pt(-52.5, 3.6)[1] + 4, '#a6a9b0', '视场 ±52.5°', 'end'),
                               (pt(50, 3.6)[0] + 8, pt(50, 3.6)[1] - 6, '#EE8577', '上限 ±50°', 'start')):
        sv.append(f'<text x="{x:.0f}" y="{y:.0f}" fill="{col}" font-size="15" text-anchor="{anc}" {T}>{tx}</text>')
    sv.append('</svg>')
    card = ('<h3>舒适限制（硬限制，超过就夹住）</h3>'
            '<table class="num"><tr><td>上沿</td><td>≤ +24°（屏内仍 18°）</td><td>下沿</td><td>≥ −23°</td></tr>'
            '<tr><td>宽度</td><td>≤ 100°</td><td>行数</td><td>≤ 5（高 ≤ 9.6°）</td></tr>'
            '<tr><td>速度</td><td>按屏幕宽算，≤ 12°/s</td><td>羽化</td><td>离屏两端各 4°</td></tr>'
            '<tr><td>最近</td><td colspan="3">近层 φ ≤ 1.0° 且 ≥ 1.6 m（§6.10，不变）</td></tr></table>'
            '<p style="margin-top:6px">放不下时按这个顺序夹：宽度 → 行数降到 2 → 离画面减到 0 → 往画面里压（最多 3°）→ 1 行。'
            '只改显示，存的值不变。</p>')
    return ''.join(sv) + f'<div class="spec sm" style="left:820px;top:96px;width:750px">{card}</div>'


def st_settings():
    def sl(frac, ticks=()):
        tk = ''.join(f'<i style="left:{f * 100:.1f}%"></i>' for f in ticks)
        return f'<span class="sl2"><b style="width:{frac * 100:.1f}%"></b>{tk}<u style="left:{frac * 100:.1f}%"></u></span>'

    def ctl(v, frac, ticks=()):
        return f'<span class="vnum">{v}</span>{sl(frac, ticks)}'
    cats = ['播放与 3D', '屏幕与环境', '弹幕与字幕', '投屏', '手柄与手势', '播放源', '隐私', '关于']
    side = ('<div class="abs list" style="left:40px;top:40px;width:344px">'
            + ''.join(row(c, None, None, '', cls='c ' + ('sel' if c == '弹幕与字幕' else '')) for c in cats) + '</div>')
    rows = (row('弹幕位置', '后三个在画面外，不挡画面', None, seg(['屏内', '上方', '下方', '环绕'], '上方', '环绕'), cls='is-hover')
            + row('宽度', '比屏幕宽，就从更远处飞进来', None, ctl('58°', .16, (0, .16, .8)))
            + row('离画面', '上方可以往画面里压一点', None, ctl('1.0°', 4 / 9, (1 / 3,)))
            + row('行数', '离屏时 1–5 行', None, ctl('3 行', .5, (0, .25, .5, .75, 1)))
            + row('离屏衬底', '透视时垫一层淡暗底', None, seg(['自动', '关', '开'], '自动'))
            + row('恢复弹幕位置默认', '回到屏内，清掉各位置的微调', None, '<span class="btn sm">恢复</span>'))
    pane = (f'<div class="abs t-head" style="left:456px;top:40px">弹幕与字幕</div>'
            f'<div class="abs list" style="left:432px;top:100px;width:808px">{rows}</div>')
    panel = (f'<div class="stage" style="z-index:5"><div class="panel">{side}{pane}</div><div class="handle"></div></div>')
    notes = (mz(160, 96, '2D 设置页 · 右栏「弹幕与字幕」：「弹幕」开关下面插入这 6 行（不透明、字号、速度、密度、屏蔽、字幕各项不变）')
             + mz(160, 870, '宽度、离画面、行数改的是当前选中那个位置的值，和调色板同一个值；宽度按当前屏幕大小显示度数')
             + mz(160, 898, '选「屏内」时：宽度、离画面变灰；「行数」换成原来的「区域：全屏 / 半屏 / 1/4」'))
    return panel + notes


STATES = [
    ('presets', '四个位置', '屏内（出厂）、上方、下方、环绕。后三个都在画面外面，不挡画面。'),
    ('above', '上方', '上方：画面上沿外 1°，3 行，宽 58°。画面完全露出来。'),
    ('below', '下方', '下方：最省力的位置；控制条跟着下沉。'),
    ('wrap', '环绕', '环绕：宽 90°，弹幕从视野边上飞进来，提前出发。'),
    ('pal1', '调色板 1', '弹幕第 1 页：「区域」换成「位置」。'),
    ('pal2', '调色板 2', '弹幕第 2 页「弹幕区」：宽度、离画面、行数。'),
    ('adjust', '调整中', '握把按住拖弹幕区：外框、预览、读数。'),
    ('passthrough', '透视', '透视时画面外的弹幕：自动衬底。'),
    ('limits', '舒适限制', '上下、左右的硬限制，和柱面的理由。'),
    ('settings', '设置页', '2D 设置页「弹幕与字幕」里的同一组值。'),
]

LAYERS = {
    'above': '6 / 16：调暗 1 · 画面 2 · 弹幕 2 · 字幕 1（和屏内一样）',
    'below': '10 / 16：调暗 1 · 画面 2 · 弹幕 2 · 字幕 1 · 控制条 1 · 射线 2 · 手柄 1',
    'adjust': '10 / 16：调暗 1 · 画面 2 · 弹幕 2（外框、预览画在里面）· 调色板 1 · 读数 1 · 射线 2 · 手柄 1',
    'passthrough': '5 / 16：画面 2 · 弹幕 2（衬底画在里面）· 字幕 1；透视时没有调暗层',
}


def dmzone_page():
    S = {
        'presets': st_presets(), 'above': st_above(), 'below': st_below(), 'wrap': st_wrap(),
        'pal1': st_pal1(), 'pal2': st_pal2(), 'adjust': st_adjust(), 'passthrough': st_passthrough(),
        'limits': st_limits(), 'settings': st_settings(),
    }
    body = sprite() + ROOM + '<div class="vr"><div class="dimmer"></div>'
    for sid, html in S.items():
        html = html.replace('id="rg"', f'id="rg-{sid}"').replace('url(#rg)', f'url(#rg-{sid})')
        body += f'<div data-st="{sid}">{html}</div>'
    body += '</div>'
    links = ''.join(f'<a href="#{sid}">{label}</a>' for sid, label, _ in STATES)
    body += ('<div class="anno t"><b>弹幕区 · 离屏弹幕</b> <span>· ux-spec.md §6.13 · 头显视野 1° = 20 px（另有标注的除外）</span></div>'
             '<a class="anno home" href="index.html">总览</a>'
             + ''.join(f'<div class="anno layers" data-st="{k}">图层 {v}</div>' for k, v in LAYERS.items()) +
             f'<div class="anno st">状态：{links}</div>'
             + ''.join(f'<div class="anno note" data-st="{sid}">{n}</div>' for sid, _, n in STATES))
    return page('depth3d · 弹幕区（离屏弹幕）', body, 'presets', CSS)
