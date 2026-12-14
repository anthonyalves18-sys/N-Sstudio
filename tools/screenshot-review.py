"""Publish small test-fixture previews in the CI log for phone-only reviews."""
import base64, io, pathlib, textwrap
from PIL import Image
files = sorted(pathlib.Path("app/snapshots").glob("*.png"))
assert files
for file in files:
    # Full-resolution images stay in the artifact. Keep Actions logs reviewable.
    if not file.stem.startswith(("real-", "producer-", "10-editor", "11-engineer", "12-engineer", "02-cover")):
        continue
    image = Image.open(file).convert("RGB")
    image.thumbnail((1152,1200))
    stream = io.BytesIO()
    image.save(stream, "JPEG", quality=88)
    for chunk in textwrap.wrap(base64.b64encode(stream.getvalue()).decode(),2000):
        print("PREVIEW",file.stem,chunk)
