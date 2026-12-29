#!/usr/bin/env python3
"""生成 Windows 应用图标 app.ico（深蓝圆角底 + 白色分叉符号）。

图标本身是二进制文件，不入库；由 build.sh 在构建前生成，保证跨平台可复现。
依赖：pip install pillow
"""
from pathlib import Path

from PIL import Image, ImageDraw

S = 1024
OUT = Path(__file__).resolve().parent.parent / "src" / "FastGithub.App" / "app.ico"


def main() -> None:
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # 圆角底板：深海军蓝
    d.rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.16), fill=(0x0B, 0x1B, 0x33, 255))

    white = (255, 255, 255, 255)
    lw = int(S * 0.055)

    def dot(cx: float, cy: float, rad: float) -> None:
        d.ellipse([cx - rad, cy - rad, cx + rad, cy + rad], fill=white)

    x_trunk = S * 0.34
    y_top, y_bottom, y_mid = S * 0.28, S * 0.72, S * 0.50
    x_right = S * 0.68
    rad = S * 0.072

    # 主干 + 分支（git 分叉符号）
    d.line([(x_trunk, y_top), (x_trunk, y_bottom)], fill=white, width=lw)
    d.line([(x_trunk, y_mid), (x_right, y_mid)], fill=white, width=lw)
    dot(x_trunk, y_top, rad)
    dot(x_trunk, y_bottom, rad)
    dot(x_right, y_mid, rad)

    sizes = [16, 24, 32, 48, 64, 128, 256]
    frames = [img.resize((s, s), Image.LANCZOS) for s in sizes]
    frames[-1].save(OUT, format="ICO", sizes=[(s, s) for s in sizes])
    print(f"已生成 {OUT}")


if __name__ == "__main__":
    main()
