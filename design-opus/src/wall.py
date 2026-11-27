"""The poster wall after the merged library (ux-spec.md §3.1–§3.4, §3.8, §3.10–§3.12):
home with 接下来看 and configurable rows, the merged library, movie and series
details with versions and cast, the 「认错了，改一下」 flow, and the settings pages
for 资料来源 and 首页."""
from lib import ic, scene, poster, card, qr, nav, cursor, row, seg, chev, panel_page
from pages import EXTRA, SOURCES

CSS = EXTRA + """
.poster.gen{background:var(--g);}
.poster.gen .big{position:absolute;left:12px;top:6px;font-size:120px;line-height:1;font-weight:600;color:rgba(255,255,255,.07)}
.poster.gen .gt{position:absolute;left:16px;right:16px;bottom:52px;font-size:26px;line-height:1.2;font-weight:600;color:var(--text);
  display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.poster.gen .gy{position:absolute;left:16px;bottom:18px;font-size:24px;line-height:1.3;font-weight:500;color:var(--text-2)}
.img.gen{background:var(--g)}
.img.gen .big{position:absolute;right:14px;top:4px;font-size:84px;line-height:1;font-weight:600;color:rgba(255,255,255,.07)}
.face{width:112px;flex:none;text-align:center}
.face .ph{width:112px;height:112px;border-radius:50%;overflow:hidden;position:relative;background:var(--surface-hi);display:grid;place-items:center;
  color:rgba(255,255,255,.55);font-size:44px;font-weight:600}
.face .nm{margin-top:12px;font-size:24px;line-height:1.3;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.face .rl{font-size:24px;line-height:1.3;font-weight:500;color:var(--text-2);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.kv{display:grid;grid-template-columns:120px 1fr;gap:10px 24px;font-size:24px;line-height:1.4;font-weight:500}
.kv dt{color:var(--text-2)} .kv dd{color:var(--text);min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.qbox{height:64px;border-radius:32px;background:var(--fill);display:flex;align-items:center;gap:14px;padding:0 26px;font-size:28px;font-weight:500}
.qbox .ic{color:var(--text-2)}
.cand{display:flex;gap:24px;align-items:center;min-height:112px;padding:8px 24px;border-radius:var(--r);transition:background .12s}
.cand:hover,.cand.is-hover{background:var(--surface-hi)}
.cand.cur{background:var(--fill)}
.cand .pp{width:64px;height:96px;border-radius:8px;overflow:hidden;position:relative;flex:none}
.cand .main{flex:1;min-width:0}
.cand .tl{font-size:28px;line-height:1.3;font-weight:600}
.cand .ov{font-size:24px;line-height:1.4;font-weight:500;color:var(--text-2);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.key{height:72px;border-radius:16px;background:var(--fill);display:grid;place-items:center;font-size:32px;font-weight:600}
.key:hover,.key.is-hover{background:var(--fill-hi);transform:scale(1.04)}
.numv{height:88px;border-radius:16px;background:var(--surface);display:flex;align-items:center;padding:0 28px;font-size:44px;font-weight:600;letter-spacing:.08em}
.numv .caret{width:3px;height:48px;background:var(--text);margin-left:6px}
.stepper{display:flex;align-items:center;gap:16px}
.stepper .v{min-width:120px;text-align:center;font-size:44px;font-weight:600}
.bar-fixed{position:absolute;left:432px;top:616px;width:808px;height:88px;border-radius:20px;background:var(--sheet);
  box-shadow:0 18px 50px rgba(0,0,0,.55);display:flex;align-items:center;gap:16px;padding:0 12px 0 28px;z-index:20}
.mslider{position:relative;display:inline-block;width:200px;height:6px;border-radius:3px;background:var(--fill-hi);margin-right:20px}
.mslider i{position:absolute;top:50%;width:28px;height:28px;margin:-14px 0 0 -14px;border-radius:50%;background:#ECECEE}
.toast2{position:absolute;left:50%;transform:translateX(-50%);top:612px;height:80px;padding:0 10px 0 32px;border-radius:40px;background:var(--sheet);
  box-shadow:0 18px 50px rgba(0,0,0,.55);display:flex;align-items:center;gap:20px;font-size:24px;font-weight:500;white-space:nowrap;z-index:40}
.row.pick{background:var(--sel);box-shadow:0 14px 40px rgba(0,0,0,.45)}
.lgrid .poster{width:172px;height:258px}
.lib4 .card .cap{flex-direction:column;gap:0;margin-top:12px}
.lib4 .card .cap .tt{white-space:nowrap}
.card .img .chip{position:absolute;left:12px;bottom:12px;height:36px;padding:0 12px;border-radius:10px;background:rgba(14,15,18,.74);
  font-size:24px;line-height:36px;font-weight:600;color:var(--text)}
.seasoncap{position:absolute;right:64px;top:404px;height:60px;display:flex;align-items:center}
"""

# Muted tints for generated placeholder posters. The hue comes from a hash of
# the title, so the same title always gets the same colour on every source.
TINTS = ['#2A3038', '#33292F', '#2A332E', '#363028', '#2B2F3B', '#352A2A', '#2E3328', '#28323A']


def gposter(title, year='', tint=0, cls='', style=''):
    return (f'<div class="poster gen {cls}" style="--g:{TINTS[tint % 8]};{style}"><span class="big">{title[0]}</span>'
            f'<span class="gt">{title}</span><span class="gy">{year}</span></div>')


def gcard(title, meta, tint=0, big='', prog=None, cls='', glyph=False):
    p = f'<div class="prog"><b style="width:{prog}%"></b></div>' if prog is not None else ''
    g = f'<div class="playglyph">{ic("play")}</div>' if glyph else ''
    return (f'<div class="card {cls}"><div class="img gen" style="--g:{TINTS[tint % 8]}"><span class="big">{big}</span>{p}{g}</div>'
            f'<div class="cap"><span class="tt">{title}</span><span class="mt l">{meta}</span></div></div>')


def sk(x, y, w, h, r=12):
    return f'<div class="sk abs" style="left:{x}px;top:{y}px;width:{w}px;height:{h}px;border-radius:{r}px"></div>'


def back():
    return f'<span class="ibtn bg back">{ic("chev-l")}</span>'


# ====================================================================== home
def home():
    hero = (f'<div class="abs" style="left:0;top:0;width:1280px;height:560px">{scene("harbor")}'
            '<div class="scrim-l"></div><div class="scrim-b"></div><div class="scrim-t"></div></div>')
    nxt = lambda html: html.replace('<div class="cap">', '<div class="cap">', 1).replace('</div><div class="cap">', '<span class="chip">下一集</span></div><div class="cap">', 1)
    upnext = ''.join([
        nxt(card('tide', '潮汐表', '第 5 集', None, cls='is-hover', glyph=True, meta_left=True)),
        card('night', '长夜将尽', '剩 65 分钟', 45, meta_left=True),
        nxt(card('shift', '晚班', '第 2 集', None, meta_left=True)),
        card('train', '慢车', '剩 12 分钟', 88, meta_left=True),
        card('echo', '回声测距', '剩 40 分钟', 60, meta_left=True),
    ])
    default = (
        '<div data-st="default">' + hero + nav('首页', solid=False) +
        '<div class="abs" style="left:64px;top:128px;width:640px">'
        '<div class="t-cap c2">上次看到 1:14:00 · 书房 Mac</div>'
        '<div class="t-display" style="margin-top:6px">雾港</div>'
        '<div class="t-cap c2" style="margin-top:12px">2025 · 剧情 · TMDB 7.8 · 剩余 38 分钟</div>'
        f'<div class="btns" style="margin-top:28px"><span class="btn primary">{ic("play")}继续播放</span>'
        '<span class="btn">详情</span></div></div>'
        '<div class="sec-title" style="top:424px">接下来看</div>'
        f'<div class="shelf-row" style="top:482px">{upnext}</div>' + cursor(196, 560) + '</div>')

    recent = (poster('glass') + gposter('无声的岛', '2024', 2, 'is-hover') + poster('dusk') + poster('salt')
              + gposter('北方来信', '2023', 5) + poster('rust') + poster('snow'))
    movies = ''.join(poster(k) for k in ('harbor', 'night', 'train', 'echo', 'summer', 'shift', 'glass'))
    scrolled = (
        '<div data-st="scrolled">' + nav('首页') +
        '<div class="sec-title" style="top:112px">最近添加</div>'
        f'<div class="shelf-row" style="top:166px">{recent}</div>'
        f'<div class="sec-title" style="top:462px">电影{ic("chev-r")}</div>'
        f'<div class="shelf-row" style="top:516px">{movies}</div>' + cursor(354, 300) + '</div>')

    favs = ''.join(poster(k) for k in ('night', 'summer', 'tide', 'snow'))
    nas = ''.join(poster(k) for k in ('rust', 'harbor', 'dusk', 'echo', 'train', 'salt', 'glass'))
    bottom = (
        '<div data-st="bottom">' + nav('首页') +
        '<div class="sec-title" style="top:112px">收藏</div>'
        f'<div class="shelf-row" style="top:166px">{favs}</div>'
        f'<div class="sec-title" style="top:462px">NAS · 电影{ic("chev-r")}</div>'
        f'<div class="shelf-row" style="top:516px">{nas}</div></div>')
    bottom2 = (
        '<div data-st="end">' + nav('首页') +
        f'<div class="sec-title" style="top:112px">NAS · 电影{ic("chev-r")}</div>'
        f'<div class="shelf-row" style="top:166px">{nas}</div>'
        '<div class="abs" style="left:0;right:0;top:470px;display:flex;flex-direction:column;align-items:center;gap:12px">'
        f'<span class="btn is-hover">{ic("sliders")}编辑首页</span>'
        '<span class="t-cap c2">选哪些行出现、按什么顺序</span></div>' + cursor(732, 520) + '</div>')

    scan_row = (poster('glass') + poster('dusk') + gposter('无声的岛', '2024', 2) + gposter('北方来信', '2023', 5)
                + gposter('Kite Runner', '2007', 1) + gposter('十二个夜晚', '', 3) + gposter('海边的房间', '2019', 6))
    firstscan = (
        '<div data-st="firstscan">' + nav('首页') +
        '<div class="sec-title" style="top:112px">最近添加'
        '<span class="notice c2" style="margin-left:24px;font-weight:500"><span class="breath"></span>正在整理 Google Drive · 312 / 1,204</span></div>'
        f'<div class="shelf-row" style="top:166px">{scan_row}</div>'
        f'<div class="sec-title" style="top:462px">电影{ic("chev-r")}</div>'
        f'<div class="shelf-row" style="top:516px">{movies}</div>' + cursor(600, 300) + '</div>')

    row1 = ''.join(poster(k) for k in ('glass', 'summer', 'dusk', 'shift', 'salt', 'rust', 'snow'))
    row2 = ''.join(poster(k, 'dim') for k in ('harbor', 'night', 'train', 'echo', 'glass', 'dusk', 'salt'))
    error = (
        '<div data-st="error">' + nav('首页') +
        '<div class="sec-title" style="top:112px">剧集</div>'
        f'<div class="shelf-row" style="top:166px">{row1}</div>'
        '<div class="sec-title" style="top:462px">NAS · 电影</div>'
        '<div class="abs" style="left:290px;top:452px;display:flex;align-items:center;gap:20px">'
        f'<span class="notice cd">{ic("alert")}连不上 NAS，下面是 2 小时前的内容</span>'
        f'<span class="btn sm is-hover">{ic("refresh")}重试</span></div>'
        f'<div class="shelf-row" style="top:532px">{row2}</div>' + cursor(858, 488) + '</div>')

    tiles = [
        ('server', '局域网媒体库', '找到 NAS（Jellyfin）', True),
        ('headset', '头显里的视频', '需要允许访问存储', False),
        ('cast', '投屏', 'iPad、手机，不用设置', False),
    ]
    tiles_html = ''.join(
        f'<div class="opt{" is-hover" if h else ""}" style="width:352px;height:216px">{ic(i, cls="lead")}'
        f'<div class="t-head" style="margin-top:22px">{t}</div><div class="t-cap {"" if h else "c2"}" style="margin-top:4px">{s}</div></div>'
        for i, t, s, h in tiles)
    empty = (
        '<div data-st="empty">' + nav('首页') +
        '<div class="abs" style="left:64px;right:64px;top:148px;text-align:center">'
        '<div class="t-title">还没有可以看的片子</div>'
        '<div class="t-body c2" style="margin-top:12px">添加一个播放源，或者直接从 iPad、手机投屏过来。</div></div>'
        f'<div class="abs" style="left:88px;top:318px;display:flex;gap:24px">{tiles_html}</div>'
        + cursor(392, 372) + '</div>')

    loading = ('<div data-st="loading">' + nav('首页') +
               sk(64, 134, 220, 26) + sk(64, 178, 300, 62) + sk(64, 256, 340, 26) + sk(64, 312, 236, 64, 16)
               + sk(316, 312, 120, 64, 16) + sk(64, 430, 160, 32) +
               ''.join(sk(64 + i * 288, 482, 264, 149, 14) + sk(64 + i * 288, 647, 150, 26) for i in range(5)) + '</div>')

    states = [
        ('default', '接下来看', '第一屏的主角是「接下来看」的第一个。这一行有两种卡：没看完的带进度条；在追的剧给下一集，图上一个「下一集」小标签、没有进度条。点卡片直接播。'),
        ('scrolled', '最近添加 · 电影', '下面是合并后的行：同一部片子在几个播放源里只出现一次。还没拿到资料的片子用生成的海报：色块、首字、片名、年份，资料到了原地换成真海报。'),
        ('bottom', '收藏 · 播放源', '合并的行之后是各播放源自己的行（这里是 Jellyfin 的「电影」）。哪些行出现、什么顺序，在 设置 › 首页 里改。'),
        ('end', '到底', '首页最后一个东西是「编辑首页」，直接进 设置 › 首页。'),
        ('firstscan', '正在整理', '刚加了一个大的播放源：只在「最近添加」标题旁边说一句进度。整理是后台做的，不挡任何操作，整理完这句话消失。'),
        ('error', '一个源连不上', '合并的行来自本地的片库，源掉线也照常显示。只有插件自己的行要现拉，连不上时显示缓存并压暗，旁边一个「重试」。'),
        ('empty', '没有播放源', '和以前一样：已经发现的服务器排第一，点一下就加。'),
        ('loading', '加载中', '超过 300 ms 才出骨架，骨架和真实布局同尺寸。'),
    ]
    return panel_page('首页', '接下来看 · 合并的行 · 可以编辑', states,
                      default + scrolled + bottom + bottom2 + firstscan + error + empty + loading, CSS)


# ====================================================================== library
def lib_tabs(sel):
    return ('<div class="abs" style="left:38px;top:112px;display:flex;gap:8px">'
            + ''.join(f'<span class="tab{" sel" if t == sel else ""}">{t}</span>' for t in ('电影', '剧集', '其他视频', '按播放源'))
            + '</div>')


def lib_tools(src='全部播放源', sort='最近添加', hover=None):
    h = lambda n: ' is-hover' if hover == n else ''
    return ('<div class="abs" style="right:64px;top:112px;display:flex;gap:16px">'
            f'<span class="btn sm{h("src")}">{src}{ic("chev-d")}</span><span class="btn sm{h("sort")}">{sort}{ic("chev-d")}</span></div>')


def src_list(sel, top=196):
    out = ''
    for i, t, s in SOURCES:
        sub = s or '<span class="cd">SMB · 连不上</span>'
        out += row(t, sub, i, cls='sel' if t == sel else '')
    return f'<div class="abs list" style="left:40px;top:{top}px;width:392px">{out}</div>'


def library():
    grid_items = [poster('harbor'), poster('glass'), gposter('无声的岛', '2024', 2, 'is-hover'), poster('night'),
                  poster('summer'), poster('train'), poster('dusk'), gposter('北方来信', '2023', 5), poster('echo'),
                  poster('shift'), poster('rust'), poster('salt')]
    grid = ''.join(grid_items)
    gridbox = lambda g, top=236: f'<div class="abs lgrid" style="left:64px;top:{top}px;display:grid;grid-template-columns:repeat(6,172px);gap:26px 24px">{g}</div>'
    status = ('<div class="abs" style="left:64px;right:64px;top:188px;display:flex;align-items:center;gap:24px">'
              '<span class="t-cap c2">846 部</span>'
              '<span class="notice c2" style="margin-left:auto"><span class="breath"></span>正在整理 Google Drive · 312 / 1,204</span></div>')
    movies = ('<div data-st="movies">' + nav('媒体库') + lib_tabs('电影') + lib_tools() + status + gridbox(grid)
              + cursor(560, 330) + '</div>')

    clean = grid.replace(' is-hover', '')
    metaerr = ('<div data-st="metaerr">' + nav('媒体库') + lib_tabs('电影') + lib_tools() +
               '<div class="abs" style="left:64px;right:64px;top:180px;display:flex;align-items:center;gap:16px">'
               f'<span class="notice cd">{ic("alert")}连不上 TMDB，新加的 38 部先用文件名显示</span>'
               '<span class="btn sm is-hover" style="margin-left:auto">重试</span><span class="btn sm">资料来源设置</span></div>'
               + gridbox(clean, 268) + cursor(916, 224) + '</div>')

    others = [('VID_20250812_1930', '本机 · 3 分钟', 'summer', None), ('生日 2024', '本机 · 12 分钟', 'dusk', None),
              ('演唱会 第二场', 'Google Drive · 1 小时', None, 0), ('Lecture 07', '书房 Mac · 48 分钟', None, 4),
              ('航拍 海边', '本机 · 6 分钟', 'tide', None), ('婚礼 剪辑版', '书房 Mac · 22 分钟', 'snow', None),
              ('Untitled 3', 'Google Drive · 9 分钟', None, 6), ('滑雪 第一天', '本机 · 4 分钟', 'glass', None)]
    ocards = ''.join(
        (card(sc, t, m, cls='is-hover' if i == 1 else '', glyph=i == 1, meta_left=True) if sc else
         gcard(t, m, tint, t[0]))
        for i, (t, m, sc, tint) in enumerate(others))
    other = ('<div data-st="other">' + nav('媒体库') + lib_tabs('其他视频') + lib_tools(sort='最近添加') +
             '<div class="abs" style="left:64px;right:64px;top:188px;display:flex;align-items:center">'
             '<span class="t-cap c2">54 个 · 认不出是哪部电影或剧集的视频，和你标成「不是影视」的</span></div>'
             '<div class="abs lib4" style="left:64px;top:236px;display:grid;grid-template-columns:repeat(4,264px);gap:28px 24px">'
             f'{ocards}</div>' + cursor(470, 300) + '</div>')

    cats = [('电影', '604 部', 'glass'), ('剧集', '48 部', 'tide'), ('纪录片', '27 部', 'dusk'),
            ('动画', '16 部', 'summer'), ('最近添加', '近 30 天', 'harbor'), ('收藏', '9 部', 'night')]
    tiles = ''.join(
        f'<div class="tile" style="height:132px">{scene(sc)}<div class="shade"></div>'
        f'<div class="abs" style="left:20px;bottom:12px"><div class="t-head">{n}</div><div class="t-cap" style="color:#C9CBD0">{c}</div></div></div>'
        for n, c, sc in cats)
    bysrc = ('<div data-st="sources">' + nav('媒体库') + lib_tabs('按播放源') + src_list('NAS') +
             '<div class="abs" style="left:488px;top:200px"><div class="t-head">NAS</div>'
             '<div class="t-cap c2" style="margin-top:2px">Jellyfin · 192.168.1.20</div></div>'
             f'<div class="abs" style="left:488px;top:300px;width:728px;display:grid;grid-template-columns:repeat(3,1fr);gap:24px">{tiles}</div>'
             + cursor(160, 430) + '</div>')

    offline = ('<div data-st="offline">' + nav('媒体库') + lib_tabs('按播放源') + src_list('旧电脑共享') +
               f'<div class="abs" style="left:488px;top:220px;width:700px">{ic("alert", 48, "cd")}'
               '<div class="t-head" style="margin-top:20px">连不上「旧电脑共享」</div>'
               '<div class="t-body c2" style="margin-top:8px">这台电脑可能关机了。它的 41 部片子还在「电影」「剧集」里，播放时再连。</div>'
               '<div class="t-cap c2" style="margin-top:4px">上次连上：昨天 21:40</div>'
               f'<div class="btns" style="margin-top:32px"><span class="btn primary is-hover">{ic("refresh")}重试</span>'
               '<span class="btn">检查设置</span></div></div>' + cursor(636, 560) + '</div>')

    radio = lambda t, sub, on=False, h=False, lead=None: row(
        t, sub, lead, f'<span class="val" style="color:var(--text)">{ic("check", 28) if on else ""}</span>',
        cls='is-hover' if h else '')
    filt = ('<div data-st="filter">' + nav('媒体库') + lib_tabs('电影') + lib_tools(hover='src') + status.replace('breath', 'breath" style="animation:none') + gridbox(clean) +
            '<div class="scrim"></div><div class="sheet" style="left:330px;top:24px;width:620px">'
            f'<span class="ibtn bg" style="position:absolute;right:28px;top:28px">{ic("close")}</span>'
            '<div class="t-head">只看哪个播放源</div>'
            '<div class="t-cap c2" style="margin-top:4px">在几个源里都有的片子，选哪个源都会出现</div>'
            '<div class="list" style="margin:20px -24px 0">'
            + radio('全部播放源', '846 部', True) + radio('书房 Mac', '212 部', lead='computer')
            + radio('NAS', '604 部 · Jellyfin', h=True, lead='server') + radio('Google Drive', '96 部', lead='cloud')
            + radio('旧电脑共享', '<span class="cd">41 部 · 连不上</span>', lead='folder') + '</div></div>'
            + cursor(640, 400) + '</div>')

    states = [
        ('movies', '电影', '媒体库默认打开合并后的「电影」：所有播放源的电影放在一起，同一部只出现一次。右上角两个按钮：只看哪个源、怎么排序。整理进度只在这里和首页说一句。'),
        ('other', '其他视频', '认不出来的视频不硬塞进电影：放在「其他视频」，用画面截帧或生成的色块，标题就是文件名整理后的样子。'),
        ('sources', '按播放源', '原来的媒体库还在：左边播放源，右边这个源自己的分类和文件夹。悬停不切换右栏，必须点一下。'),
        ('filter', '只看一个源', '筛选只改网格，不改首页。连不上的源照样能选，它的片子在列表里，播放时才去连。'),
        ('metaerr', '资料拿不到', '只有出问题才说话：连不上 TMDB 时，一行红字说清楚影响了什么（新加的片子先用文件名），给「重试」和去设置的路。'),
        ('offline', '源连不上', '源掉线不会让它的片子从合并的行里消失：说清楚它们还在，播放时再连。'),
    ]
    return panel_page('媒体库', '电影 · 剧集 · 其他视频 · 按播放源', states,
                      movies + other + bysrc + filt + metaerr + offline, CSS)


# ====================================================================== movie
def vbtn(lab, val, h=False):
    return (f'<div class="vbtn{" is-hover" if h else ""}"><div class="t-cap c2">{lab}</div>'
            f'<div class="v">{val}</div></div>')


def faces(people, top, left=64):
    out = ''.join(f'<div class="face"><div class="ph" style="background:{TINTS[(i * 3) % 8]}">{n[0]}</div>'
                  f'<div class="nm">{n}</div><div class="rl">{r}</div></div>'
                  for i, (n, r) in enumerate(people))
    return f'<div class="abs" style="left:{left}px;top:{top}px;display:flex;gap:32px">{out}</div>'


CAST = [('林岚', '饰 老引航员'), ('周砚', '饰 阿川'), ('陈一禾', '饰 港务长'), ('许望', '饰 船长'),
        ('沈白', '饰 小满'), ('顾长庚', '导演'), ('叶青', '编剧'), ('孟夏', '摄影')]


def movie():
    bg = (f'<div class="abs" style="inset:0" data-st="default picker error versions unsure">{scene("harbor")}'
          '<div class="scrim-l"></div><div class="scrim-b" style="height:50%"></div></div>'
          '<div class="abs" style="inset:0;background:#1A1D20" data-st="loading"></div>')
    values = (f'<div class="abs" style="left:64px;right:64px;top:584px;display:flex;gap:16px" data-st="default picker error unsure">'
              + vbtn('3D', '自动转换 · 标准') + vbtn('字幕', '简体中文') + vbtn('音轨', 'English 5.1') + vbtn('版本 · 3 个', '书房 Mac · 4K') + '</div>'
              f'<div class="abs" style="left:64px;right:64px;top:584px;display:flex;gap:16px" data-st="versions">'
              + vbtn('3D', '自动转换 · 标准') + vbtn('字幕', '简体中文') + vbtn('音轨', 'English 5.1') + vbtn('版本 · 3 个', '书房 Mac · 4K', True) + '</div>'
              '<div class="abs" style="left:64px;right:64px;top:584px;display:flex;gap:16px" data-st="loading">'
              + ''.join('<div class="sk" style="flex:1;height:96px;border-radius:16px"></div>' for _ in range(4)) + '</div>')
    text = ('<div class="abs" style="left:64px;top:140px;width:680px" data-st="default picker error versions loading unsure">'
            '<div class="t-display">雾港</div>'
            '<div class="t-cap c2" style="margin-top:14px">2025 · 剧情 · 1 小时 52 分 · TMDB 7.8</div>'
            '<div class="t-body" style="margin-top:14px;color:#C4C6CB">海港封雾七天，老引航员要把最后一艘船带进港。</div>'
            f'<div class="btns" style="margin-top:32px"><span class="btn primary" data-st="default picker error versions unsure">{ic("play")}继续播放</span>'
            f'<span class="btn primary" data-st="loading">{ic("spinner", cls="spin")}正在准备</span>'
            f'<span class="btn">{ic("restart")}从头播放</span><span class="ibtn bg">{ic("heart")}</span>'
            f'<span class="ibtn bg">{ic("more")}</span></div>'
            '<div style="margin-top:22px;display:flex;align-items:center;gap:16px" data-st="default picker loading versions">'
            '<div class="pbar" style="width:200px"><b style="width:66%"></b></div><span class="t-cap c2">剩余 38 分钟</span></div>'
            '<div style="margin-top:18px;display:flex;align-items:center;gap:16px" data-st="unsure">'
            f'<span class="notice c2">{ic("alert")}自动认的，不太有把握</span>'
            '<span class="btn sm is-hover">改一下</span></div>'
            '<div style="margin-top:18px;display:flex;align-items:center;gap:16px" data-st="error">'
            f'<span class="notice cd">{ic("alert")}书房 Mac 没有响应</span>'
            f'<span class="btn sm is-hover">换成 NAS 的版本</span><span class="btn sm ghost">{ic("refresh")}重试</span></div>'
            '</div>')
    radio = lambda t, on=False, h=False: row(t, None, None, f'<span class="val" style="color:var(--text)">{ic("check", 28) if on else ""}</span>',
                                             cls=('c ' + ('is-hover' if h else '')))
    picker = ('<div data-st="picker"><div class="scrim"></div>'
              '<div class="sheet" style="left:300px;top:66px;width:680px">'
              f'<span class="ibtn bg" style="position:absolute;right:28px;top:28px">{ic("close")}</span>'
              '<div class="t-head">3D</div>'
              '<div class="t-cap c2" style="margin-top:4px">只对《雾港》生效。默认值在 设置 › 播放与 3D</div>'
              '<div class="list" style="margin:24px -24px 0">'
              + radio('自动转换（推荐）', True) + radio('原片是左右 3D') + radio('原片是上下 3D', h=True) +
              '</div><div style="margin-top:24px;display:flex;align-items:center;justify-content:space-between">'
              f'<span class="t-body" style="font-weight:500">强度</span>{seg(["关闭", "柔和", "标准", "强烈"], "标准")}</div></div>'
              + cursor(560, 400) + '</div>')
    vrow = lambda lead, t, sub, on=False, h=False: row(
        t, sub, lead, f'<span class="val" style="color:var(--text)">{ic("check", 28) if on else ""}</span>',
        cls='is-hover' if h else '')
    versions = ('<div data-st="versions"><div class="scrim"></div>'
                '<div class="sheet" style="left:240px;top:56px;width:800px">'
                f'<span class="ibtn bg" style="position:absolute;right:28px;top:28px">{ic("close")}</span>'
                '<div class="t-head">版本</div>'
                '<div class="t-cap c2" style="margin-top:4px">《雾港》在 3 个播放源里有。选的版本记在这部片子上</div>'
                '<div class="list" style="margin:20px -24px 0">'
                + vrow('computer', '书房 Mac', '4K HDR · HEVC · 58.2 GB · 看到 1:14:00', True)
                + vrow('server', 'NAS', '1080p · H.264 · 12.4 GB · Jellyfin', h=True)
                + vrow('folder', '旧电脑共享', '<span class="cd">连不上</span> · 1080p · 9.1 GB')
                + '</div><div class="t-cap c2" style="margin-top:20px">两个版本时长相差不到 2% 时，换过去也从 1:14:00 接着看。</div></div>'
                + cursor(640, 330) + '</div>')

    info = ('<div data-st="info">'
            f'<div class="abs" style="left:0;top:-472px;width:1280px;height:720px">{scene("harbor")}'
            '<div class="scrim-l"></div><div class="scrim-b" style="height:50%"></div></div>'
            '<div class="abs" style="left:0;right:0;top:248px;bottom:0;background:var(--bg)"></div>'
            '<div class="abs" style="left:64px;right:64px;top:112px;display:flex;gap:16px">'
            + vbtn('3D', '自动转换 · 标准') + vbtn('字幕', '简体中文') + vbtn('音轨', 'English 5.1') + vbtn('版本 · 3 个', '书房 Mac · 4K') + '</div>'
            '<div class="sec-title" style="top:264px">演员与主创</div>'
            + faces(CAST, 318) +
            '<div class="sec-title" style="top:528px">信息</div>'
            '<dl class="kv abs" style="left:64px;top:582px;width:620px">'
            '<dt>导演</dt><dd>顾长庚</dd><dt>类型</dt><dd>剧情 · 悬疑</dd><dt>上映</dt><dd>2025 年 3 月 · 中国</dd></dl>'
            '<dl class="kv abs" style="left:720px;top:582px;width:496px">'
            '<dt>文件</dt><dd>雾港.2025.2160p.UHD.mkv</dd><dt>位置</dt><dd>书房 Mac · 电影/雾港 (2025)</dd>'
            '<dt>资料</dt><dd>TMDB · <span style="text-decoration:underline;text-underline-offset:4px">认错了，改一下</span></dd></dl>'
            + back() + cursor(1060, 662) + '</div>')

    sk_text = ''
    states = [
        ('default', '默认', '和以前一样一屏一个焦点。新增：元数据行末尾是 TMDB 评分；「版本」块写着现在用哪个源的哪个版本，有几个。收藏旁边的「…」里放标记已看、从「接下来看」移除、认错了改一下。'),
        ('versions', '选版本', '每个版本一行：播放源、分辨率、编码、大小，看过的写看到哪里。连不上的源照样列出来，写红字，不能选。选了立即生效并记在这部片子上。'),
        ('info', '往下看', '往下滚是演员与主创和信息。头像用 TMDB 的照片，没有照片时是色块加姓的第一个字（图里全是这种）。最后一行写资料从哪里来，后面跟「认错了，改一下」。简介仍然只有一行，不放长文。'),
        ('unsure', '可能认错', '自动匹配分数不高时（§3.10.3）：在进度条的位置用灰字说一句，给「改一下」。分数够高就不说。'),
        ('picker', '3D 设置', '不变。'),
        ('loading', '加载中', '资料来自本地片库，文字立刻有。背景图后到，淡入 240 ms。'),
        ('error', '这个版本不能播', '默认版本所在的源没响应时，直接给另一个能用的版本。'),
    ]
    return panel_page('电影详情', '背景图 · 版本 · 演员与信息', states,
                      bg + text + values + versions + picker + info
                      + '<div data-st="default">' + back() + cursor(1180, 664) + '</div>'
                      + '<div data-st="picker loading error unsure versions">' + back() + '</div>'
                      + '<div data-st="error">' + cursor(520, 470) + '</div>'
                      + '<div data-st="unsure">' + cursor(548, 470) + '</div>', CSS)


# ====================================================================== series
def series():
    hues = ['hue-rotate(-14deg) brightness(.95)', 'hue-rotate(10deg) brightness(.85)', 'brightness(.7) saturate(.8)',
            'brightness(.55) hue-rotate(20deg)', 'hue-rotate(-30deg) saturate(.7) brightness(1.05)', 'brightness(.8)']
    eps = [('1', '灯塔', '已看完'), ('2', '退潮之后', '已看完'),
           ('4', '夜航', '剩 21 分钟'), ('5', '迷雾', '48 分钟'), ('6', '回港', '51 分钟')]
    cards = lambda hover: ''.join(card('tide', f'<span class="c2">{n}</span>&nbsp;&nbsp;{t}', m, 56 if n == '4' else None,
                                       cls='is-hover' if (hover and n == '5') else '', glyph=hover and n == '5', filt=hues[i + 1], meta_left=True)
                                  for i, (n, t, m) in enumerate(eps))
    skel = ''.join(f'<div style="width:264px;flex:none"><div class="sk" style="height:149px;border-radius:14px"></div>'
                   f'<div class="sk" style="width:160px;height:26px;margin-top:16px"></div></div>' for _ in range(5))
    head = (f'<div class="abs" style="left:0;top:0;width:1280px;height:480px">{scene("tide")}'
            '<div class="scrim-l"></div><div class="scrim-b" style="height:60%"></div></div>'
            + back() +
            '<div class="abs" style="left:64px;top:112px;width:900px">'
            '<div class="t-display">潮汐表</div>'
            '<div class="t-cap c2" style="margin-top:12px">剧集 · 3 季 · 2023–2025 · TMDB 8.2</div>'
            '<div class="t-body" style="margin-top:12px;color:#C4C6CB">小镇气象员在一份旧潮汐表里，找到父亲留下的线索。</div>'
            f'<div class="btns" style="margin-top:26px"><span class="btn primary">{ic("play")}继续播放 · 第 2 季第 4 集</span>'
            '<span class="btn" data-st="default loading">来源 · 书房 Mac</span>'
            '<span class="btn is-hover" data-st="source">来源 · 书房 Mac</span>'
            f'<span class="ibtn bg">{ic("heart")}</span><span class="ibtn bg">{ic("more")}</span></div></div>')
    tabs = lambda s: ('<div class="abs" style="left:38px;top:404px;display:flex;gap:8px">'
                      + ''.join(f'<span class="tab{" sel" if t == s else ""}">{t}</span>' for t in ('第 1 季', '第 2 季', '第 3 季')) + '</div>')
    default = ('<div data-st="default">' + head + tabs('第 2 季') +
               '<div class="seasoncap t-cap c2">有 6 / 10 集</div>'
               f'<div class="shelf-row" style="top:488px">{cards(True)}</div>' + cursor(1160, 600) + '</div>')
    loading = ('<div data-st="loading">' + head + tabs('第 3 季') +
               f'<div class="shelf-row" style="top:488px">{skel}</div>' + cursor(470, 452) + '</div>')
    radio = lambda lead, t, sub, on=False, h=False: row(
        t, sub, lead, f'<span class="val" style="color:var(--text)">{ic("check", 28) if on else ""}</span>',
        cls='is-hover' if h else '')
    source = ('<div data-st="source">' + head + tabs('第 2 季') + '<div class="seasoncap t-cap c2">有 6 / 10 集</div>'
              f'<div class="shelf-row" style="top:488px">{cards(False)}</div>'
              '<div class="scrim"></div><div class="sheet" style="left:260px;top:96px;width:760px">'
              f'<span class="ibtn bg" style="position:absolute;right:28px;top:28px">{ic("close")}</span>'
              '<div class="t-head">这部剧先用哪个播放源</div>'
              '<div class="t-cap c2" style="margin-top:4px">某一集这里没有，就自动用别的源里的</div>'
              '<div class="list" style="margin:20px -24px 0">'
              + radio('computer', '书房 Mac', '第 1–3 季 · 24 集 · 1080p', True)
              + radio('cloud', 'Google Drive', '第 2 季 · 6 集 · 4K', h=True)
              + '</div></div>' + cursor(620, 390) + '</div>')
    info = ('<div data-st="info">'
            f'<div class="abs" style="left:0;top:-400px;width:1280px;height:480px">{scene("tide")}'
            '<div class="scrim-l"></div><div class="scrim-b" style="height:60%"></div></div>'
            + tabs('第 2 季').replace('left:38px;top:404px', 'left:120px;top:34px') +
            f'<div class="shelf-row" style="top:116px">{cards(False)}</div>'
            '<div class="sec-title" style="top:326px">演员与主创</div>'
            + faces([('沈白', '饰 林汐'), ('许望', '饰 父亲'), ('周砚', '饰 阿川'), ('林岚', '饰 校长'),
                     ('陈一禾', '饰 渔民'), ('孟夏', '主创'), ('顾长庚', '导演'), ('叶青', '编剧')], 380) +
            '<div class="sec-title" style="top:582px">信息</div>'
            '<dl class="kv abs" style="left:64px;top:636px;width:620px">'
            '<dt>类型</dt><dd>剧情 · 悬疑</dd><dt>首播</dt><dd>2023 年 · 中国</dd></dl>'
            '<dl class="kv abs" style="left:720px;top:636px;width:496px">'
            '<dt>文件夹</dt><dd>书房 Mac · 剧集/潮汐表</dd>'
            '<dt>资料</dt><dd>TMDB · <span style="text-decoration:underline;text-underline-offset:4px">认错了，改一下</span></dd></dl>'
            + back() + cursor(500, 250) + '</div>')
    states = [
        ('default', '选季选集', '集的标题、截图来自 TMDB。季标签右边一句「有 6 / 10 集」：只列出手上有的集（这里没有第 3 集），不画缺的。'),
        ('source', '先用哪个源', '一部剧分散在几个源里时，头部多一个「来源」按钮。选的是这部剧的首选源，缺的集自动从别的源补。只有一个源时不出现。'),
        ('info', '往下看', '往下滚时季标签吸在返回按钮右边。集列表下面是演员与主创和信息，同电影。'),
        ('loading', '切换季', '不变：标签立即变，集列表换成同尺寸骨架。'),
    ]
    return panel_page('剧集详情', '选季选集 · 来源 · 演员', states, default + source + info + loading, CSS)


# ====================================================================== fix match
def fixmatch():
    under = (f'<div class="abs" style="inset:0">{scene("harbor")}<div class="scrim-l"></div></div>'
             '<div class="abs t-display" style="left:64px;top:140px">雾港</div>' + back() + '<div class="scrim"></div>')
    head = lambda title, sub: (
        f'<span class="ibtn bg" style="position:absolute;right:28px;top:28px">{ic("close")}</span>'
        f'<div class="t-head">{title}</div><div class="t-cap c2 one" style="margin-top:4px;max-width:820px">{sub}</div>')
    fname = '雾港.Wu.Gang.2160p.UHD.BluRay.x265-FOG.mkv · NAS'
    query = lambda q, hover=False: (
        '<div style="margin-top:20px;display:flex;gap:16px;align-items:center">'
        f'<div class="qbox{" is-hover" if hover else ""}" style="flex:1">{ic("search")}<span>{q}</span></div>'
        + seg(['电影', '剧集'], '电影') + '</div>')
    pp = lambda sc, filt='': f'<div class="pp">{scene(sc, f"filter:{filt}" if filt else "")}</div>'
    cand = lambda sc, t, meta, ov, cls='', right='', filt='': (
        f'<div class="cand {cls}">{pp(sc, filt)}<div class="main"><div class="tl one">{t}</div>'
        f'<div class="ov">{meta}</div><div class="ov">{ov}</div></div>{right}</div>')
    cands = (cand('harbor', '雾港', '2025 · 电影 · 剧情', '海港封雾七天，老引航员要把最后一艘船带进港。', 'cur',
                  '<span class="val t-cap c2">现在是这个</span>')
             + cand('harbor', '雾港', '1998 · 电影 · 犯罪', '走私船在雾里失踪，港口警察追查二十年前的旧案。', 'is-hover', '', 'grayscale(.6) brightness(.8)')
             + cand('tide', '雾港往事', '2016 · 剧集 · 剧情', '三代人在同一座港口城市里的故事。'))
    foot = ('<div style="margin-top:12px;display:flex;gap:16px">'
            '<span class="btn sm">按 TMDB 编号找</span><span class="btn sm ghost">不是影视，只用文件名</span></div>')
    sheet = lambda inner, top=20, h=None: (f'<div class="sheet" style="left:120px;top:{top}px;width:1040px'
                                           f'{";height:" + str(h) + "px" if h else ""}">{inner}</div>')
    default = ('<div data-st="default">' + under + sheet(
        head('认错了，改一下', fname) + query('雾港')
        + f'<div class="list" style="margin:12px -24px 0;gap:4px">{cands}</div>' + foot) + cursor(900, 396) + '</div>')

    skc = ''.join('<div class="cand"><div class="pp sk" style="border-radius:8px"></div><div class="main">'
                  '<div class="sk" style="width:220px;height:30px"></div><div class="sk" style="width:180px;height:24px;margin-top:10px"></div>'
                  '<div class="sk" style="width:520px;height:24px;margin-top:8px"></div></div></div>' for _ in range(3))
    searching = ('<div data-st="searching">' + under + sheet(
        head('认错了，改一下', fname) + query('Wu Gang') +
        '<div class="notice c2" style="margin-top:18px"><span class="breath"></span>正在问 TMDB…</div>'
        f'<div class="list" style="margin:8px -24px 0">{skc}</div>') + '</div>')

    keys = ''.join(f'<span class="key{" is-hover" if k == "3" else ""}">{k}</span>' for k in '123456789')
    keys += f'<span class="key">{ic("chev-l")}</span><span class="key">0</span><span class="key" style="font-size:24px">清空</span>'
    byid = ('<div data-st="byid">' + under + sheet(
        head('按 TMDB 编号找', '在 TMDB 网页地址里：themoviedb.org/movie/<b style="color:var(--text)">1234567</b>') +
        '<div style="margin-top:28px;display:flex;gap:48px">'
        '<div style="width:420px">' + seg(['电影', '剧集'], '电影') +
        '<div class="numv" style="margin-top:20px">104823<span class="caret"></span></div>'
        '<div class="t-cap c2" style="margin-top:14px">找到了，点它就改：</div>'
        '<div class="list" style="margin:8px -24px 0">'
        + cand('harbor', '雾港', '1998 · 电影 · 犯罪', '走私船在雾里失踪…', 'is-hover', '', 'grayscale(.6) brightness(.8)')
        + '</div></div>'
        f'<div style="width:300px;display:grid;grid-template-columns:repeat(3,1fr);gap:12px">{keys}</div></div>'
        '<div class="btns" style="margin-top:20px"><span class="btn ghost">取消</span></div>', top=40) + cursor(904, 240) + '</div>')

    scope = ('<div data-st="scope">' + f'<div class="abs" style="inset:0">{scene("tide")}<div class="scrim-l"></div></div>'
             '<div class="abs t-display" style="left:64px;top:112px">潮汐</div>' + back() + '<div class="scrim"></div>'
             '<div class="sheet" style="left:240px;top:150px;width:800px">'
             '<div class="t-head">把这 10 个文件都认成《潮汐表》？</div>'
             '<div class="t-body c2" style="margin-top:8px">它们在同一个文件夹「剧集/潮汐 S02」里，文件名都按第 2 季编号。</div>'
             '<div class="btns" style="margin-top:32px"><span class="btn primary is-hover">都改</span><span class="btn">只改这一个</span>'
             '<span class="btn ghost">取消</span></div></div>' + cursor(396, 406) + '</div>')

    epnum = ('<div data-st="epnum">' + f'<div class="abs" style="inset:0">{scene("tide")}<div class="scrim-l"></div></div>'
             + back() + '<div class="scrim"></div>' + sheet(
                 head('这是第几季第几集', 'Tide.Table.EP05.Final.mkv · Google Drive') +
                 '<div style="margin-top:36px;display:flex;gap:96px">'
                 '<div><div class="t-cap c2">季</div><div class="stepper" style="margin-top:12px">'
                 f'<span class="ibtn bg">{ic("minus")}</span><span class="v">2</span><span class="ibtn bg">{ic("plus")}</span></div></div>'
                 '<div><div class="t-cap c2">集</div><div class="stepper" style="margin-top:12px">'
                 f'<span class="ibtn bg">{ic("minus")}</span><span class="v">5</span><span class="ibtn bg is-hover">{ic("plus")}</span></div></div></div>'
                 '<div class="t-body" style="margin-top:32px">第 2 季第 5 集 · 迷雾</div>'
                 '<div class="t-cap c2" style="margin-top:4px">这一集已经有 1 个文件（书房 Mac），改完会变成它的另一个版本。</div>'
                 '<div class="btns" style="margin-top:32px"><span class="btn primary">就是这一集</span><span class="btn ghost">取消</span></div>',
                 top=96) + cursor(806, 340) + '</div>')

    done = ('<div data-st="done">' + f'<div class="abs" style="inset:0">{scene("harbor", "filter:grayscale(.6) brightness(.8)")}'
            '<div class="scrim-l"></div><div class="scrim-b" style="height:50%"></div></div>' + back() +
            '<div class="abs" style="left:64px;top:140px;width:680px"><div class="t-display">雾港</div>'
            '<div class="t-cap c2" style="margin-top:14px">1998 · 犯罪 · 1 小时 46 分 · TMDB 6.9</div>'
            '<div class="t-body" style="margin-top:14px;color:#C4C6CB">走私船在雾里失踪，港口警察追查二十年前的旧案。</div>'
            f'<div class="btns" style="margin-top:32px"><span class="btn primary">{ic("play")}继续播放</span>'
            f'<span class="btn">{ic("restart")}从头播放</span><span class="ibtn bg">{ic("heart")}</span>'
            f'<span class="ibtn bg">{ic("more")}</span></div>'
            '<div style="margin-top:22px;display:flex;align-items:center;gap:16px">'
            '<div class="pbar" style="width:200px"><b style="width:70%"></b></div><span class="t-cap c2">剩余 32 分钟</span></div></div>'
            '<div class="toast2">已改成《雾港》（1998） <span class="btn sm is-hover">撤销</span></div>' + cursor(812, 668) + '</div>')

    states = [
        ('default', '候选', '一个大弹层，不跳页。顶上是文件名和所在的源，搜索词预先填好整理后的片名（有年份时带年份）。这个文件名没有年份，两部《雾港》分不出来，所以当初是「不太有把握」。点一个候选就改，改完能撤销，所以不需要「确定」。'),
        ('searching', '搜索中', '点搜索框用系统键盘改词（这是搜索，§4.6 允许）。搜的是 TMDB，或者装了的资料插件。'),
        ('byid', '按编号找', '编号只有数字：用面板上的数字键，不弹键盘。停手一秒自动去找，找到的那一部显示在下面，点它就改。'),
        ('scope', '一起改', '同一个文件夹里按同一个名字认出来的其他文件，问一次要不要一起改。'),
        ('epnum', '改集数', '剧认对了、集数认错了时，用两个加减按钮改季和集。改到已经有文件的集，就变成那一集的另一个版本。'),
        ('done', '改好了', '回到详情，整页换成新资料。看到哪里跟着文件走，所以进度还在。底部一条提示可以撤销，5 秒后消失。'),
    ]
    return panel_page('认错了，改一下', '换匹配 · 按编号 · 改集数', states,
                      default + searching + byid + scope + epnum + done, CSS)


# ====================================================================== settings
CATS = ['播放源与插件', '资料来源', '首页', '串流', '播放与 3D', '屏幕与环境', '弹幕与字幕', '投屏', '手柄与手势', '隐私', '关于']


def settings():
    def side(s, scroll=0):
        rows = ''.join(row(c, None, None, '', cls='c ' + ('sel' if c == s else '')) for c in CATS)
        return f'<div class="abs list" style="left:40px;top:{120 - scroll}px;width:344px">{rows}</div>'

    def pane(title, rows, sub=None, backbtn=False):
        b = f'<span class="ibtn bg" style="margin:0 12px 0 -8px">{ic("chev-l")}</span>' if backbtn else ''
        s = f'<div class="t-cap c2" style="margin-top:2px">{sub}</div>' if sub else ''
        return (f'<div class="abs" style="left:456px;top:{112 if backbtn else 124}px;display:flex;align-items:center">{b}'
                f'<div><div class="t-head">{title}</div>{s}</div></div>'
                f'<div class="abs list" style="left:432px;top:{222 if sub else 204 if backbtn else 186}px;width:808px">{rows}</div>')

    play = (row('默认 3D 强度', '每部片子还能单独调', None, seg(['关闭', '柔和', '标准', '强烈'], '标准', '强烈'), cls='is-hover') +
            row('识别原生 3D 片源', '左右、上下格式直接按 3D 播放', None, '<span class="tog on"></span>') +
            row('深度计算', '画质优先更耗电、更热', None, seg(['流畅优先', '画质优先'], '流畅优先')) +
            row('漂浮感', '弹幕和字幕浮在画面前多少', None, f'<span class="val">自动 · 35%{ic("chev-r")}</span>') +
            row('层次', '弹幕前后拉开多远', None, seg(['关', '浅', '中', '深'], '中')) +
            row('片尾自动播下一集', None, None, '<span class="tog on"></span>'))
    screen = (row('默认屏幕大小', '播放时随时能改', None, seg(['小', '中', '大', '巨幕'], '中')) +
              row('默认距离', None, None, seg(['2 m', '3 m', '5 m'], '3 m')) +
              row('播放时调暗房间', '像影院熄灯，暂停时亮回来', None, '<span class="tog on"></span>', cls='is-hover') +
              row('曲度', '0% 是平面，屏幕大时可调高', None,
                  '<span style="display:flex;align-items:center"><span class="mslider"><i style="left:0%"></i></span>'
                  '<span class="val" style="min-width:64px;justify-content:flex-end">0%</span></span>') +
              row('默认环境', None, None, f'<span class="val">透视{ic("chev-r")}</span>'))
    about = (row('版本', None, None, '<span class="val">0.1.0 · 2026-11-24</span>') +
             row('开源许可', '以 GPLv3 发布，源代码公开', None, chev()) +
             row('第三方组件', 'MoonlightXR、Sunshine、UxPlay、ZipDepth 等', None, chev()) +
             row('影片资料', '来自 TMDB。本产品使用 TMDB API，但未获 TMDB 认可或认证', None, chev(), cls='is-hover') +
             row('崩溃报告', '开启后，出错时把日志发给开发者', None, '<span class="tog"></span>') +
             row('检查更新', None, None, '<span class="val">已是最新</span>'))

    meta = (row('片子旁边的资料', '先读 .nfo、poster.jpg、fanart.jpg，不联网', None, '<span class="tog on"></span>') +
            row('TMDB', '能连上 · 经 api.tmdb.org', None, chev(), cls='is-hover') +
            row('资料语言', '没有中文资料时用英文', None, seg(['简体中文', 'English'], '简体中文')) +
            row('资料插件', '还没有。装了豆瓣这类插件，会排在 TMDB 后面', None, chev()) +
            row('整理进度', '1,204 个文件 · 认出 1,150 个 · 没认出 54 个', None, chev()))

    tmdb = (row('连接', '<span class="cd">连不上 · 两个官方地址都试过 · 8 分钟后再试</span>', None,
                '<span class="btn sm is-hover">重试</span>') +
            row('接口地址', '连不上时，可以填一个代理或镜像', None, f'<span class="val">自动{ic("chev-r")}</span>') +
            row('图片地址', '海报和背景图从哪里下载', None, f'<span class="val">自动{ic("chev-r")}</span>') +
            row('自己的 API 密钥', '不填就用内置的', None, f'<span class="val">用内置的{ic("chev-r")}</span>'))
    tmdb_note = ('<div class="abs t-cap c2" style="left:456px;top:604px;width:760px">影片资料和图片来自 TMDB。'
                 '本产品使用 TMDB API，但未获 TMDB 认可或认证。</div>')

    phone = ('<div class="scrim"></div><div class="sheet" style="left:180px;top:96px;width:920px;display:flex;gap:48px">'
             f'<div class="qr">{qr(232, 11)}</div><div style="flex:1">'
             '<div class="t-head">在手机上填 TMDB 接口地址</div>'
             '<div class="t-body c2" style="margin-top:8px">比如你自己架的代理。填完，头显会先试一下能不能用。留空就是自动。</div>'
             '<div class="notice c2" style="margin-top:24px"><span class="breath"></span>等待手机…</div>'
             '<div class="t-cap c2" style="margin-top:24px">扫不了码？用手机浏览器打开</div>'
             '<div class="t-body" style="font-weight:600;margin-top:2px">192.168.1.31:8080 · 验证码 4823</div>'
             '<div class="btns" style="margin-top:32px"><span class="btn">改用头显键盘</span><span class="btn ghost">取消</span></div>'
             '</div></div>')

    um = [('[FOG] 雾中 第03话 (1080p).mkv', 'Google Drive · 下载/2024-03'),
          ('VID_20250812_1930.mp4', '本机 · Camera'),
          ('Lecture 07 - Fourier.mp4', '书房 Mac · 课程'),
          ('2019.12.31 跨年.mov', '本机 · Movies'),
          ('CD2.avi', '旧电脑共享 · 老电影/未命名')]
    unmatched = ''.join(row(t, s, None, f'<span class="btn sm{" is-hover" if i == 0 else ""}">认一下</span>') for i, (t, s) in enumerate(um))

    hrow = lambda t, s, on, cls='': row(t, s, None, f'<span class="ibtn">{ic("updown")}</span><span class="tog{" on" if on else ""}"></span>', cls=cls)
    rows_def = [('接下来看', '没看完的，和在追的剧的下一集', True), ('最近添加', '所有播放源里新加的', True),
                ('电影', '合并后的全部电影', True), ('剧集', '合并后的全部剧集', True), ('收藏', None, True),
                ('其他视频', '认不出的视频', False), ('NAS · 最近添加', 'Jellyfin 自己的行', True), ('NAS · 电影', 'Jellyfin 自己的行', True)]
    home_rows = ''.join(hrow(t, s, on, 'is-hover' if t == '收藏' else '') for t, s, on in rows_def)
    moved = [rows_def[0], rows_def[1], rows_def[4], rows_def[2], rows_def[3], rows_def[5], rows_def[6]]
    home_moved = ''.join(hrow(t, s, on, 'pick' if t == '收藏' else '') for t, s, on in moved)
    movebar = ('<div class="bar-fixed"><span class="t-body" style="font-weight:500;flex:1">正在移动「收藏」· 第 3 行</span>'
               f'<span class="btn sm is-hover">{ic("chev-u")}上移</span><span class="btn sm">{ic("chev-d")}下移</span>'
               '<span class="btn sm primary">完成</span></div>')

    body = ('<div data-st="default">' + nav(None, gear=True) + side('播放与 3D') + pane('播放与 3D', play) + cursor(1202, 248) + '</div>'
            '<div data-st="screen">' + nav(None, gear=True) + side('屏幕与环境') + pane('屏幕与环境', screen) + cursor(940, 440) + '</div>'
            '<div data-st="meta">' + nav(None, gear=True) + side('资料来源') + pane('资料来源', meta) + cursor(900, 330) + '</div>'
            '<div data-st="tmdb">' + nav(None, gear=True) + side('资料来源') + pane('TMDB', tmdb, backbtn=True) + tmdb_note + cursor(1196, 268) + '</div>'
            '<div data-st="proxy">' + nav(None, gear=True) + side('资料来源') + pane('TMDB', tmdb.replace(' is-hover', ''), backbtn=True) + tmdb_note + phone + '</div>'
            '<div data-st="unmatched">' + nav(None, gear=True) + side('资料来源') + pane('没认出的 54 个文件', unmatched, backbtn=True) + cursor(1196, 268) + '</div>'
            '<div data-st="home">' + nav(None, gear=True) + side('首页') + pane('首页', home_rows, '从上到下就是首页的顺序。关掉的行，媒体库里照样有') + cursor(1092, 664) + '</div>'
            '<div data-st="homemove">' + nav(None, gear=True) + side('首页') + pane('首页', home_moved, '从上到下就是首页的顺序。关掉的行，媒体库里照样有') + movebar + cursor(960, 660) + '</div>'
            '<div data-st="about">' + nav(None, gear=True) + side('关于', 320) + pane('关于', about) + cursor(900, 470) + '</div>')
    states = [
        ('default', '播放与 3D', '左栏分类比以前多了「资料来源」和「首页」，排在「播放源与插件」后面。左栏可以滚动。'),
        ('screen', '屏幕与环境', '和播放中调色板里改的是同一个值（§3.8）。原来的「曲面屏幕」开关并进了「曲度」滑杆，出厂 0% 是平面。'),
        ('meta', '资料来源', '先读片子旁边的 .nfo 和图片，再问 TMDB，再问资料插件。正常时 TMDB 一行只写「能连上」。'),
        ('tmdb', 'TMDB 连不上', '连不上时这一页说清楚试过哪些地址、多久后自动再试。接口地址、图片地址、自己的密钥都可以不填。最下面是 TMDB 要求的署名。'),
        ('proxy', '填代理地址', '地址交给手机填（§4.6）。填完先试一次 /configuration，不通就原地说「这个地址不是 TMDB 接口」，不保存。'),
        ('unmatched', '没认出的', '整理进度点进来：没认出的文件一个一行，写文件名和位置，「认一下」打开 认错了，改一下。'),
        ('home', '首页', '每一行一个开关。顺序不靠拖：射线拖着一行上下走很难稳。点行尾的上下箭头，把这一行拿起来。'),
        ('homemove', '移动一行', '拿起的行升起来，底部出现固定的「上移 / 下移 / 完成」。按钮不动、行在动，所以连点几下都点在同一个按钮上。'),
        ('about', '关于', '多了「影片资料」一行：点进去是 TMDB 的标志和署名（TMDB 的使用条款要求）。崩溃报告仍然默认关闭。'),
    ]
    return panel_page('设置', '资料来源 · 首页', states, body, CSS)
