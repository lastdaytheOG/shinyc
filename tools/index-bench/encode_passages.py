"""Local CPU inference for IndexScaleBenchmarkTest on Windows, outside Android Studio's JVM."""
import struct
import sys
from pathlib import Path

tools = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(tools / "search-bench"))
from replay import Model, passage

models = tools / "visual-search/models"
model = Model(models / "apk/photo-search", models / "query-rank250k-mixed/tokenizer.json", threads=4)
while header := sys.stdin.buffer.read(4):
    length, = struct.unpack(">I", header)
    text = sys.stdin.buffer.read(length).decode("utf8")
    vector = model.run(model.ids(passage(None, text[:3072]), 384))
    sys.stdout.buffer.write(vector.astype(">f4").tobytes())
    sys.stdout.buffer.flush()
