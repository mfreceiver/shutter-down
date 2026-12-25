# SPDX-License-Identifier: GPL-3.0-only

"""Measure the delivered wallpapers and print the Markdown tables for README.md."""

from bisect import bisect_right
from collections import Counter
from itertools import accumulate
from pathlib import Path
from struct import iter_unpack

from PIL import Image


DIRECTORY = Path(__file__).resolve().parent
SIZE = (1080, 2400)
TEXT_COLOR = (223, 228, 225)  # #DFE4E1


def linearize(value):
    srgb = value / 255
    if srgb <= 0.04045:
        return srgb / 12.92
    return ((srgb + 0.055) / 1.055) ** 2.4


LINEAR = tuple(linearize(value) for value in range(256))


def luminance(rgb):
    red, green, blue = rgb
    return 0.2126 * LINEAR[red] + 0.7152 * LINEAR[green] + 0.0722 * LINEAR[blue]


def contrast(a, b):
    return (max(a, b) + 0.05) / (min(a, b) + 0.05)


def percentile(levels, cumulative_counts, fraction):
    """Linearly interpolate between adjacent ranks in the full pixel sample."""
    last_rank = cumulative_counts[-1] - 1
    rank = fraction * last_rank
    lower_rank = int(rank)
    lower = levels[bisect_right(cumulative_counts, lower_rank)]
    upper = levels[bisect_right(cumulative_counts, min(lower_rank + 1, last_rank))]
    return lower + (upper - lower) * (rank - lower_rank)


def measure(theme):
    path = DIRECTORY / f"wallpaper_{theme}.png"
    with Image.open(path) as image:
        if (
            (image.format, image.mode, image.size) != ("PNG", "RGB", SIZE)
            or "transparency" in image.info
        ):
            raise ValueError(f"{path.name} must be an opaque RGB PNG of size {SIZE}")
        width, height = image.size
        total = width * height
        pixels = Counter(iter_unpack("BBB", image.tobytes()))
        levels, counts = zip(*sorted((luminance(rgb), count) for rgb, count in pixels.items()))
        cumulative_counts = list(accumulate(counts))

        print(f"### `{path.name}`")
        print(f"\n{width}×{height}，RGB PNG，{path.stat().st_size:,} 字节。")
        print("\n| 通道 | 最小 | 最大 | 均值 |\n| --- | ---: | ---: | ---: |")
        histogram = image.histogram()
        for index, channel in enumerate("RGB"):
            bins = histogram[256 * index : 256 * (index + 1)]
            used = [value for value, count in enumerate(bins) if count]
            mean = sum(value * count for value, count in enumerate(bins)) / total
            print(f"| {channel} | {used[0]} | {used[-1]} | {mean:.3f} |")

        print("\n| 最小亮度 | 最大亮度 | 平均亮度 | P1 | P50 | P99 |")
        print("| ---: | ---: | ---: | ---: | ---: | ---: |")
        low, high = levels[0], levels[-1]
        mean = sum(level * count for level, count in zip(levels, counts)) / total
        quantiles = [percentile(levels, cumulative_counts, q) for q in (0.01, 0.50, 0.99)]
        values = (low, high, mean, *quantiles)
        print("| " + " | ".join(f"{value:.6f}" for value in values) + " |")

        span = contrast(low, high)
        print(f"\n- 最暗像素与最亮像素的对比度为 **{span:.4f}:1**。")
        passes = span <= 1.6
        if theme == "dark":
            text_contrast = contrast(luminance(TEXT_COLOR), high)
            print(f"- `#DFE4E1` 与最亮像素的对比度为 **{text_contrast:.4f}:1**。")
            passes = text_contrast >= 7

        print("\n**9×20 网格中心点（sRGB 十六进制）**\n")
        print("| 行 \\ 列 | " + " | ".join(map(str, range(1, 10))) + " |")
        print("| ---: |" + " --- |" * 9)
        for row in range(20):
            y = (2 * row + 1) * height // (2 * 20)
            colors = []
            for column in range(9):
                x = (2 * column + 1) * width // (2 * 9)
                red, green, blue = image.getpixel((x, y))
                colors.append(f"`#{red:02X}{green:02X}{blue:02X}`")
            print(f"| {row + 1} | " + " | ".join(colors) + " |")
        print()
        return passes


if __name__ == "__main__":
    light_passes = measure("light")
    dark_passes = measure("dark")
    raise SystemExit(0 if light_passes and dark_passes else 1)
