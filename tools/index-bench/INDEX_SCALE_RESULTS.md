# Whole scan on the emulator, 25 December 2026

These runs time the real app from the start of a gallery scan until every
deferred read and vector is finished (`--design complete=true`). Device:
x86_64 emulator with 6 cores, charging, photo models loaded. The folder holds
60 mixed pictures: 30 screenshots, 22 photos and 8 scanned pages. "Before" is
the working tree with the 17 December changes. No phone was attached.

| Seconds, 60 mixed pictures | Before | After |
| --- | ---: | ---: |
| Everything finished | 239.7 | 129.2 |
| Scan only, four alternating runs | 101.1, 98.9 | 89.8, 94.9 |
| Embedding text, all passes | 18.6 | 7.4 |

All 58 stored items had the same digest before and after: text, tags,
metadata, photo vectors and text vectors. Two of the 60 pictures are copies.

* The deeper reads started during the scan, stepped aside and asked
  WorkManager to retry. That wait doubles each time, from 30 seconds up to
  5 hours. Here the app then did nothing for about two minutes after the scan.
  The deeper reads now start when the scan ends.
* The text model ran beside the scan in 24 passes of one to three rows, so
  equal lengths were never batched. Text vectors now wait for the end of the
  scan, or for 1,024 changed pictures.
* Screens waiting for a deeper read were embedded twice. On charge they are
  now embedded once, after that read.
* Long background work runs in slices of eight minutes. Each slice is queued
  as new work, so Android's ten-minute stop adds no waiting.

# Indexing comparison, 17 December 2026

## Native shared Q4 projections

The Windows CPU test used the same 10,500 unique captions, tokenizer, model
weights, ORT 1.31.0 and in-memory Room pipeline as the independent-engine test.
Five short inputs stayed below the eligibility threshold. All 10,495 eligible
sequences were distinct. The original reference is the earlier single-item
run. A separate run of the previous paired implementation before the native
work measured 175.473 s for inference and 193.462 s including ingestion.
It ran substantially slower than the paired control repeated between the
first two native runs. Use the adjacent control to judge the incremental change.

The operator profile used six threads and 48 distinct inputs of 21 tokens,
in groups of four, dropping the first two calls. In the original graph
`MatMulNBits` took 69.98% of profiled node time, including 24.18% for
gate/up, 13.40% for down and 13.54% for QKV. In the initial tiled version
the projections took 61.36%, transpose 8.33% and split 4.26%. These are
shares of instrumented node time on a short sample, separate from wall time.
After removing copies, transpose fell to 4.15% and split to 2.83%.
The two custom projection operators together accounted for 65.54%.

The implementation shares signed 16-column panels across the two sessions.
Each worker expands 256 rows of weights at a time with the original FP32
scale, preserving the inner-product order and input precision. The second
version writes the 24 gate/up projections straight to their consumers and
uses the attention multiply's transpose flag for keys in all 24 layers.
The final kernel specializes the inner loop for 512, 1,024 and 2,048
input columns so it can load all six rows at fixed offsets.
The original model stays intact. All tile runs include session setup for
the trial engines, first-use checks and normalization. Initial reference
load, warm-up and the final digest checks are outside the timers.

| CPU work in seconds | Original singles | Paired rerun | Shared tiles | Fewer copies | Final with fixed strides |
| --- | ---: | ---: | ---: | ---: | ---: |
| Tokenization, live inference and normalization | 405.722 | 141.540 | 128.505 | 126.696 | 124.175 |
| Complete vector pass | 409.496 | 146.478 | 133.318 | 131.494 | 129.185 |
| Extracted text through complete text index | 422.329 | 157.188 | 143.074 | 141.661 | 139.787 |

The timers are nested. The final version reached 3.27× on live
inference, 3.17× on the vector pass and 3.02× on the full text pipeline
versus singles. Against the adjacent paired baseline, the gains were
1.14×, 1.13× and 1.12× respectively. The measured 17.401 s reduction in
total time includes variation in ingestion. A 3.2× total versus singles
requires 131.978 s and 3.5× requires 120.665 s. These are individual runs,
so small differences between kernel variants can reflect system load.

All three tile runs used the 6+4 pair. All 10,495 normalized float vectors and
their stored representation matched the [reference digests](#batched-kotlin-inference-on-10500-unique-captions).
Each run returned 10,160 rows directly from verified batches. All other
eligible inputs returned reference outputs including first-use checks.
No shape was rejected and no eligible input remained pending.

The standalone Python ORT test checked each native operator on 96 synthetic
cases including tails, zero inputs and changes to packed bytes, scales or
zero points with concurrent live sessions. Every output bit matched the
reference. On the final graph, random token batches of two and four at every
width from 1 through 48 also matched the unmodified batched model before
normalization. See [build and benchmark instructions](README.md#shared-q4-operator).
The ARM64 debug native library and Android test sources compiled. The merged
assets and libraries contained the expected graph and `libvault_tiles.so`.
The phone build is opt-in. No attached Android device was available to
measure live OCR, photo inference, gallery I/O, storage or thermal behavior.
The CPU text pipeline timings cannot establish complete phone gallery time.

The debug suite reported 986 passes, six skips and zero failures. Separate
from the live benchmark, search replay on 11,145 items (11,652 rows) retained
254/293 first-place and 280/293 top-five semantic answers. Four of 60
no-answer cases returned results. All 319 deferred reads in the 499-screen
OCR replay matched the fresh reads. Background Room invalidation tasks
logged connection-pointer exceptions under Robolectric in ShareSeveralFilesTest,
PaintOverTest and VaultRemovalTest. They did not fail the tests. First-use
checks and this fixture cannot guarantee bit equality for all future inputs
or execution providers.

## Independent engines and continuous batching

Each run used 10,500 unique English and Hindi captions. All 10,495 eligible
inputs had different token sequences. The five shorter captions were ingested
and remained below the existing threshold. The paired run uses two CPU ONNX
sessions, a six-thread pool and the original four-thread pool. Threads are
scheduled by the OS. No CPU affinity or model precision change is assumed.

| Elapsed time, seconds | Original singles | Previous adaptive rerun | Two engines, run 1 | vs rerun | vs original |
| --- | ---: | ---: | ---: | ---: | ---: |
| Tokenization, live inference and normalization | 405.722 | 244.297 | 177.244 | 1.38× | 2.29× |
| Whole text vector pass | 409.496 | 248.573 | 181.707 | 1.37× | 2.25× |
| Ingest extracted text through completed text index | 422.329 | 262.026 | 193.039 | 1.36× | 2.19× |

The timers are nested. A second full run took **173.715 s** for inference,
**177.934 s** for the vector pass and **191.370 s** including ingestion.
It selected the same pools and matched both digests and counts again.
The two-run mean was **192.205 s** including ingestion, or **2.20×** versus
the original and **1.36×** versus the pre-change rerun. The earlier adaptive
result was 219.344 s, giving 1.14× against that run. The original and adaptive
timings are individual runs on this Windows host, subject to load variation.
At 3.2× the total would have to fall below 131.978 s. Inference alone averaged
175.480 s. No phone was connected. The desktop times exclude live OCR, photo
inference, the native keyword engine, Android scheduling and disk storage.

* The new run and pre-change rerun both matched the original normalized-float
  and stored-index SHA-256 values listed below. Each had zero pending items,
  10,495 stored vectors and full eligible coverage. These results establish
  parity for this fixture and CPU runtime. They cannot prove universal parity.
* 10,160 rows used checked batched results, up from 9,550. The scheduler sent
  10,028 rows through the two-engine path including calibration. Neither
  engine rejected a shape. Engine choice and first-use comparisons were timed.
* In a separate 96-input test at width 21, six groups per dispatch took 1.603
  and 1.361 s for 6+4 threads, 1.588 s for 4+4, 1.720 s for 6+2 and 1.416 s
  for 5+5. Dispatching 24 groups at once did not consistently help. All
  compared outputs matched. A 6+4 pair reuses the existing sessions and
  limits scheduling delays to a small number of groups between checks.
* The separate search replay on 11,145 items stayed at 280/293 top-five
  and 254/293 first-place matches for the three semantic query categories.
  All 319 deferred OCR replays matched. The debug suite reported 985 passed,
  5 skipped and zero failures, with background Room connection-pointer
  exceptions logged by Robolectric in LinePipelineTest, VaultRemovalTest and
  SharedDocumentRowsTest. The Android instrumentation sources compiled.
* See [instructions](README.md#direct-kotlin-single-versus-batched-inference)
  for the paired test and the separate [full gallery measurement](README.md#waiting-for-the-full-gallery-index).
  The adaptive rerun used the earlier 128-item window before these changes.
  All batch modes now share the rolling queue.

## Batched Kotlin inference on 10,500 unique captions

The new direct Kotlin comparison measures the single-item path after the earlier
queue and database work, then real ONNX batches of two or four. All runs used
the same shipped query model, Gemma tokenizer, ONNX Runtime
1.31.0 and a JDK 17 test process on Windows (Core i5-13450HX). One run per
configuration. Initial model load, warm-up and final digest checks are outside
the timers. The adaptive run includes creating the second session, choosing
the faster pool and checking batch shapes against four-thread singles.

| Nested timers | Single, 4 threads | Batch, 4 threads | Adaptive, chose 6 | Adaptive vs single |
| --- | ---: | ---: | ---: | ---: |
| Tokenization, inference and normalization | 405.722 s | 320.333 s | 205.416 s | 1.98× |
| Whole semantic vector pass | 409.496 s | 323.709 s | 209.045 s | 1.96× |
| Room ingestion of extracted text through completed semantic index | 422.329 s | 338.033 s | 219.344 s | 1.93× |

The measured pipeline saved **202.985 seconds**. A 3× result would require
140.776 seconds or less. Inference still accounts for about 94% of elapsed
time. These timings exclude image decoding, live OCR, the separate native
keyword engine, WorkManager and phone storage. No Android device was attached.

* All 10,495 eligible rows had distinct token sequences. Five captions were
  shorter than the existing 12-character threshold. No eligible rows remained
  pending and all 10,495 were present in Room, memory and coverage.
* In each batch run, 9,550 rows came from verified shapes. Other rows used single results,
  including first-use verification. No tested shape was rejected on this host.
  First-use checks do not prove equivalence for all possible inputs or devices.
* All three runs produced the same SHA-256 over normalized float32 vectors in row ID order,
  `abdb29b85c88769edecaebc3b8150d9eb424b2c3122aebe8c4c41530f6df6f1c`.
  The stored IDs, text hashes, scales and vector bytes also matched,
  `707c420e7b7521e4f332588ea6303b80123ab288f811ba9d9989d68966d16f66`.
* A diagnostic sweep of 64 unique 21-token inputs took 1.769, 0.915, 1.244,
  1.086 and 2.823 seconds for batches of four with 4, 6, 8, 10 and 2 threads,
  respectively. All matched four-thread singles. Core counts and scheduling
  vary by device. Only use the mixed-length table above for scale comparisons.
* A separate exploratory Python CPU check on 12 bundled photo fixtures found
  different output floats for the photo model in pairs and fours. Photo
  inference stays single-image. These inputs are outside the caption timings.
* An exploratory six-thread Python CPU run compared groups of 4 and 8 on
  48 unique passages each at widths 17, 21 and 26. The larger group did
  not consistently win. The app caps batches at four and leaves passages
  above 48 tokens on the original single-item path.
* The separate 11,145-item semantic replay retained 280/293 top-five and
  254/293 first-place matches. All 319 deferred OCR replays matched fresh
  reads from the same recordings. The debug suite reported 981 passes,
  4 skips and no failures. There were background WorkManager/Room
  connection-pointer exceptions in Robolectric logs. The Android test
  sources compiled. Device parity and gallery throughput remain unmeasured.

See [reproduction steps](README.md#direct-kotlin-single-versus-batched-inference).
The older Python bridge timings below have a different runtime and scope.

## Earlier queue and database comparison

The live semantic build took **365.227 seconds**, down from **391.218 seconds**.
This is a 6.6% time reduction on the measured workload. The 3× target was met
for queue handling and the portion of indexing that uses precomputed vectors.
Live inference on unique passages remains the main cost.

| Timed work | Before | After | Speedup |
| --- | ---: | ---: | ---: |
| Semantic build with live CPU inference | 391.218 s | 365.227 s | 1.07× |
| Semantic build with saved vectors, median of three | 14.790 s | 1.505 s | 9.83× |
| Add, reopen and drain 10,500 deferred reads | 25.508 s | 2.793 s | 9.13× |

The rows measure different workloads and cannot be added together. Times are
from separate runs on this Windows computer. Only one live run was made per
version, so system load may account for some of the difference. The live run
uses the same local ONNX model and four CPU threads in both versions.

The replay trials took 15.420, 14.790 and 13.685 seconds before the changes
and 1.868, 1.505 and 1.344 seconds on the final isolated run. A separate run
in the full test suite measured 1.472 seconds at the median and 2.676 seconds
for the queue.

## Workload and output checks

* The fixture used the first 10,500 distinct English and Hindi background
  captions from COCO and XM3600 selected by the [fixture builder](../search-bench/semantic_scale.py).
  Each caption was stored as its own screenshot row. Five were below the unchanged
  12-character eligibility threshold. Both live runs made 10,495 encoder calls.
* Every stored row ID, text hash, scale and vector byte contributed to the
  SHA-256 comparison. Each before/after pair matched. All 10,495 eligible
  rows were present in Room, the in-memory index and coverage totals.
* The live digest was `b80172950bf4354adb7ad1e63313c28756b55c386563f9f1454af1764e185be9`.
  The replay digest was `4ab2c334c01339abb1d69ea20204ea422d118372f424ad93268d8432b6509428`.
* In a separate replay of 499 recorded OCR examples, 319 needed a deeper
  read. All 319 resumed results matched a fresh read with the same recorded
  recognizer outputs. The test avoided 638 repeated raw reader calls. The
  screens in this test remained in memory until their continuation. Real
  cache hits depend on memory, image identity and process lifetime.
* The existing 11,145-item semantic search replay stayed at 280/293 top-five
  matches and 254/293 first-place matches. Four of 60 no-answer queries
  returned a result. This is separate from the build benchmark.

## Limits

The desktop tests use in-memory Room, Robolectric and a local CPU encoder.
They exclude gallery decoding, live OCR, WorkManager scheduling, phone storage
and sustained heating. No phone was attached. No estimate of full gallery
speed or guarantee for unseen data follows from these tests. For reproduction
and the separate Android gallery benchmark see the [benchmark instructions](README.md).
