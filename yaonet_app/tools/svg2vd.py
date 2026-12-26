#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把网页那份 SVG 图标原样转成 Android VectorDrawable。

为什么需要它：VectorDrawable 不吃 SVG 文件（AAPT 不认），也不支持完整 SVG。
但网页里这些线性图标只用到了 path / circle / rect / line / polyline，
全部落在 VectorDrawable 支持的那一小撮里，所以可以逐字搬几何、一个都不手抄。

手抄的代价已经验证过了：把 <circle cx cy r> 手工写成 pathData 时，
起点很容易错写成圆顶点 (cx, cy-r) 而不是最左点 (cx-r, cy)，
结果整个圆右移 + 上移 r —— 三个头都歪了，看着像"头跟掉了"。

用法：
  python3 tools/svg2vd.py            # 生成 res/drawable/ic_*.xml
  python3 tools/svg2vd.py --check    # 只检查有没有漂移（CI 用，漂移则退出码 1）
"""
import os, re, sys, glob
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, 'icons', 'src')
OUT = os.path.join(ROOT, 'app', 'src', 'main', 'res', 'drawable')


def num(v):
    """去掉多余的小数 0：3.50 -> 3.5，7.0 -> 7"""
    s = ('%.4f' % float(v)).rstrip('0').rstrip('.')
    return s if s not in ('', '-0') else '0'


def circle_path(cx, cy, r):
    # 起点必须是圆最左点，不是顶点。两条半圆拼成一整圈。
    d = 'M%s %sa%s %s 0 1 0 %s 0a%s %s 0 1 0 -%s 0Z' % (
        num(cx - r), num(cy), num(r), num(r), num(2 * r), num(r), num(r), num(2 * r))
    return d


def rect_path(x, y, w, h, rx, ry):
    if rx <= 0 and ry <= 0:
        return 'M%s %sh%sv%sh-%sZ' % (num(x), num(y), num(w), num(h), num(w))
    rx = min(rx, w / 2.0)
    ry = min(ry, h / 2.0)
    return ('M%s %sh%sa%s %s 0 0 1 %s %sv%sa%s %s 0 0 1 -%s %sh-%sa%s %s 0 0 1 -%s -%sv-%sa%s %s 0 0 1 %s -%sZ' % (
        num(x + rx), num(y),
        num(w - 2 * rx),
        num(rx), num(ry), num(rx), num(ry),
        num(h - 2 * ry),
        num(rx), num(ry), num(rx), num(ry),
        num(w - 2 * rx),
        num(rx), num(ry), num(rx), num(ry),
        num(h - 2 * ry),
        num(rx), num(ry), num(rx), num(ry)))


def line_path(x1, y1, x2, y2):
    return 'M%s %sL%s %s' % (num(x1), num(y1), num(x2), num(y2))


def poly_path(pts, close):
    pairs = re.findall(r'(-?[\d.]+)[,\s]+(-?[\d.]+)', pts or '')
    if len(pairs) < 2:
        return None
    d = 'M%s %s' % (num(pairs[0][0]), num(pairs[0][1]))
    for a, b in pairs[1:]:
        d += 'L%s %s' % (num(a), num(b))
    return d + ('Z' if close else '')


def attr(el, name, default=None):
    v = el.get(name)
    return default if v is None else v


def local(tag):
    return tag.split('}')[-1]


def convert(svg_path):
    tree = ET.parse(svg_path)
    root = tree.getroot()
    vb = attr(root, 'viewBox', '0 0 24 24').replace(',', ' ').split()
    vw, vh = float(vb[2]), float(vb[3])

    # 根元素上的样式是默认值，逐个元素可以覆盖（网页的 .me-ico svg{stroke-width:1.7} 就写在这里）
    def_stroke = attr(root, 'stroke', 'currentColor')
    def_width = attr(root, 'stroke-width', '2')
    def_cap = attr(root, 'stroke-linecap', 'round')
    def_join = attr(root, 'stroke-linejoin', 'round')
    def_fill = attr(root, 'fill', 'none')

    paths = []
    for el in root:
        t = local(el.tag)
        if t == 'g':
            # 只用于分组：组上的样式下发给子元素，子元素自己写了就覆盖
            kids = list(el)
            for sub in kids:
                for k in ('stroke', 'stroke-width', 'stroke-linecap', 'stroke-linejoin', 'fill'):
                    if el.get(k) is not None and sub.get(k) is None:
                        sub.set(k, el.get(k))
        else:
            kids = [el]

        for e in kids:
            et = local(e.tag)
            d = None
            if et == 'path':
                d = e.get('d')
            elif et == 'circle':
                d = circle_path(float(attr(e, 'cx', 0)), float(attr(e, 'cy', 0)), float(attr(e, 'r', 0)))
            elif et == 'rect':
                rx = float(attr(e, 'rx', attr(e, 'ry', 0)))
                ry = float(attr(e, 'ry', rx))
                d = rect_path(float(attr(e, 'x', 0)), float(attr(e, 'y', 0)),
                              float(attr(e, 'width', 0)), float(attr(e, 'height', 0)), rx, ry)
            elif et == 'line':
                d = line_path(float(attr(e, 'x1', 0)), float(attr(e, 'y1', 0)),
                              float(attr(e, 'x2', 0)), float(attr(e, 'y2', 0)))
            elif et == 'polyline':
                d = poly_path(e.get('points'), False)
            elif et == 'polygon':
                d = poly_path(e.get('points'), True)
            elif et in ('title', 'desc', 'defs', 'style'):
                continue
            else:
                print('  ! 跳过不支持的 <%s>（%s）' % (et, os.path.basename(svg_path)), file=sys.stderr)
                continue
            if not d:
                continue

            fill = attr(e, 'fill', def_fill)
            stroke = attr(e, 'stroke', def_stroke)
            sw = attr(e, 'stroke-width', def_width)
            cap = attr(e, 'stroke-linecap', def_cap)
            join = attr(e, 'stroke-linejoin', def_join)

            fill_color = '#00000000'
            if fill not in ('none', 'transparent'):
                fill_color = '#FF000000'   # currentColor / 具体色统一黑，运行时用 SRC_IN 上色
            stroke_color = '#00000000'
            if stroke not in ('none', 'transparent'):
                stroke_color = '#FF000000'

            paths.append((d, fill_color, stroke_color, float(sw), cap, join))

    return vw, vh, paths


def build_xml(svg_path):
    vw, vh, paths = convert(svg_path)
    out = ['<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           '    android:width="24dp" android:height="24dp"',
           '    android:viewportWidth="%s" android:viewportHeight="%s">' % (num(vw), num(vh))]
    for d, fc, sc, sw, cap, join in paths:
        out.append('  <path android:pathData="%s" android:fillColor="%s"' % (d, fc))
        if sc != '#00000000':
            out.append('      android:strokeColor="%s" android:strokeWidth="%s"' % (sc, num(sw)))
            out.append('      android:strokeLineCap="%s" android:strokeLineJoin="%s"/>' % (cap, join))
        else:
            out[-1] += '/>'
    out.append('</vector>')
    return '\n'.join(out) + '\n'


def main():
    check = '--check' in sys.argv
    os.makedirs(OUT, exist_ok=True)
    drift, n = [], 0
    for svg in sorted(glob.glob(os.path.join(SRC, '*.svg'))):
        name = 'ic_' + os.path.splitext(os.path.basename(svg))[0] + '.xml'
        dst = os.path.join(OUT, name)
        xml = build_xml(svg)
        old = open(dst, encoding='utf-8').read() if os.path.exists(dst) else None
        n += 1
        if old != xml:
            drift.append(name)
            if not check:
                open(dst, 'w', encoding='utf-8').write(xml)
    if check:
        if drift:
            print('图标产物和 src 不一致（跑一趟 tools/svg2vd.py 再提交）：' + ', '.join(drift), file=sys.stderr)
            return 1
        print('图标产物与 src 一致（%d 个）' % n)
    else:
        print('生成 %d 个图标，更新 %d 个' % (n, len(drift)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
