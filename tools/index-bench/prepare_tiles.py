"""Build an optional query graph with exact block-32 Q4 panels. Originals stay untouched."""
import argparse
import hashlib
import shutil
import urllib.request
from pathlib import Path

import onnx

ROOT = Path(__file__).resolve().parents[2]
MODEL = ROOT / "tools/visual-search/models/apk/photo-search"
OUT = ROOT / "app/build/shared-q4"
HEADERS = {
    "onnxruntime_c_api.h": "43d584f596ef66820421317df32a79a95fc1d39ee46cb3971a870c08d8ba4baa",
    "onnxruntime_ep_c_api.h": "b64036772115dbc6f06a900487ce22d34e862100db03e2ad62210758e27a19b2",
    "onnxruntime_error_code.h": "5ce3b054e798eced8d14f5b86e98692fd33470463f96194ce0700a2d53dd8721",
}


def headers():
    dest = ROOT / "build/ort-native"
    dest.mkdir(parents=True, exist_ok=True)
    url = "https://raw.githubusercontent.com/microsoft/onnxruntime/v1.31.0/include/onnxruntime/core/session/"
    for name, expected in HEADERS.items():
        path = dest / name
        data = path.read_bytes() if path.exists() else urllib.request.urlopen(url + name, timeout=30).read()
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError(f"ORT header checksum failed for {name}")
        if not path.exists():
            path.write_bytes(data)


def reduce_copies(graph, weights):
    producers = {y: node for node in graph.node for y in node.output}
    shapes = {v.name: v.type.tensor_type.shape.dim for v in graph.value_info}
    inputs = [x for node in graph.node for x in node.input]
    gates, keys = [], 0
    for node in graph.node:
        if node.name.endswith("/gate_up_proj/Split"):
            gate = producers[node.input[0]]
            if (node.op_type != "Split" or len(node.output) != 2 or gate.op_type != "SharedQ4"
                    or inputs.count(node.input[0]) != 1 or {a.name: a.i for a in node.attribute} != {"axis": -1}
                    or onnx.numpy_helper.to_array(weights[node.input[1]]).tolist() != [2048, 2048]
                    or {a.name: a.i for a in gate.attribute}["N"] != 4096):
                raise ValueError("Unexpected gate layout")
            gate.op_type = "SharedQ4Gate"
            gate.output[:] = node.output
            gates.append(node)
        elif node.name.endswith("/attn/MatMul_qk"):
            # Keep the head dimension contiguous. Pass K transposed to the
            # matrix kernel instead of explicitly copying each scalar.
            key = producers[node.input[1]]
            if (node.op_type != "MatMul" or node.domain or node.attribute or key.op_type != "Transpose"
                    or inputs.count(node.input[1]) != 1 or list(key.attribute[0].ints) != [0, 2, 3, 1]):
                raise ValueError("Unexpected attention layout")
            dims = shapes[node.input[1]]
            depth = dims[2].dim_value
            if depth not in (256, 512):
                raise ValueError("Unexpected head dimension")
            dims[2].CopyFrom(dims[3])
            dims[3].dim_value = depth
            key.attribute[0].ints[:] = [0, 2, 1, 3]
            node.domain, node.op_type = "com.microsoft", "FusedMatMul"
            node.attribute.append(onnx.helper.make_attribute("transB", 1))
            keys += 1
    if len(gates) != 24 or keys != 24:
        raise ValueError("Unexpected layer count")
    obsolete = {n.input[0] for n in gates}
    constants = {n.input[1] for n in gates}
    for node in gates:
        graph.node.remove(node)
    used = {x for node in graph.node for x in node.input}
    for name in constants - used:
        graph.initializer.remove(weights[name])
        obsolete.add(name)
    for value in list(graph.value_info):
        if value.name in obsolete:
            graph.value_info.remove(value)


def prepare(scope):
    graph = onnx.load(MODEL / "query.onnx", load_external_data=False)
    weights = {x.name: x for x in graph.graph.initializer}
    count = elements = 0
    for node in graph.graph.node:
        if node.op_type != "MatMulNBits" or node.domain != "com.microsoft":
            continue
        if scope == "mlp" and "/mlp/" not in node.name:
            continue
        attrs = {a.name: a.i for a in node.attribute}
        k, n = attrs["K"], attrs["N"]
        if attrs != dict(K=k, N=n, bits=4, block_size=32) or len(node.input) != 4 or k % 64 or n % 16:
            raise ValueError(f"Unsupported variant at {node.name}")
        expected = [(2, [n, k // 32, 16]), (1, [n, k // 32]), (2, [n, k // 64])]
        if [(weights[t].data_type, list(weights[t].dims)) for t in node.input[1:]] != expected:
            raise ValueError(f"Unsupported layout at {node.name}")
        node.domain = "com.amar.vault"
        node.op_type = "SharedQ4"
        count += 1
        elements += k * n
    if count != {"all": 146, "mlp": 48}[scope]:
        raise ValueError("Unexpected model graph")
    if scope == "all":
        reduce_copies(graph.graph, weights)
    graph.opset_import.append(onnx.helper.make_opsetid("com.amar.vault", 1))
    OUT.mkdir(parents=True, exist_ok=True)
    onnx.save(graph, OUT / f"{scope}.onnx")
    print(f"{scope}: {count} projections, {elements*1.125/2**20:.1f} MiB signed weights and scales")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--headers", action="store_true", help="download pinned ORT build headers if absent")
    args = parser.parse_args()
    if args.headers:
        headers()
    for name in ("all", "mlp"):
        prepare(name)
    shutil.copyfile(MODEL / "query.onnx_data", OUT / "query.onnx_data")
    assets = OUT / "assets/photo-search"
    assets.mkdir(parents=True, exist_ok=True)
    graph_id = hashlib.sha256((MODEL / "query.onnx").read_bytes()).hexdigest()
    shutil.copyfile(OUT / "all.onnx", assets / f"tiles-{graph_id}.onnx")
