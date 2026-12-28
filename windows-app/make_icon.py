"""Generate a crisp dark/violet DropDL icon (.ico) using Pillow."""
from pathlib import Path
from PIL import Image, ImageDraw

out = Path(__file__).parent / "dropdl.ico"
size = 256
img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
draw = ImageDraw.Draw(img)

# Rounded square dark background
draw.rounded_rectangle([12, 12, size - 12, size - 12], radius=56, fill="#0D1018", outline="#7C5CFF", width=8)
# Violet inner glow circle
draw.ellipse([54, 48, size - 54, size - 60], fill="#1C1736")
# Download arrow shaft
draw.rounded_rectangle([110, 68, 146, 152], radius=14, fill="#22D3EE")
# Arrow head
draw.polygon([(78, 134), (178, 134), (128, 188)], fill="#7C5CFF")
# Base bar
draw.rounded_rectangle([76, 198, 180, 214], radius=8, fill="#22D3EE")

img.save(out, format="ICO", sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
print(f"Created {out}")
