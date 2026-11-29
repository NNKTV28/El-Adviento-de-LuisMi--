"""
Replaces the day covers with the owner's own photos.

Reads fotos_luismi/luismi_dia_N.jpg (N = day, 1..25), crops each to a square that keeps the
upper part of portraits (where the face is), and writes it as the app's dayNN.jpg cover.
Run it after tools/download_songs.py, which writes the album covers.

Usage:  python tools/apply_photos.py [--photos fotos_luismi]
"""
import argparse
import re
from pathlib import Path

from PIL import Image, ImageOps

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "composeApp" / "src" / "commonMain" / "composeResources" / "files" / "songs"
SIZE = 800
# Per-day crop centre where the default cuts badly. Day 3 has "LUIS MIGUEL" lettering at the
# bottom, so its crop starts at the top. Day 9 is a gallery screenshot with a "9/12" counter in
# the top 100 px, so its crop starts lower.
CENTERING = {3: (0.5, 0.0), 9: (0.5, 0.65)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--photos", default=str(ROOT / "fotos_luismi"))
    args = ap.parse_args()

    photos = {}
    for f in Path(args.photos).glob("*.jpg"):
        m = re.search(r"dia_(\d+)", f.name)
        if m:
            photos[int(m.group(1))] = f
    missing = [d for d in range(1, 26) if d not in photos]
    if missing:
        raise SystemExit(f"no photo for days {missing}")

    for day in range(1, 26):
        im = ImageOps.exif_transpose(Image.open(photos[day])).convert("RGB")
        # Portraits: keep the top part, where the face is; landscapes: keep the centre.
        centering = CENTERING.get(day) or ((0.5, 0.2) if im.height > im.width else (0.5, 0.5))
        ImageOps.fit(im, (SIZE, SIZE), Image.LANCZOS, centering=centering).save(
            OUT / f"day{day:02d}.jpg", quality=88, optimize=True, progressive=True)
        print(f"day {day:02d} <- {photos[day].name}")


if __name__ == "__main__":
    main()
