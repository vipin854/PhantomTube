import glob, os
from PIL import Image

img = Image.open("icon_tmp.png").convert("RGBA")
canvas = Image.new("RGBA", (512, 512), (0, 0, 0, 0))
img.thumbnail((480, 480), Image.LANCZOS)
x = (512 - img.width) // 2
y = (512 - img.height) // 2
canvas.paste(img, (x, y), img)

for p in glob.glob("app/src/main/res/drawable*/ic_launcher*") + glob.glob("app/src/main/res/mipmap*/ic_launcher*"):
    os.remove(p)

os.makedirs("app/src/main/res/drawable", exist_ok=True)
canvas.save("app/src/main/res/drawable/ic_launcher.png", "PNG")
print("SVG ICON READY:", canvas.size)
