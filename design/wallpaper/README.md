# ShutterDown 浅色与深色壁纸

以下 PNG 和测量数据保留为设计参考。应用在 `GlassStyle.kt` 中直接绘制三色渐变、主题罩层与光斑，原图测量结果不代表实际渲染结果。

每张图用三个宽而柔的色场在青绿、灰蓝与暖灰之间过渡，让 28 dp 背景模糊后仍能采到色相变化。浅色版采用雾青、浅灰蓝和浅暖灰，深色版把这三种色相移到接近的暗调。两张图的网格采样都呈连续过渡，四角未见孤立亮斑。

两张原图由 Codex 内置 OpenAI 生图工具 `image_gen` 分别生成，工具未返回底层模型名。浅色原图为 840×1871，深色原图为 841×1870。两张原图均通过 Pillow 按 9:20 居中裁切，以 Lanczos 缩放到 1080×2400 并保存为 RGB PNG。

<details>
<summary>生图提示词</summary>

**浅色**

> Generate only the image for a 1080×2400 vertical 9:20 light Android app wallpaper, full bleed, a minimal airy matte color field behind blurred liquid-glass interface elements. Keep all pixels at virtually the same middle-high lightness, approximately RGB 192–220 per channel, sRGB relative luminance around 0.55–0.66, no white or dark accents. Make visual separation almost entirely by hue. On a very gentle overall pale warm gray to pale gray-blue gradient, blend exactly three extremely broad, overlapping, soft radial washes: desaturated mint-teal in upper left, gray-blue across the middle/right, warm gray in the lower half. Keep each wash larger than half of the width, visible as a gentle hue shift, never a luminous highlight. The final raw PNG needs brightest to darkest pixel WCAG contrast at most 1.6:1. Refined understated contemporary OS wallpaper. Totally smooth, low chroma, color gradient only; no text, icons, shapes with contours, objects, horizon, shadows, white hot spots, sharp edges, noise, grain, banding or texture.

**深色**

> Generate a very tall 9:20 full-bleed dark Android app wallpaper, matte smooth minimal OS atmospheric color field for liquid glass, use a near-uniform dark mid-charcoal tonality from edge to edge and make the washes visible through hue rather than luminance. STRICT palette anchors #263635, #213A35, #293544, #393430. Every pixel must stay in low-key shadow tones roughly RGB 25–65 across channels, so pale UI type #DFE4E1 has at least 7:1 WCAG contrast everywhere. Gentle overall dark slate-green cast plus exactly three huge overlapping soft radial washes centered away from the extreme corners: muted dark teal in the upper left, muted dark slate-blue across the middle right, and muted charcoal warm gray in the lower left. All broad faint wells of color, no vignette or dark falloff, no black, no bright glow. Entire surface is clean glass-smooth gradients, no visible borders, shapes, objects, typography, texture, noise, grain, sharp edges, saturated colors, bright pixels or white. Show only the wallpaper art.

</details>

## 实测

在仓库根目录运行 `python3 design/wallpaper/measure.py`，需主机 Python 环境已安装 Pillow。脚本逐像素按 WCAG 2.2 计算 sRGB 相对亮度与对比度，对分位数的相邻像素排序值按秩线性插值。网格按从上到下、从左到右排列，首个采样坐标为 `(60, 60)`，间隔 120 像素。任一门槛未达标时脚本退出码为 1。[WCAG 对比度公式](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html)

### `wallpaper_light.png`

1080×2400，RGB PNG，1,258,698 字节。

| 通道 | 最小 | 最大 | 均值 |
| --- | ---: | ---: | ---: |
| R | 174 | 204 | 188.761 |
| G | 194 | 212 | 199.716 |
| B | 195 | 217 | 205.989 |

| 最小亮度 | 最大亮度 | 平均亮度 | P1 | P50 | P99 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 0.529400 | 0.610082 | 0.564742 | 0.539480 | 0.563946 | 0.596829 |

- 最暗像素与最亮像素的对比度为 **1.1393:1**。

**9×20 网格中心点（sRGB 十六进制）**

| 行 \ 列 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
| ---: | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `#B0D1CD` | `#B0D0CD` | `#B2CFCD` | `#B5CFD0` | `#B5CFCE` | `#B4CCCF` | `#B5CCCE` | `#B5CAD0` | `#B6C9D2` |
| 2 | `#B0D1CC` | `#B1D0CD` | `#B0CECB` | `#B4CFCF` | `#B3CDCF` | `#B5CCD0` | `#B4C9D0` | `#B4C8D1` | `#B5C6D1` |
| 3 | `#B1D2CE` | `#B2D1CC` | `#B0CFCD` | `#B4CFD0` | `#B5CDD0` | `#B4CAD0` | `#B5C9D1` | `#B7C8D3` | `#B7C7D4` |
| 4 | `#B1D1CC` | `#B2D0CE` | `#B2CFCE` | `#B4CCCF` | `#B5CBD1` | `#B5C9D1` | `#B5C7D3` | `#B7C7D4` | `#B6C5D5` |
| 5 | `#B1D0CD` | `#B2D0CE` | `#B3CDCE` | `#B6CCD2` | `#B5CBD3` | `#B5C8D3` | `#B6C6D4` | `#B6C6D5` | `#B6C3D4` |
| 6 | `#B3CFCE` | `#B3CDCD` | `#B2CBCF` | `#B5CAD3` | `#B5C9D3` | `#B7C8D5` | `#B8C6D5` | `#B6C6D5` | `#B8C3D4` |
| 7 | `#B4CECD` | `#B4CCCD` | `#B4CBD0` | `#B4C8D0` | `#B5C7D2` | `#B6C6D4` | `#B7C5D5` | `#B8C5D6` | `#B8C5D5` |
| 8 | `#B6CCCF` | `#B6CBCE` | `#B7CACF` | `#B7C8D2` | `#B7C6D3` | `#B7C4D4` | `#B8C5D6` | `#B7C4D5` | `#B8C4D5` |
| 9 | `#B7CBCD` | `#B9CAD0` | `#B8C7CF` | `#BAC7D1` | `#BBC6D2` | `#BAC6D4` | `#B9C5D4` | `#B9C4D5` | `#B8C3D5` |
| 10 | `#BBC9CE` | `#BAC8CE` | `#BBC8D1` | `#BAC5D0` | `#BBC5D1` | `#BBC4D2` | `#BAC5D3` | `#BAC5D4` | `#BAC5D5` |
| 11 | `#BEC8CC` | `#BEC8CD` | `#BEC7CF` | `#BDC7D0` | `#BEC7D1` | `#BCC4D0` | `#BBC4D1` | `#BAC4D2` | `#BAC4D2` |
| 12 | `#C0C8CC` | `#C1C8CD` | `#C0C6CD` | `#C1C6CF` | `#BFC6CF` | `#BEC4CF` | `#BFC5D1` | `#BDC4D2` | `#BDC4D1` |
| 13 | `#C3C8CA` | `#C3C7CD` | `#C1C5CA` | `#C1C5CD` | `#BFC5CD` | `#C1C6CE` | `#C0C6D1` | `#BEC4D0` | `#BFC5D0` |
| 14 | `#C5C7CB` | `#C4C7CA` | `#C3C5CB` | `#C4C6CD` | `#C3C5CC` | `#C2C6CD` | `#C1C5CF` | `#C0C4CF` | `#C0C5D0` |
| 15 | `#C8C8C9` | `#C7C7CA` | `#C3C5CA` | `#C4C5CA` | `#C6C6CD` | `#C4C6CC` | `#C2C5CD` | `#C2C6CE` | `#C1C6D0` |
| 16 | `#C8C7C9` | `#C7C7C9` | `#C8C7CA` | `#C7C6CA` | `#C4C5C9` | `#C4C4CA` | `#C4C4CB` | `#C3C5CA` | `#C2C5CC` |
| 17 | `#C9C8C8` | `#C9C7C9` | `#C7C5C7` | `#C8C7C9` | `#C7C6C9` | `#C6C5CA` | `#C5C5C9` | `#C5C6CB` | `#C5C6CC` |
| 18 | `#C9C7C7` | `#C9C7C8` | `#C8C5C6` | `#C8C5C8` | `#C8C5C8` | `#C8C6C9` | `#C7C5C9` | `#C5C5CA` | `#C7C7CC` |
| 19 | `#C9C7C7` | `#CAC6C7` | `#C9C6C7` | `#C9C7C8` | `#C8C4C7` | `#C9C5C8` | `#C7C5C8` | `#C7C5C9` | `#C8C6C9` |
| 20 | `#CCC7C7` | `#CBC7C7` | `#CAC5C6` | `#CAC6C6` | `#CAC6C7` | `#CAC6C7` | `#C9C4C7` | `#C7C5C6` | `#C8C6C7` |

### `wallpaper_dark.png`

1080×2400，RGB PNG，1,382,958 字节。

| 通道 | 最小 | 最大 | 均值 |
| --- | ---: | ---: | ---: |
| R | 34 | 65 | 46.026 |
| G | 53 | 76 | 62.594 |
| B | 54 | 84 | 66.471 |

| 最小亮度 | 最大亮度 | 平均亮度 | P1 | P50 | P99 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 0.032059 | 0.061082 | 0.045243 | 0.035850 | 0.045232 | 0.056261 |

- 最暗像素与最亮像素的对比度为 **1.3537:1**。
- `#DFE4E1` 与最亮像素的对比度为 **7.3469:1**。

**9×20 网格中心点（sRGB 十六进制）**

| 行 \ 列 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
| ---: | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `#254340` | `#274541` | `#274241` | `#26413F` | `#263F3D` | `#283E3D` | `#293C3C` | `#283A3B` | `#273838` |
| 2 | `#264743` | `#284945` | `#264543` | `#264542` | `#264241` | `#283F3F` | `#273D3C` | `#273A3C` | `#293A3B` |
| 3 | `#274845` | `#284946` | `#264744` | `#254542` | `#264140` | `#26403F` | `#273D3D` | `#273A3D` | `#29393C` |
| 4 | `#274945` | `#274945` | `#264746` | `#264543` | `#274342` | `#263F3F` | `#273D3E` | `#283B3E` | `#283A3F` |
| 5 | `#264945` | `#254846` | `#254743` | `#284642` | `#274444` | `#274041` | `#283D41` | `#293C43` | `#283941` |
| 6 | `#284644` | `#264643` | `#264543` | `#264343` | `#284244` | `#293F43` | `#293E46` | `#283B45` | `#293B46` |
| 7 | `#274441` | `#274242` | `#274243` | `#284144` | `#294246` | `#293F46` | `#2B3E48` | `#2B3C4A` | `#2A3C48` |
| 8 | `#27403F` | `#274041` | `#284043` | `#283F46` | `#2A3F47` | `#2B3E4A` | `#2C3E4C` | `#2E3F4E` | `#2C3D4D` |
| 9 | `#283E3D` | `#2A3F41` | `#2B4045` | `#2A3E47` | `#2D404C` | `#2E3F4D` | `#2D3F4E` | `#2C3E4F` | `#2C3E4F` |
| 10 | `#2C3C3D` | `#2C3C3F` | `#2C3D43` | `#2C3D48` | `#2E3F4C` | `#2E3F4F` | `#2E4150` | `#2F4151` | `#2F4052` |
| 11 | `#2F3B3D` | `#2F3B40` | `#2E3C44` | `#2D3C47` | `#2F3F4C` | `#304150` | `#2F4151` | `#304152` | `#2D3F50` |
| 12 | `#323B3C` | `#323B3E` | `#313D42` | `#303D47` | `#303F4C` | `#2E3F4E` | `#2F4151` | `#2F4151` | `#2E4050` |
| 13 | `#363B3B` | `#353B3D` | `#333B3F` | `#333D45` | `#333F48` | `#31414C` | `#2F404E` | `#2F3F4F` | `#2D3E4D` |
| 14 | `#393C3B` | `#383C3B` | `#373C3F` | `#363E42` | `#333D45` | `#323D47` | `#303F4A` | `#2D3F4D` | `#2D3D4C` |
| 15 | `#3C3C3A` | `#3C3D3B` | `#3B3D3D` | `#383E3F` | `#363E41` | `#323D44` | `#303C46` | `#2C3C48` | `#2C3D49` |
| 16 | `#3E3C3A` | `#3E3E3B` | `#3D3E3C` | `#383C3B` | `#383F41` | `#333D42` | `#2F3C43` | `#2D3C44` | `#2A3B45` |
| 17 | `#3E3D3A` | `#3F3D3B` | `#3E3D3C` | `#3C3D3B` | `#363C3D` | `#343D3E` | `#313D40` | `#2D3B40` | `#2B3B42` |
| 18 | `#3E3E3A` | `#403E3A` | `#3D3D3B` | `#393D3B` | `#363C3D` | `#333C3D` | `#313C3E` | `#2D3B3F` | `#2B3B3E` |
| 19 | `#3F3D3A` | `#3E3D3A` | `#3C3D3B` | `#3B3D3B` | `#373D3B` | `#323B39` | `#2F3A3D` | `#2C3B3B` | `#2A3A3B` |
| 20 | `#3C3E3A` | `#3E3F3D` | `#3A3C3A` | `#393C3B` | `#373C3C` | `#323B3A` | `#2F3B3B` | `#2D3A3B` | `#293839` |

