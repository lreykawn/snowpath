#!/usr/bin/env python3
"""生成 legacy 启动图标 PNG（API 26 以下用不到自适应图标，但桌面/旧启动器会取 PNG）。

矢量真源在 app/src/main/res/drawable/ic_launcher_{background,foreground}.xml；
这里只负责把同一套几何光栅化成各密度位图，形状按 Android 的老规矩自带
（方形 22% 圆角 / 圆形两版），因为 PNG 没有遮罩可以依赖。

    python3 tools/mk-icon.py
"""

import io
import os

import cairosvg
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(HERE, "..", "app", "src", "main", "res")

DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}

# 与 drawable/*.xml 保持一致；改一处必须改两处，所以数值只写在这里一份，
# 由下面的 body() 同时供两种形状使用。
INK = "#EDEAE2"
DOT = "#7FA3B5"
WARM = "#C0784E"
TOP = "#263A46"
BOTTOM = "#15222A"


def body() -> str:
    return f"""
  <path d="M32,32m-2.4,0a2.4,2.4 0,1 1,4.8 0a2.4,2.4 0,1 1,-4.8 0" fill="{DOT}" opacity="0.85"/>
  <path d="M42,32m-2.4,0a2.4,2.4 0,1 1,4.8 0a2.4,2.4 0,1 1,-4.8 0" fill="{DOT}" opacity="0.85"/>
  <path d="M52,32m-2.4,0a2.4,2.4 0,1 1,4.8 0a2.4,2.4 0,1 1,-4.8 0" fill="{DOT}" opacity="0.85"/>
  <path d="M33,58 L40,65 L33,72" fill="none" stroke="{DOT}" stroke-width="2.4"
        stroke-linecap="round" stroke-linejoin="round"/>
  <path d="M47,56 L52.5,74 L58,60.5 L63.5,74 L69,56" fill="none" stroke="{INK}"
        stroke-width="3.6" stroke-linecap="butt" stroke-linejoin="miter"/>
  <path d="M71.5,56h3.6v18h-3.6z" fill="{WARM}"/>
"""


def svg(round_shape: bool) -> str:
    if round_shape:
        clip = '<circle cx="54" cy="54" r="54"/>'
    else:
        clip = '<rect x="0" y="0" width="108" height="108" rx="24" ry="24"/>'
    return f"""<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="0 0 108 108">
  <defs>
    <linearGradient id="bg" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="{TOP}"/>
      <stop offset="1" stop-color="{BOTTOM}"/>
    </linearGradient>
    <clipPath id="shape">{clip}</clipPath>
  </defs>
  <g clip-path="url(#shape)">
    <rect width="108" height="108" fill="url(#bg)"/>
    {body()}
  </g>
</svg>
"""


def main():
    for name, px in DENSITIES.items():
        out_dir = os.path.join(RES, "mipmap-" + name)
        os.makedirs(out_dir, exist_ok=True)
        for fname, rnd in (("ic_launcher.png", False), ("ic_launcher_round.png", True)):
            data = cairosvg.svg2png(
                bytestring=svg(rnd).encode(), output_width=px, output_height=px
            )
            path = os.path.join(out_dir, fname)
            with open(path, "wb") as f:
                f.write(data)
            print("%-52s %s" % (os.path.relpath(path, RES), Image.open(io.BytesIO(data)).size))


if __name__ == "__main__":
    main()
