#!/usr/bin/env python3
"""PNG-иконки из вектора значка.

Единственный источник правды — vector drawables:
    res/drawable/ic_launcher_background.xml   фон плитки
    res/drawable/ic_launcher_foreground.xml   гусь
Android 8+ берёт их напрямую (adaptive icon), а для старых лаунчеров и для
превью нужны растровые mipmap-ы. Этот скрипт перерисовывает их сам: cairosvg,
librsvg и matplotlib не поставишь (пакеты не тянутся, apt требует root),
растеризатор здесь свой — сканлайн по правилу nonzero winding с
суперсэмплингом, на numpy.

Что понимает парсер — то, что реально есть в наших XML:
  * viewportWidth/viewportHeight (наш арт живёт в 512, а не в привычных 108);
  * <group pivotX pivotY scaleX scaleY translateX translateY rotation>, вложенно;
  * <path pathData> с M/m L/l H/h V/v C/c A/a Z/z и несколькими подконтурами;
  * сплошной android:fillColor либо градиент из
    <aapt:attr name="android:fillColor"> (linear и radial) со стопами <item/>;
  * ссылки @color/… по values*/colors*.xml; values-night намеренно игнорируется.

Масштаб legacy-иконок считается от габарита арта, а не подбирается глазами:
в адаптивной иконке лаунчер показывает только центральные 72dp из 108, поэтому
на полной плитке арт должен занимать те же ~82%, что и под круглой маской, —
иначе на старых устройствах гусь мелко сидит в середине.

    make_icons.py [--out res] [--preview DIR] [--preview-scale N] [--logo DIR]

--logo пишет ещё и PNG-логотипы приложения (плитка, плитка без скругления,
круг, и сам гусь на прозрачном) — те же векторы, тот же масштаб арта, поэтому
значок на телефоне и картинка в README не разъезжаются.
"""

from __future__ import annotations

import argparse
import math
import re
import xml.etree.ElementTree as ET
from pathlib import Path

import numpy as np
from PIL import Image

ANDROID = "http://schemas.android.com/apk/res/android"
AAPT = "http://schemas.android.com/aapt"
DENSITIES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
SUPER = 8          # субпикселей на сторону края на малых плитках
SUPER_BIG = 4      # и на больших его хватает, а времени вчетверо меньше
BIG_FROM = 224
RADIUS = 0.185     # скругление legacy-плитки, совпадает с маской Android
ART_FRACTION = 0.82
CURVE_TOL = 0.25   # допуск сплющивания кубик, в пикселях растра


def a(node, name, default=None):
    return node.get(f"{{{ANDROID}}}{name}", node.get(f"android:{name}", default))


def fnum(node, name, default=0.0):
    v = a(node, name)
    return float(v) if v not in (None, "") else default


# ------------------------------------------------------------------ цвет

HEX = re.compile(r"^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")


def parse_color(value: str):
    if not value:
        return None
    m = HEX.match(value.strip())
    if not m:
        return None
    h = m.group(1)
    if len(h) == 6:
        h = "FF" + h
    # Android пишет #AARRGGBB, а не #RRGGBBAA — альфа в первых двух знаках
    return np.array([int(h[2:4], 16), int(h[4:6], 16), int(h[6:8], 16), int(h[0:2], 16)],
                    np.float64)


class Palette:
    """@color/name -> RGBA. Значения-night не участвуют: значок вне темы."""

    def __init__(self, res: Path):
        self.table = {}
        for values in sorted(res.glob("values*/colors*.xml")):
            if "night" in values.parent.name:
                continue
            try:
                root = ET.parse(values).getroot()
            except ET.ParseError as exc:
                raise SystemExit(f"не разобрал {values}: {exc}")
            for item in root.findall("color"):
                if item.get("name"):
                    self.table[item.get("name")] = (item.text or "").strip()

    def resolve(self, value):
        if not value:
            return None
        value = value.strip()
        if value.startswith("@color/"):
            value = self.table.get(value[len("@color/"):], "")
        elif value.startswith("@"):
            return None
        return parse_color(value)


# ------------------------------------------------------------------ путь

TOKEN = re.compile(r"[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:[0-9]*\.?[0-9]+)(?:[eE][-+]?[0-9]+)?")


def _arc(x0, y0, rx, ry, rot, large, sweep, x1, y1):
    """Дуга SVG -> кубические Безье (спека SVG, приложение B.2.5)."""
    if (x0, y0) == (x1, y1):
        return []
    rx, ry = abs(rx), abs(ry)
    if rx == 0 or ry == 0:
        return [(x0, y0, x1, y1, x1, y1, x1, y1)]
    phi = math.radians(rot)
    cp, sp = math.cos(phi), math.sin(phi)
    dx, dy = (x0 - x1) / 2, (y0 - y1) / 2
    x1p = cp * dx + sp * dy
    y1p = -sp * dx + cp * dy
    lam = (x1p / rx) ** 2 + (y1p / ry) ** 2
    if lam > 1:                      # радиусов не хватает — увеличиваем, как велено
        rx *= math.sqrt(lam)
        ry *= math.sqrt(lam)
    num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    k = math.sqrt(max(0.0, num / den)) if den else 0.0
    if large == sweep:
        k = -k
    cxp, cyp = k * rx * y1p / ry, -k * ry * x1p / rx
    cx = cp * cxp - sp * cyp + (x0 + x1) / 2
    cy = sp * cxp + cp * cyp + (y0 + y1) / 2

    def ang(ux, uy, vx, vy):
        n = math.hypot(ux, uy) * math.hypot(vx, vy)
        v = max(-1.0, min(1.0, (ux * vx + uy * vy) / n)) if n else 1.0
        out = math.acos(v)
        return -out if ux * vy - uy * vx < 0 else out

    t1 = ang(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry)
    dt = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
    if sweep == 0 and dt > 0:
        dt -= 2 * math.pi
    elif sweep == 1 and dt < 0:
        dt += 2 * math.pi
    n = max(1, int(math.ceil(abs(dt) / (math.pi / 2))))
    dt /= n
    tan = 4 / 3 * math.tan(dt / 4)

    def at(th):
        c, s = math.cos(th), math.sin(th)
        return (cp * rx * c - sp * ry * s + cx, sp * rx * c + cp * ry * s + cy)

    def df(th):
        c, s = math.cos(th), math.sin(th)
        return (-cp * rx * s - sp * ry * c, -sp * rx * s + cp * ry * c)

    segs = []
    for _ in range(n):
        p0, d0 = at(t1), df(t1)
        p3, d3 = at(t1 + dt), df(t1 + dt)
        segs.append((p0[0], p0[1], p0[0] + tan * d0[0], p0[1] + tan * d0[1],
                     p3[0] - tan * d3[0], p3[1] - tan * d3[1], p3[0], p3[1]))
        t1 += dt
    return segs


def flatten(d: str) -> list[tuple]:
    """pathData -> сегменты (x0,y0,c1x,c1y,c2x,c2y,x3,y3)."""
    tokens = TOKEN.findall(d)
    segs: list[tuple] = []
    x = y = sx = sy = 0.0
    cmd = None
    i = 0
    while i < len(tokens):
        if not (tokens[i][0].isdigit() or tokens[i][0] in "+-."):
            cmd = tokens[i]
            i += 1
        if cmd is None:
            break
        rel = cmd.islower()
        kind = cmd.upper()
        nums = []
        while i < len(tokens) and (tokens[i][0].isdigit() or tokens[i][0] in "+-."):
            nums.append(float(tokens[i]))
            i += 1
        if kind == "M":
            for j in range(0, len(nums) - 1, 2):
                x = x + nums[j] if rel else nums[j]
                y = y + nums[j + 1] if rel else nums[j + 1]
                sx, sy = x, y
            cmd = "l" if rel else "L"     # координаты после M читаются как line-to
        elif kind == "L":
            for j in range(0, len(nums) - 1, 2):
                nx = x + nums[j] if rel else nums[j]
                ny = y + nums[j + 1] if rel else nums[j + 1]
                segs.append((x, y, nx, ny, nx, ny, nx, ny))
                x, y = nx, ny
        elif kind == "H":
            for v in nums:
                nx = x + v if rel else v
                segs.append((x, y, nx, y, nx, y, nx, y))
                x = nx
        elif kind == "V":
            for v in nums:
                ny = y + v if rel else v
                segs.append((x, y, x, ny, x, ny, x, ny))
                y = ny
        elif kind == "C":
            for j in range(0, len(nums) - 5, 6):
                v = nums[j:j + 6]
                if rel:
                    v = [v[t] + (x if t % 2 == 0 else y) for t in range(6)]
                segs.append((x, y, *v))
                x, y = v[4], v[5]
        elif kind == "A":
            for j in range(0, len(nums) - 6, 7):
                rx, ry, rot, large, sweep, nx, ny = nums[j:j + 7]
                if rel:
                    nx += x
                    ny += y
                segs.extend(_arc(x, y, rx, ry, rot, int(large), int(sweep), nx, ny))
                x, y = nx, ny
        elif kind == "Z":
            segs.append((x, y, sx, sy, sx, sy, sx, sy))
            x, y = sx, sy
        else:
            raise NotImplementedError(f"команда {cmd!r} в иконках не встречается, не умею")
    return segs


def hull(segs) -> np.ndarray:
    """Точки габарита: концы и контрольные точки сегментов."""
    pts = []
    for s in segs:
        pts += [(s[0], s[1]), (s[2], s[3]), (s[4], s[5]), (s[6], s[7])]
    return np.array(pts, np.float64)


# ------------------------------------------------------------------ матрицы

def mat_mul(m, n):
    A, B, C, D, E, F = m
    a_, b_, c_, d_, e_, f_ = n
    return [A * a_ + C * b_, B * a_ + D * b_, A * c_ + C * d_, B * c_ + D * d_,
            A * e_ + C * f_ + E, B * e_ + D * f_ + F]


def m_trans(tx, ty):
    return [1, 0, 0, 1, tx, ty]


def m_scale(sx, sy):
    return [sx, 0, 0, sy, 0, 0]


def m_rot(deg):
    r = math.radians(deg)
    return [math.cos(r), math.sin(r), -math.sin(r), math.cos(r), 0, 0]


def xform(m, pts):
    a_, b_, c_, d_, e_, f_ = m
    return np.stack([pts[:, 0] * a_ + pts[:, 1] * c_ + e_,
                     pts[:, 0] * b_ + pts[:, 1] * d_ + f_], axis=1)


# ------------------------------------------------------------------ XML

def parse_gradient(node, pal: Palette):
    for grad in node.findall("gradient"):
        stops = []
        for item in grad.findall("item"):
            col = pal.resolve(a(item, "color"))
            if col is None:
                return None
            stops.append((float(a(item, "offset", "0") or 0), col))
        if len(stops) < 2:
            c0, c1 = pal.resolve(a(grad, "startColor")), pal.resolve(a(grad, "endColor"))
            if c0 is None or c1 is None:
                return None
            stops = [(0.0, c0), (1.0, c1)]
        stops.sort(key=lambda s: s[0])
        if (a(grad, "type", "linear") or "linear") == "radial":
            return {"type": "radial", "cx": fnum(grad, "centerX"), "cy": fnum(grad, "centerY"),
                    "r": fnum(grad, "gradientRadius", 1.0) or 1.0, "stops": stops}
        return {"type": "linear", "x0": fnum(grad, "startX"), "y0": fnum(grad, "startY"),
                "x1": fnum(grad, "endX"), "y1": fnum(grad, "endY"), "stops": stops}
    return None


def parse_vector(path: Path, pal: Palette):
    """-> ((vw, vh), пути в координатах viewport вместе с матрицами групп)."""
    root = ET.parse(path).getroot()
    vw = fnum(root, "viewportWidth", 108) or 108
    vh = fnum(root, "viewportHeight", 108) or 108

    def walk(node, m):
        out = []
        for child in node:
            if child.tag == "group":
                px, py = fnum(child, "pivotX"), fnum(child, "pivotY")
                nm = mat_mul(m, m_trans(px + fnum(child, "translateX"),
                                        py + fnum(child, "translateY")))
                if fnum(child, "rotation"):
                    nm = mat_mul(nm, m_rot(fnum(child, "rotation")))
                nm = mat_mul(nm, m_scale(fnum(child, "scaleX", 1) or 1,
                                         fnum(child, "scaleY", 1) or 1))
                nm = mat_mul(nm, m_trans(-px, -py))
                out += walk(child, nm)
            elif child.tag == "path":
                data = a(child, "pathData")
                if not data:
                    continue
                grad = None
                for at in child.findall(f"{{{AAPT}}}attr"):
                    if (at.get("name") or "").split(":")[-1] == "fillColor":
                        grad = parse_gradient(at, pal)
                fill = None if grad else pal.resolve(a(child, "fillColor"))
                if grad is None and fill is None:
                    print(f"  пропуск пути без разобранной заливки в {path.name}")
                    continue
                out.append({"segs": flatten(data), "fill": fill, "grad": grad, "m": m,
                            "name": a(child, "name"),
                            "eo": (a(child, "fillType", "nonZero") or "").lower() == "evenodd"})
        return out

    return (vw, vh), walk(root, [1, 0, 0, 1, 0, 0])


# ------------------------------------------------------------------ растр

def _sub_curve(p0, c1, c2, p3, tol, out, depth=0):
    """Адаптивно плющим кубику де Кастельжо; в out пишем только концы."""
    ux, uy = p3[0] - p0[0], p3[1] - p0[1]
    l2 = ux * ux + uy * uy
    if l2 > 0:
        inv = 1.0 / math.sqrt(l2)
        d1 = abs(ux * (c1[1] - p0[1]) - uy * (c1[0] - p0[0])) * inv
        d2 = abs(ux * (c2[1] - p0[1]) - uy * (c2[0] - p0[0])) * inv
    else:
        d1 = math.hypot(c1[0] - p0[0], c1[1] - p0[1])
        d2 = math.hypot(c2[0] - p0[0], c2[1] - p0[1])
    if depth >= 12 or (d1 <= tol and d2 <= tol):
        out.append(p3)
        return
    a1 = ((p0[0] + c1[0]) / 2, (p0[1] + c1[1]) / 2)
    mid = ((c1[0] + c2[0]) / 2, (c1[1] + c2[1]) / 2)
    b2 = ((c2[0] + p3[0]) / 2, (c2[1] + p3[1]) / 2)
    a2 = ((a1[0] + mid[0]) / 2, (a1[1] + mid[1]) / 2)
    b1 = ((mid[0] + b2[0]) / 2, (mid[1] + b2[1]) / 2)
    apex = ((a2[0] + b1[0]) / 2, (a2[1] + b1[1]) / 2)
    _sub_curve(p0, a1, a2, apex, tol, out, depth + 1)
    _sub_curve(apex, b1, b2, p3, tol, out, depth + 1)


def poly_lines(segs, tol=CURVE_TOL):
    """Сегменты -> список замкнутых полилиний (по одному на подконтур)."""
    lines = []
    cur = None
    for s in segs:
        p0 = (s[0], s[1])
        if cur is None or math.hypot(p0[0] - cur[-1][0], p0[1] - cur[-1][1]) > 1e-6:
            cur = [p0]
            lines.append(cur)
        _sub_curve(p0, (s[2], s[3]), (s[4], s[5]), (s[6], s[7]), tol, cur)
    polys = []
    for pts in lines:
        if len(pts) < 3:
            continue
        if math.hypot(pts[0][0] - pts[-1][0], pts[0][1] - pts[-1][1]) > 1e-9:
            pts.append(pts[0])
        polys.append(np.asarray(pts, np.float64))
    return polys


def coverage(polys, lo_x, lo_y, w, h, ss, even_odd=False):
    """Доля пикселя, закрытая контурами: точный сканлайн + суперсэмплинг.

    Для каждого субрядки ищем пересечения рёбер полилиний с этой ординатой,
    складываем их знак в столбцах сетки субпикселей и берём суффиксную сумму:
    winding[i] — сумма направлений пересечений левее i-го сэмпла. Точка внутри,
    когда winding != 0 (или нечётен для evenOdd, как в android:fillType).
    """
    x0 = np.concatenate([p[:-1, 0] for p in polys])
    y0 = np.concatenate([p[:-1, 1] for p in polys])
    x1 = np.concatenate([p[1:, 0] for p in polys])
    y1 = np.concatenate([p[1:, 1] for p in polys])
    keep = (x0 != x1) | (y0 != y1)
    x0, y0, x1, y1 = x0[keep], y0[keep], x1[keep], y1[keep]
    if x0.size == 0:
        return np.zeros((h, w), np.float32)
    dirs = np.where(y1 > y0, 1, -1).astype(np.int32)

    cols = w * ss
    acc = np.zeros((h * ss, cols + 1), np.int32)
    rows = np.arange(h * ss)
    sy = rows // ss + lo_y + (rows % ss + 0.5) / ss
    step = max(1, 2_000_000 // max(1, x0.size))
    for s0 in range(0, sy.size, step):
        yy = sy[s0:s0 + step, None]
        up = (y0[None, :] <= yy) & (yy < y1[None, :])
        dn = (y1[None, :] <= yy) & (yy < y0[None, :])
        hit = up | dn
        if not hit.any():
            continue
        rr, cc = np.nonzero(hit)
        t = (sy[s0 + rr] - y0[cc]) / (y1[cc] - y0[cc])
        cx = x0[cc] + t * (x1[cc] - x0[cc])
        # сколько сэмплов по X лежит правее пересечения: ровно floor(ss*dx - 0.5) + 1
        idx = np.floor((cx - lo_x) * ss - 0.5).astype(np.int64) + 1
        ok = (idx >= 0) & (idx <= cols)
        np.add.at(acc, (s0 + rr[ok], idx[ok]), dirs[cc[ok]])

    # acc[k] — знак пересечения, которое начинает действовать с субсэмпла k,
    # значит winding[i] = сумма acc[0..i]
    winding = np.cumsum(acc, axis=1)[:, :cols]
    inside = (winding != 0) if not even_odd else ((winding & 1) != 0)
    return inside.reshape(h, ss, w, ss).sum(axis=(1, 3), dtype=np.float32) / (ss * ss)


def grad_colors(grad, gx, gy):
    """RGBA-поле градиента по заданным координатам."""
    if grad["type"] == "linear":
        dx, dy = grad["x1"] - grad["x0"], grad["y1"] - grad["y0"]
        ln2 = dx * dx + dy * dy
        t = (np.zeros(gx.shape) if ln2 == 0 else
             ((gx - grad["x0"]) * dx + (gy - grad["y0"]) * dy) / ln2)
    else:
        t = np.hypot(gx - grad["cx"], gy - grad["cy"]) / grad["r"]
    offs = np.array([s[0] for s in grad["stops"]], np.float64)
    t = np.clip(t, offs[0], offs[-1])
    out = np.empty(gx.shape + (4,), np.float64)
    for ch in range(4):
        out[..., ch] = np.interp(t, offs, [s[1][ch] for s in grad["stops"]])
    return out


class View:
    """Отображение локальных координат пути в пиксели растра."""

    def __init__(self, canvas, center, k):
        self.canvas, self.center, self.k = canvas, np.asarray(center, np.float64), k

    def __call__(self, m, pts):
        return (xform(m, np.asarray(pts, np.float64).reshape(-1, 2)) - self.center) * self.k \
               + self.canvas / 2.0


def rasterize(paths, view: View):
    """paths -> RGBA canvas (premultiplied композит слой за слоем)."""
    canvas = view.canvas
    ss = SUPER if canvas <= BIG_FROM else SUPER_BIG
    acc = np.zeros((canvas, canvas, 4), np.float64)
    for path in paths:
        if not path["segs"]:
            continue
        pts = view(path["m"], hull(path["segs"]))
        x0, y0 = pts[:, 0].min(), pts[:, 1].min()
        x1, y1 = pts[:, 0].max(), pts[:, 1].max()
        lo_x, lo_y = max(int(math.floor(x0)) - 1, 0), max(int(math.floor(y0)) - 1, 0)
        hi_x, hi_y = min(int(math.ceil(x1)) + 2, canvas), min(int(math.ceil(y1)) + 2, canvas)
        if hi_x <= lo_x or hi_y <= lo_y:
            continue
        w, h = hi_x - lo_x, hi_y - lo_y
        shifted = [tuple(view(path["m"], np.array(s).reshape(4, 2)).reshape(-1))
                   for s in path["segs"]]
        polys = poly_lines(shifted)
        if not polys:
            continue
        cov = coverage(polys, lo_x, lo_y, w, h, ss, path.get("eo", False))
        if not cov.any():
            continue
        gy, gx = np.mgrid[0:h, 0:w]
        gx = gx + lo_x + 0.5
        gy = gy + lo_y + 0.5
        if path["grad"]:
            g = dict(path["grad"])
            if g["type"] == "linear":
                xy = view(path["m"], [[g["x0"], g["y0"]], [g["x1"], g["y1"]]])
                g["x0"], g["y0"] = xy[0]
                g["x1"], g["y1"] = xy[1]
            else:
                xy = view(path["m"], [[g["cx"], g["cy"]]])
                g["cx"], g["cy"] = xy[0]
                g["r"] = g["r"] * view.k
            colors = grad_colors(g, gx.astype(np.float64), gy.astype(np.float64))
        else:
            colors = np.zeros((h, w, 4), np.float64)
            colors[:] = path["fill"]
        alpha = (cov * colors[..., 3] / 255.0)[..., None]
        sub = acc[lo_y:hi_y, lo_x:hi_x]
        acc[lo_y:hi_y, lo_x:hi_x] = colors * alpha + sub * (1 - alpha)
    out = np.empty((canvas, canvas, 4), np.uint8)
    al = acc[..., 3:4]
    # acc[..., 3] накоплен в единицах 0..255, а acc[..., :3] — уже умножен на
    # долю покрытия, поэтому снимаем premultiply делением на al/255
    out[..., 0:3] = np.clip(np.where(al > 0, acc[..., 0:3] * 255.0 / np.maximum(al, 1e-9), 0), 0, 255)
    out[..., 3] = np.clip(al[..., 0], 0, 255)
    return out


def rounded_mask(canvas, radius=RADIUS):
    """Маска скруглённого квадрата; 1 внутри, 0 снаружи, на крае антиалиасинг."""
    ss = SUPER if canvas <= BIG_FROM else SUPER_BIG
    r = canvas * radius
    half = canvas / 2
    off = (np.arange(ss) + 0.5) / ss - 0.5
    yy, xx = np.mgrid[0:canvas, 0:canvas]
    acc = np.zeros((canvas, canvas), np.float64)
    for oy in off:
        for ox in off:
            dx = np.maximum(np.abs(xx + ox + 0.5 - half) - (half - r), 0)
            dy = np.maximum(np.abs(yy + oy + 0.5 - half) - (half - r), 0)
            acc += np.hypot(dx, dy) <= r
    return acc / (ss * ss)


def circle_mask(canvas):
    ss = SUPER if canvas <= BIG_FROM else SUPER_BIG
    half = canvas / 2
    off = (np.arange(ss) + 0.5) / ss - 0.5
    yy, xx = np.mgrid[0:canvas, 0:canvas]
    acc = np.zeros((canvas, canvas), np.float64)
    for oy in off:
        for ox in off:
            acc += np.hypot(xx + ox + 0.5 - half, yy + oy + 0.5 - half) <= half
    return acc / (ss * ss)


# ------------------------------------------------------ векторные копии

NOTIF_NAMES = ("wing", "blade", "neck")   # что выживает в 24dp статус-баре
NOTIF_SCALE = 0.88                        # в уведомлении нет маски, можно крупнее
MONO_SKIP = ("glow",)                     # дымка в один цвет превратится в пятно
EYE = "eye"


def vector_doc(width, viewport, pivot, scale, extra, body, tint="#FFFFFFFF"):
    vw, vh = viewport
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!--\n" + extra + "-->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'    android:width="{width}"\n    android:height="{width}"\n'
        f'    android:viewportWidth="{vw:g}"\n    android:viewportHeight="{vh:g}"\n'
        f'    android:tint="{tint}">\n\n'
        '    <group\n        android:name="art"\n'
        f'        android:pivotX="{pivot[0]:g}"\n        android:pivotY="{pivot[1]:g}"\n'
        f'        android:scaleX="{scale:g}"\n        android:scaleY="{scale:g}">\n\n'
        + "\n".join(body) + "\n    </group>\n</vector>\n"
    )


def emit_vectors(src: Path, out_dir: Path) -> list[str]:
    """Печатает ic_launcher_monochrome.xml и ic_notification.xml из арта.

    Лаунчер требует, чтобы монослой совпадал с передним планом, а такие копии
    разъезжаются после первой же правки кривых — поэтому их генерирует скрипт,
    единственный источник правды остаётся один. Глаз в монослое вторым цветом
    не подкрасишь, его можно только вырезать: подконтур глаза дописывается в
    предыдущий путь, и тот получает fillType=evenOdd.
    """
    root = ET.parse(src).getroot()
    viewport = (fnum(root, "viewportWidth", 512), fnum(root, "viewportHeight", 512))
    groups = root.findall("group")
    if len(groups) != 1:
        raise SystemExit(f"копии собираются только из одного <group>, а их {len(groups)}")
    grp = groups[0]
    pivot = (fnum(grp, "pivotX"), fnum(grp, "pivotY"))
    scale = fnum(grp, "scaleX", 1) or 1

    items = [n for n in ((a(p, "name") or "", a(p, "pathData") or "")
                         for p in grp.findall("path")) if n[0] and n[1]]
    names = [n for n, _ in items]
    if EYE not in names or not set(NOTIF_NAMES) <= set(names):
        raise SystemExit(f"переднему плану нужны android:name: ждал {NOTIF_NAMES} и {EYE!r}, "
                         f"а есть {names}")

    written = []

    # монослой: всё плоским белым, глаз — дыркой в предыдущем пути
    flat, hole_of = [], {}
    for name, data in items:
        if name in MONO_SKIP:
            continue
        if name == EYE and flat:
            hole_of[flat[-1][0]] = data
            continue
        flat.append([name, data])
    body = []
    for name, data in flat:
        hole = '\n            android:fillType="evenOdd"' if name in hole_of else ""
        body.append(f'        <path\n            android:name="{name}"\n'
                    f'            android:fillColor="#FFFFFFFF"{hole}\n'
                    f'            android:pathData="{data + hole_of.get(name, "")}" />')
    target = out_dir / "drawable" / "ic_launcher_monochrome.xml"
    target.write_text(vector_doc(
        "108dp", viewport, pivot, scale,
        "  СГЕНЕРИРОВАНО tools/make_icons.py из ic_launcher_foreground.xml — руками не править.\n"
        "\n"
        "  Монослой для тематических значков (Android 13+): лаунчер перекрашивает\n"
        "  его одним цветом, поэтому градиентов тут нет и быть не может, а глаз\n"
        "  вырезан из шеи (evenOdd), иначе он просто исчез бы под перекраской.\n",
        body), "utf-8")
    written.append(str(target))

    # уведомление: только три несущих формы, без глазури мелочей
    keep = [d for n, d in items if n in NOTIF_NAMES]
    body = [f'        <path\n            android:name="{n}"\n'
            f'            android:fillColor="#FFFFFFFF"\n'
            f'            android:pathData="{d}" />'
            for n, d in ((n, d) for n, d in items if n in NOTIF_NAMES)]
    target = out_dir / "drawable" / "ic_notification.xml"
    target.write_text(vector_doc(
        "24dp", viewport, pivot, NOTIF_SCALE,
        "  СГЕНЕРИРОВАНО tools/make_icons.py из ic_launcher_foreground.xml — руками не править.\n"
        "\n"
        "  Значок уведомления: в статус-баре 24dp градиенты, свечение и глаз не\n"
        "  читаются, поэтому оставлены три несущих формы — крыло, перо и шея.\n",
        body), "utf-8")
    written.append(str(target))
    return written



def art_view(paths, viewport):
    """(center, k): арт занимает ART_FRACTION холста и центрирован по габариту."""
    pts = [xform(p["m"], hull(p["segs"])) for p in paths if p["segs"]]
    if not pts:
        return (viewport[0] / 2, viewport[1] / 2), 1.0
    pts = np.vstack(pts)
    x0, y0 = pts.min(axis=0)
    x1, y1 = pts.max(axis=0)
    span = max(x1 - x0, y1 - y0) or 1.0
    return ((x0 + x1) / 2, (y0 + y1) / 2), ART_FRACTION * viewport[0] / span


def compose(layers, canvas, viewport, center, k):
    """Слои (фон рисуется на весь холст, арт — через View) -> RGB canvas."""
    bg_view = View(canvas, (viewport[0] / 2, viewport[1] / 2), canvas / viewport[0])
    art_view_obj = View(canvas, center, canvas / viewport[0] * k)
    img = np.zeros((canvas, canvas, 3), np.float64)
    for layer, v in ((layers[0], bg_view), (layers[1], art_view_obj)):
        if not layer:
            continue
        rgba = rasterize(layer, v).astype(np.float64)
        al = rgba[..., 3:4] / 255.0
        img = rgba[..., 0:3] * al + img * (1 - al)
    return np.clip(img, 0, 255)


# ------------------------------------------------------------------ логотип

MASKS = {"rounded": rounded_mask, "circle": circle_mask}

# Слои арта, которых нет в логотипе на прозрачном фоне. glow — мягкий radial
# градиент: под маской лаунчера он даёт блик за спиной гуся, а на прозрачном
# читается как грязный треугольник.
LOGO_DROPPED = ("glow",)

# Что едет в assets/logo: витрина для README, сайта и любого, кому нужна
# картинка, а не vector drawable. 1024 — исходник для масштабирования,
# остальные — типовые размеры, чтобы не переписывать вектор на чужой машине.
LOGO_VARIANTS = (
    # (имя файла, сторона, режим)
    ("goose-mobile-logo-1024.png", 1024, "rounded"),
    ("goose-mobile-logo-512.png", 512, "rounded"),
    ("goose-mobile-logo-256.png", 256, "rounded"),
    ("goose-mobile-logo-1024-full.png", 1024, "full"),
    ("goose-mobile-logo-1024-circle.png", 1024, "circle"),
    ("goose-mark-1024.png", 1024, "mark"),
    ("goose-mark-512.png", 512, "mark"),
)


def drop_named(paths, *names):
    """Пути вектора без слоёв с указанными android:name."""
    return [p for p in paths if p.get("name") not in names]


def render_mark(paths, canvas, viewport, center, k):
    """Только арт, фон прозрачный -> (RGB, альфа долей 0..1)."""
    rgba = rasterize(paths, View(canvas, center, canvas / viewport[0] * k)).astype(np.float64)
    return rgba[..., 0:3], rgba[..., 3] / 255.0


def write_logos(out_dir: Path, bg, goose, viewport, center, k) -> None:
    """PNG-логотипы из тех же векторов, что и значок лаунчера."""
    bare = drop_named(goose, *LOGO_DROPPED)
    for name, canvas, mode in LOGO_VARIANTS:
        if mode == "mark":
            rgb, alpha = render_mark(bare, canvas, viewport, center, k)
        else:
            rgb = compose([bg, goose], canvas, viewport, center, k)
            alpha = (np.ones((canvas, canvas), dtype=np.float64) if mode == "full"
                     else MASKS[mode](canvas))
        save(rgb, alpha, out_dir / name)
        print(f"  {name}  {canvas}px  ({mode})")


def save(rgb, alpha, target: Path):
    """RGB + альфа -> PNG. Альфу принимаем и долей (0..1), и байтом (0..255).

    Маски rounded_mask/circle_mask возвращают долю покрытия 0..1, а в PNG
    альфа хранится байтом. Без пересчёта на диск уходил файл с alpha=1 из 255,
    то есть практически полностью прозрачный: на API 26+ его не было видно,
    потому что лаунчер берёт adaptive icon из XML, а вот на API 24-25, в
    просмотрщике и в любом, кто читает именно PNG, значок оказывался пустым.
    Поэтому пересчёт здесь, а после записи файл читается обратно — пустой PNG
    не проходит.
    """
    target.parent.mkdir(parents=True, exist_ok=True)
    al = np.asarray(alpha, dtype=np.float64)
    if al.ndim == 0:
        al = np.full(rgb.shape[:2], float(al))
    al = np.broadcast_to(al, rgb.shape[:2]).astype(np.float64)
    if al.max() <= 1.0:
        al = al * 255.0
    rgba = np.dstack([rgb, al[:, :, None]])
    Image.fromarray(np.clip(rgba, 0, 255).astype(np.uint8), "RGBA").save(target, optimize=True)
    back = np.asarray(Image.open(target).convert("RGBA"))[..., 3]
    if float((back > 128).mean()) < 0.01:
        raise SystemExit(f"{target}: в PNG почти нет непрозрачных пикселей — альфа записана неверно")


def main() -> None:
    ap = argparse.ArgumentParser()
    res = Path(__file__).resolve().parents[1] / "src/app/src/main/res"
    ap.add_argument("--out", default=str(res), help="каталог res")
    ap.add_argument("--src", default=None, help="каталог drawable (по умолчанию <res>/drawable)")
    ap.add_argument("--preview", default=None, help="сюда положить PNG для контроля глазами")
    ap.add_argument("--preview-scale", type=int, default=4)
    ap.add_argument("--logo", default=None,
                    help="сюда положить PNG-логотипы (плитка, круг, гусь на прозрачном)")
    args = ap.parse_args()

    out = Path(args.out)
    src = Path(args.src) if args.src else out / "drawable"
    pal = Palette(out)
    viewport, goose = parse_vector(src / "ic_launcher_foreground.xml", pal)
    bg_file = src / "ic_launcher_background.xml"
    bviewport, bg = parse_vector(bg_file, pal) if bg_file.exists() else (viewport, [])
    if bviewport != viewport:
        raise SystemExit(f"фон и арт в разных viewport: {bviewport} против {viewport}")

    for path in emit_vectors(src / "ic_launcher_foreground.xml", out):
        print(f"  {Path(path).relative_to(out)}")

    center, k = art_view(goose, viewport)
    print(f"viewport {viewport[0]:g}x{viewport[1]:g}, путей: фон {len(bg)}, "
          f"гусь {len(goose)}, legacy zoom {k:.3f}")

    for name, mask in (("ic_launcher", rounded_mask), ("ic_launcher_round", circle_mask)):
        for dens, size in DENSITIES.items():
            rgb = compose([bg, goose], size, viewport, center, k)
            save(rgb, mask(size), out / f"mipmap-{dens}" / f"{name}.png")
            print(f"  mipmap-{dens}/{name}.png  {size}px")

    if args.logo:
        logo = Path(args.logo)
        print(f"логотипы в {logo}:")
        write_logos(logo, bg, goose, viewport, center, k)

    if args.preview:
        canvas = max(DENSITIES.values()) * args.preview_scale
        rgb = compose([bg, goose], canvas, viewport, center, k)
        prev = Path(args.preview)
        save(rgb, rounded_mask(canvas), prev / "icon_preview.png")
        print(f"превью: {prev / 'icon_preview.png'}  {canvas}px")


if __name__ == "__main__":
    main()