"""Build the optional MeaningLaneTest replay with the app's local ONNX text model.

Run from the repo root. Supply --background with one unrelated passage per line.
To reproduce the caption stress test, supply --coco (the COCO test caption lists,
one list per image in JSON) and --xm (XM3600 captions.jsonl) instead.
Run testDebugUnitTest --tests "*.MeaningLaneTest" after generating the file.
"""
import argparse
import json
import struct
from pathlib import Path

import numpy as np
from replay import Model, PROMPT, passage, quantize

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
MODELS = HERE.parent / "visual-search/models"
OUTPUT = ROOT / "app/build/semantic-scale.bin"
ANCHORS = ["a document", "some text", "a page of a document", "a screenshot", "a file", "a message",
           "एक दस्तावेज़", "कुछ लिखा हुआ", "ek document"]
MAIN = {"paraphrase", "cross_language", "long_natural", "no_answer"}
CHECK = {"hinglish_heldout", "exact", "typos"}


def read(path):
    with path.open(encoding="utf8") as f:
        return [json.loads(line) for line in f if line.strip()]


def corpus():
    # Keep the original page-level benchmark and prompts for comparison with earlier runs.
    rows = []
    for d in read(HERE / "corpus/bench_corpus.jsonl"):
        title = d["name"].rsplit(".", 1)[0].replace("_", " ") if d["type"] == "PDF" else None
        rows.extend((d["id"], title, t.strip()) for t in d["stored"] if len(t.strip()) >= 12)
    cases = read(HERE / "corpus/bench_cases.jsonl")
    queries = [c for c in cases if c["slice"] in MAIN]
    queries.extend(c for c in cases if c["slice"] in CHECK and c["relevant"])
    return rows, queries


def write(rows, queries, background, anchors, vectors, query_vectors):
    rows = rows + [(f"bg{i}", None, text) for i, text in enumerate(background)]
    OUTPUT.parent.mkdir(exist_ok=True)
    with OUTPUT.with_suffix(".tmp").open("wb") as f:
        def string(s):
            b = s.encode("utf8")
            f.write(struct.pack(">I", len(b)))
            f.write(b)

        f.write(struct.pack(">IIII", len(anchors), len(rows), len(background), len(queries)))
        for vector in anchors:
            f.write(vector.astype(">f4").tobytes())
        for (doc, _, text), vector in zip(rows, vectors, strict=True):
            string(doc)
            string(text)
            values, scale = quantize(vector)
            f.write(struct.pack(">f", scale))
            f.write(values.tobytes())
        for case, vector in zip(queries, query_vectors, strict=True):
            string(case["slice"])
            string(case["query"])
            string(" ".join(case["relevant"]))
            f.write(vector.astype(">f4").tobytes())
    OUTPUT.with_suffix(".tmp").replace(OUTPUT)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--background", type=Path)
    parser.add_argument("--coco", type=Path)
    parser.add_argument("--xm", type=Path)
    args = parser.parse_args()
    if args.background:
        texts = args.background.read_text(encoding="utf8").splitlines()
    elif args.coco and args.xm:
        texts = [row[0] for row in json.loads(args.coco.read_text(encoding="utf8"))]
        xm = read(args.xm)
        texts.extend(row[lang]["caption"][0] for lang in ("en", "hi") for row in xm if row[lang]["caption"])
    else:
        parser.error("Provide --background or both --coco and --xm.")
    background = list(dict.fromkeys(t.strip() for t in texts if t.strip()))[:10500]
    if len(background) < 10000:
        parser.error("Need at least 10,000 distinct background passages.")
    rows, queries = corpus()
    model = Model(MODELS / "apk/photo-search", MODELS / "query-rank250k-mixed/tokenizer.json")

    def encode(text):
        return model.run(model.ids(text, 384))

    vectors = (encode(passage(title, text[:3072])) for _, title, text in
               rows + [("", None, t) for t in background])
    write(rows, queries, background, [encode(PROMPT + a) for a in ANCHORS], vectors,
          (encode(PROMPT + c["query"]) for c in queries))
    print(OUTPUT)


if __name__ == "__main__":
    main()
