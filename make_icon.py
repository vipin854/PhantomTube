import glob, os
from PIL import Image, ImageOps

src = None
for cand in ["icon_tmp.png", "icon_tmp-1.png"] + sorted(glob.glob("icon_tmp*.png")):
    if os.path.exists(cand):
        src = cand
        break

if src:
    img = ImageOps.exif_transpose(Image.open(src)).convert("RGBA")
else:
    import pillow_heif
    pillow_heif.register_heif_opener()
    img = ImageOps.exif_transpose(Image.open("icon_src.heif")).convert("RGBA")

for p in glob.glob("app/src/main/res/drawable*/ic_launcher*") + glob.glob("app/src/main/res/mipmap*/ic_launcher*"):
    os.remove(p)

os.makedirs("app/src/main/res/drawable", exist_ok=True)
w, h = img.size
s = min(w, h)
left = (w - s) // 2
top = max(0, (h - s) // 5)
img = img.crop((left, top, left + s, top + s)).resize((512, 512), Image.LANCZOS)
img.save("app/src/main/res/drawable/ic_launcher.png", "PNG")
print("ICON READY:", img.size)
