#!/usr/bin/env python3
"""生成手表应用图标：DeepSeek 蓝圆底 + 白色 DS"""
from PIL import Image, ImageDraw, ImageFont

S = 192
img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
d = ImageDraw.Draw(img)

# 蓝色圆底
d.ellipse([6, 6, S - 6, S - 6], fill=(77, 107, 254, 255))
# 高光弧
d.arc([26, 26, S - 26, S - 26], start=200, end=320, fill=(150, 170, 255, 160), width=10)

font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 86)
text = "DS"
bbox = d.textbbox((0, 0), text, font=font)
w, h = bbox[2] - bbox[0], bbox[3] - bbox[1]
d.text(((S - w) / 2 - bbox[0], (S - h) / 2 - bbox[1]), text,
       font=font, fill=(255, 255, 255, 255))

img.save("/AI/手表/app/res/drawable/ic.png")
print("icon ok")
