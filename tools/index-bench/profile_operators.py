"""Summarize the 12 equal-sized ONNX calls from the opt-in JVM operator profile."""
import argparse
import collections
import json
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("trace", type=Path)
    args = parser.parse_args()
    events = json.loads(args.trace.read_text(encoding="utf-8"))
    calls = sorted(e["ts"] for e in events if e["name"] == "model_run")
    if len(calls) != 12:
        raise ValueError("Expected 12 runs from IndexScaleBenchmarkTest.profileOperators")
    totals, projections = collections.Counter(), collections.Counter()
    for event in events:
        if event["cat"] != "Node" or event["ts"] < calls[2]:
            continue
        op = event["args"]["op_name"]
        totals[op] += event["dur"]
        if op in ("MatMulNBits", "SharedQ4", "SharedQ4Gate"):
            projections[event["name"].split("/")[-2]] += event["dur"]
    for label, section in (("Operators", totals), ("Quantized projections", projections)):
        print(label, "(percent of total profiled node time after two warm-ups)")
        for name, elapsed in section.most_common(12):
            print(f"{name:32} {100*elapsed/sum(totals.values()):6.2f}%")


if __name__ == "__main__":
    main()
