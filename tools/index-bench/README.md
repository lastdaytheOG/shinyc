# Indexing speed bench

The indexing engine timed whole, as the app runs it, and what came out of it compared, so that a
change can be judged on being faster and on storing the same. It only ever touches a build that has
its own package and data: nothing here can reach a phone's own vault.

```
# A build that installs beside the real app, as com.amar.vault.bench
gradlew assemblePhone assemblePhoneAndroidTest -PtestPhoneBuild -PbenchApp -PphotoSearchModels -PphoneApk

# One scan of a gallery folder, from an empty vault; results in results/<label>.json and .digest.jsonl
python run.py <serial> com.amar.vault.bench <label> scan <folder> [--expect N] [--keep]

# Two builds in alternating order. Only runs made like this compare: the same build was seen 30%
# slower an hour later, and several times slower on a laptop running on battery. run.py records
# whether the laptop was on mains and flags a run that was not.
python ab.py <serial> <old package> <new package> <prefix> <folder> <count> [--rounds 2]

# Whether two runs stored the same, column by column
python compare_digests.py results/<a>.digest.jsonl results/<b>.digest.jsonl

# That a scan which skips what has been read ends with the same vault: run again, killed part way,
# a new picture, a copy, a picture changed in place
python validate_scan.py <serial> com.amar.vault.bench <folder>

# A real phone, before the real app is updated on it: room check, the bench build installed, native
# pixels against Kotlin's on that CPU, the whole gallery scanned, the bench build removed again.
# A run killed part way carries on. Summary in results/phone-summary.json
python phone_run.py <serial>

# Reads: what each one costs and finds, against typed or drawn truth
adb shell am instrument -w -e class com.amar.vault.PictureOcrMeasureDeviceTest -e ocr draw ...
adb shell am instrument -w -e class com.amar.vault.PictureOcrMeasureDeviceTest -e ocr reads ...
python reads_score.py <reads.jsonl> <truth folder>
READS_FILE=<reads.jsonl> gradlew testDebugUnitTest --tests '*ScreenReadsReplayTest*'
```

The digest and the results hold timings, counts, file names and hashes, no text read off anything.
`reads.jsonl` does hold the text it read: it stays on the machine it was made on.

A test picture set is made from public images with `make_corpus.py`.

### Waiting for the full gallery index

For an isolated bench package with the model pack, add `--design complete=true`
to the scan command. Keep the phone on charge so deferred reads are eligible.
Only use a test gallery with unique file names for digest comparisons. The
default scan timer ends after the bulk worker and photo count settle. The
opt-in timer also waits for the deep-read and Hindi queues, missing photo
vectors and missing tier-two text vectors to be empty on two successive
checks. It records the first empty check and reports `bulk_worker_ms` separately.
The digest adds text-vector bytes and scale bits and rejects stale text hashes.
The test fails if the queues do not drain within 3 hours and 50 minutes.
It respects the app's device tier, battery and temperature constraints.

## Desktop semantic indexing and deferred-read queue

Run from the repository root in PowerShell. The fixture builder uses the local query model,
tokenizer and search benchmark corpus described in `tools/search-bench/semantic_scale.py`.
It needs Python with NumPy, tokenizers and ONNX Runtime. Supply 10,500 distinct lines of
public text, or use the builder's COCO and XM3600 options. The generated fixture contains
the supplied text and stays in the ignored app build directory.

```powershell
python tools/search-bench/semantic_scale.py --background captions.txt
$env:VAULT_INDEX_BENCH = "replay"
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest"
$env:VAULT_INDEX_BENCH = "live"
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest"
Remove-Item Env:VAULT_INDEX_BENCH
```

Both modes start with the background passages as individual screenshot rows in an in-memory
Room database and an empty semantic index. Timing starts after inserting the rows and warming
the encoder. It includes the tier-one sweep, selection, encoding or replay, quantization,
transactions, in-memory index updates and coverage. Compare SHA-256 digests within each mode
across revisions. They cover ordered row IDs, text hashes, vector scales and all vector bytes.
Replaying dequantized vectors can change rounding compared with live inference.

* Replay times three builds using saved model outputs, and separately times adding all
  10,500 deferred IDs, reopening the queue, draining it and verifying the empty queue.
* Live times one build with the local ONNX file on CPU, four threads, through a local Python
  process for compatibility with Android Studio's Windows JVM. The timer includes pipe overhead.

These timings exclude image decoding, ML Kit, Android's WorkManager scheduler, storage on a
physical phone and thermal pauses. Use the gallery bench above to measure those costs.

### Direct Kotlin single versus batched inference

Use the same fixture as above. These modes run the shipped Kotlin tokenizer and
query encoder in the test JVM using the local ONNX files in
`tools/visual-search/models/apk/photo-search`. Use a compatible JDK 17 for the test
process. On Windows the C++ runtime bundled with Android Studio's JVM can be too
old for ONNX Runtime. Set `VAULT_BENCH_JAVA` to the full path to a compatible
`java.exe` in that case. The Gradle launcher can keep using Android Studio's JVM.

```powershell
$env:VAULT_INDEX_BENCH = "native-single"
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest.semanticIndex"
$env:VAULT_INDEX_BENCH = "native-batch"
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest.semanticIndex"
$env:VAULT_INDEX_BENCH = "native-auto"
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest.semanticIndex"
$env:VAULT_INDEX_BENCH = "native-pair"
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest.semanticIndex"
Remove-Item Env:VAULT_INDEX_BENCH
```

Run in that order without cleaning. The batch modes compare two SHA-256 digests
against `app/build/semantic-single.sha256`. One covers the float32 bit patterns
after normalization in row ID order. The other covers the stored IDs, hashes,
scales and bytes. All runs require distinct eligible token sequences, full
coverage and exactly one logical embedding per eligible row. The batch timer
includes the extra model executions to check new shapes. `batchedRows` counts
only outputs taken directly from a batch after those checks. `native-batch`
keeps the four-thread pool. `native-auto` also times a six-thread candidate
on the first group of four, including startup and verification in the timer.
The app allows that trial with at least 1,024 pending items, six available
processors and 1 GiB of headroom above the low-memory threshold.

`native-pair` also evaluates two independent sessions. It selects them only
when their outputs match the original singles and they beat the chosen
single session by at least 5% in the trial. Android limits that trial to
devices reporting at least eight available processors. The timer includes
calibration and measures elapsed time across both sessions once. The
`parallelRows` field counts rows dispatched to the pair, including first-use
checks. The rolling queue is common to all batch modes on this revision.
For an isolated diagnostic, use `native-engines` with
`*.IndexScaleBenchmarkTest.engineSweep` to compare pools on 96 unique inputs.

* `inferenceMs` sums tokenization and encoder calls, including output normalization.
* `ms` measures the entire text vector pass, including inference.
* `totalMs` also includes one `persistImageShell` transaction per input with
  pre-extracted text. It excludes model load, warm-up, digest checks, the
  separate native keyword engine and the phone-only stages listed above.

For a small diagnostic sweep on 64 distinct equal-length inputs, select
`native-tune` and `*.IndexScaleBenchmarkTest.threadSweep`. On a device with
the model pack, run `TextVectorParityDeviceTest.batchesKeepEveryFloatOnThisDevice`
to check repeated batch shapes against single inference and log any rejected shapes.

To compare a deferred continuation with a fresh read, set `VAULT_OCR_RECORDS` to one
or more `PictureOcrMeasureDeviceTest` JSONL files separated by the platform path
separator and run `testDebugUnitTest --tests "*.DeferredScreenReplayTest"`. This test
replays recorded recognizer responses on placeholder bitmaps. It checks text equality
and extra reader calls. It does not time ML Kit or write out the recorded text.

### Shared Q4 operator

Run `native-single` and `native-pair` above first, keeping the fixture and digest.
Use a Windows x64 machine with AVX2 and FMA. The build helper reads the local
query model, downloads checksum-pinned ORT 1.31.0 headers if absent and builds
in ignored directories. The optional Python kernel checks use the installed
Python ORT package. The JVM benchmark uses the app's ORT version.
The 146 projections share 146.7 MiB of signed panels and scales across
sessions. The cache retains another 83.5 MiB of packed data to compare every
weight, scale and zero point before sharing. This is in addition to ORT's own
allocations. The cache holds weak references so the last session frees the data.

```powershell
python -m pip install onnx numpy onnxruntime
python -m pip install --target build/native-tools ziglang==0.13.0
python tools/index-bench/build_tiles.py
python tools/index-bench/check_tiles.py
foreach ($mode in 'native-profile','native-tile-profile') {
    $env:VAULT_INDEX_BENCH = $mode
    .\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest.profileOperators"
    $trace = Get-ChildItem app/build/vault-ort*.json | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    python tools/index-bench/profile_operators.py $trace.FullName
}
$env:VAULT_INDEX_BENCH = 'native-tiles'
.\gradlew.bat testDebugUnitTest -I tools/index-bench/scale.gradle --tests "*.IndexScaleBenchmarkTest.semanticIndex"
Remove-Item Env:VAULT_INDEX_BENCH
```

For the experimental Android ARM64 build, run
`python tools/index-bench/prepare_tiles.py --headers` after cleaning, then
`.\gradlew.bat assembleDebug -PphoneApk -PsharedQ4`. This adds the auxiliary
graph and native library. Supply the matching model pack as usual. On a device
run `TextVectorParityDeviceTest.batchesKeepEveryFloatOnThisDevice` with
the same build flags. Check that the test ran and used the native library.
The app requires 2 GiB of headroom above the low-memory threshold and the
existing large-backlog gate. The original query session remains the reference.
An unavailable graph, session error or failed trial leaves it in use.
The first batch of each size and width per session is re-encoded as singles
and compared exactly. A mismatch disables that shape for that session.
This guards against incompatible kernels but cannot establish equality for
every future input. The scale benchmark also compares every resulting vector
with the saved single-input baseline and fails on fallback or a rejected shape.
