"""Compare the desktop kernel with MatMulNBits, including cross-session cache keys."""
import numpy as np
import onnx
import onnxruntime as ort
from onnx import helper, numpy_helper, TensorProto

from prepare_tiles import MODEL, OUT


def session(constants, custom, split=False):
    n, blocks, _ = constants[0].shape
    k = blocks * 32
    names = ["weights", "scales", "zeros"]
    attrs = dict(K=k, N=n, block_size=32, bits=4)
    domain, op = ("com.amar.vault", "SharedQ4") if custom else ("com.microsoft", "MatMulNBits")
    outputs = ["gate", "up"] if split else ["y"]
    node = helper.make_node("SharedQ4Gate" if split else op, ["x", *names], outputs, domain=domain, **attrs)
    graph = helper.make_graph([node], "test",
        [helper.make_tensor_value_info("x", TensorProto.FLOAT, [None, None, k])],
        [helper.make_tensor_value_info(name, TensorProto.FLOAT, [None, None, n // len(outputs)]) for name in outputs],
        [numpy_helper.from_array(x, name) for name, x in zip(names, constants)])
    model = helper.make_model(graph, ir_version=10,
        opset_imports=[helper.make_opsetid("", 21), helper.make_opsetid(domain, 1)])
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    if custom:
        options.register_custom_ops_library(str(OUT / "vault_tiles.dll"))
    return ort.InferenceSession(model.SerializeToString(), options, providers=["CPUExecutionProvider"])


def check(k, rng):
    n = 64
    base = [rng.integers(256, size=(n, k // 32, 16), dtype=np.uint8),
            rng.uniform(0.001, 0.1, (n, k // 32)).astype(np.float32),
            rng.integers(256, size=(n, k // 64), dtype=np.uint8)]
    original = session(base, True)
    inputs = [rng.normal(size=(1, rows, k)).astype(np.float32) for rows in range(6, 12)]
    inputs.append(rng.normal(size=(4, 21, k)).astype(np.float32))
    inputs.append(np.zeros((2, 13, k), dtype=np.float32))
    for index in (None, 0, 1, 2):
        constants = [x.copy() for x in base]
        if index is not None:
            constants[index].view(np.uint8).flat[-1] ^= 1
        reference = session(constants, False)
        candidate = session(constants, True)
        gate = session(constants, True, split=True)
        for x in inputs:
            expected = reference.run(None, {"x": x})[0].view(np.uint32)
            actual = candidate.run(None, {"x": x})[0].view(np.uint32)
            np.testing.assert_array_equal(actual, expected)
            halves = gate.run(None, {"x": x})
            np.testing.assert_array_equal(np.concatenate(halves, axis=-1).view(np.uint32), expected)
            if index is None:
                np.testing.assert_array_equal(original.run(None, {"x": x})[0].view(np.uint32), expected)
    print(f"K={k} passed {4 * len(inputs)} bitwise comparisons for each operator")


def model_shapes(rng):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    reference = ort.InferenceSession(str(MODEL / "query.onnx"), options, providers=["CPUExecutionProvider"])
    options.register_custom_ops_library(str(OUT / "vault_tiles.dll"))
    candidate = ort.InferenceSession(str(OUT / "all.onnx"), options, providers=["CPUExecutionProvider"])
    empty = {i.name: np.empty((0, i.shape[-1]), dtype=np.float32)
             for i in reference.get_inputs() if i.name.endswith("_features")}
    for width in range(1, 49):
        for batch in (2, 4):
            ids = rng.integers(200, 7000, size=(batch, width), dtype=np.int64)
            feed = dict(empty, input_ids=ids, attention_mask=np.ones_like(ids))
            expected = reference.run(["sentence_embedding"], feed)[0]
            actual = candidate.run(["sentence_embedding"], feed)[0]
            np.testing.assert_array_equal(actual.view(np.uint32), expected.view(np.uint32),
                                          err_msg=f"batch={batch}, width={width}")
    print("All 96 model shapes matched the original batched graph before normalization")


if __name__ == "__main__":
    generator = np.random.default_rng(329)
    for depth in (512, 1024, 2048):
        check(depth, generator)
    model_shapes(generator)
