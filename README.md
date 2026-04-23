# Euler's Number (e) High-Precision Computation Engine

A Java program that computes Euler's number **e** to arbitrary precision using multiple algorithms, multi-threading, detailed logging, optional disk-backed scaling for multi-billion digits, and built-in benchmarking.

## Features

- **Six algorithms** — BigInteger binary splitting (parallel), **Apfloat** FFT binary splitting, **Scalable** segmented disk-backed Apfloat (checkpointed), Taylor series, continued fraction, and Monte Carlo
- **Auto-selection** — Picks an engine by requested digit count (see [Algorithm selection](#algorithm-selection))
- **Multi-threaded** — `ForkJoinPool` for splitting-based algorithms; configurable thread count
- **Arbitrary precision** — User-defined digit count (CLI default: 2.5 billion; use `-d` for any positive target)
- **Benchmarking** — Side-by-side comparison with timing and accuracy metrics
- **Detailed logging** — Thread-safe, level-based logging (`DEBUG` / `INFO` / `WARN` / `ERROR`) with optional file output; compact format (no padded thread names)
- **Accuracy verification** — Results checked against a built-in reference prefix of **e** (where applicable)

## Algorithm selection

If you omit `-a` / `--algorithm`, the program chooses:

| Requested digits | Engine |
|------------------|--------|
| ≤ 10,000,000 | BigInteger **binary-splitting** |
| 10,000,001 – 1,000,000,000 | **apfloat** (in-memory FFT multiplication) |
| > 1,000,000,000 | **scalable** (segmented work on disk + checkpoints) |

Override anytime with `-a <name>`.

## Algorithms

| Algorithm | Type | Parallelism | Notes |
|---|---|---|---|
| **binary-splitting** | Divide-and-conquer rational form `T/Q` via `BigInteger` | `ForkJoinPool` | Fast in RAM; practical up to roughly hundreds of millions of digits depending on heap |
| **apfloat** | Same math as binary splitting using **Apfloat** / `Apint` (FFT multiply) | `ForkJoinPool` | Faster than BigInteger at very large sizes; holds full problem in memory |
| **scalable** | Segmented binary splitting: segments to disk, tournament merge, scaled division, streaming output | `ForkJoinPool` + disk I/O | Intended for **billions+** digits; uses `euler_work` (or `-w`), checkpoints, `--resume` |
| **taylor** | Iterative `BigDecimal`: `e = Σ(1/k!)` | Sequential | Moderate speed, unlimited precision in theory |
| **continued-fraction** | Convergent recurrence for **e** | Sequential | Fast for moderate precision |
| **monte-carlo** | Random sum-exceeds-1 sampling | Multi-threaded | Low precision (few digits); illustrative |

### How binary splitting works

The Taylor series `e = Σ 1/k!` is converted into a single rational `T/Q` using divide-and-conquer recursion:

```
Base case [a, a+1):  T = 1,  Q = max(a, 1)
Merge [a,m) + [m,b): T = T_left * Q_right + T_right
                      Q = Q_left * Q_right
```

A final division `T/Q` yields **e**. The **scalable** engine runs the same merge on **disk-backed** pairs so not all terms need to live in RAM at once.

## Scalable engine (quick reference)

- **Work directory** (`-w` / `--work-dir`, default `euler_work`): segment files, merge levels, Apfloat temp dir (`apfloat_temp/`), and `checkpoint.properties`. Put this on **fast NVMe** with enough free space (multi-billion-digit runs need tens to hundreds of GB of scratch space).
- **Resume** (`-r` / `--resume`): skips segments and merge pairs already marked done in the checkpoint. Use the **same** `-d`, `-w`, and segment configuration as the original run.
- **Memory threshold** (`--mem-threshold`): Apfloat spills `Apint` data larger than this to disk. Default **`0` = auto** (~50% of JVM max heap). Phase-adaptive tuning raises the threshold during segment computation (more data in RAM, higher CPU use) and lowers it during merge (room for FFT buffers). Set an explicit MB value only if you need to cap RAM vs disk trade-offs.
- **Auto segment size** (`-s 0`): Chooses terms per segment from heap size and total term count (targets at most ~32 segments when possible). Override with `-s` for manual control.
- **Disk hygiene**: The engine clears `apfloat_temp/` between phases and periodically during segments to reduce leftover Apfloat temp files and “no space left on device” risk. A startup check warns if free disk looks too low for the requested digit count.
- **Heap**: Large FFT-based multiplies still need a big **`-Xmx`** during merge and division (see [Memory guidelines](#memory-guidelines)). Disk-backed Apfloat does not remove the need for RAM during each multiply.
- **Output**: Digits are **always streamed** to disk in **500 million-digit part files** by default (`e_digits_part_1.txt`, `e_digits_part_2.txt`, …). The full digit string is never materialised in heap — the writer maintains a fixed 16 MB byte buffer and rotates files on chunk boundaries. Override the chunk size with `--chunk-digits <n>`; add `--compress` for per-part gzip (`.txt.gz`). Concatenate part files in order to reconstruct the full value (part 1 contains `2.` followed by digits; parts 2..N contain raw digits only).

## Streaming & chunked output

The Scalable and Apfloat engines stream the result directly to disk without ever holding the full decimal string in memory:

1. **Binary splitting** produces a scaled integer quotient (`T * 10^D / Q`).
2. **`Apint.writeTo(Writer)`** pushes digit characters into [`ChunkedOutputWriter`](src/main/java/org/example/util/ChunkedOutputWriter.java) as they are generated.
3. **`ChunkedOutputWriter`** converts each ASCII digit to a single byte and appends it to a **16 MB** byte buffer, flushing to disk via `BufferedOutputStream`. When a part reaches `--chunk-digits` (default **500 M**), the current file is closed and the next is opened automatically.
4. The giant `Apint` quotient reference is dropped immediately after `writeTo` completes, so the GC can reclaim it before verification starts.

File layout for a run with default settings:

```
./
├── e_digits_part_1.txt       # "2." + first 499,999,999 digits after the point
├── e_digits_part_2.txt       # next 500,000,000 digits (raw)
├── e_digits_part_3.txt       # next 500,000,000 digits (raw)
└── ...
```

Memory usage while streaming is **bounded by `~16 MB` for the writer** plus whatever Apfloat holds for the quotient and its internal FFT buffers (a separate heap concern controlled by `--mem-threshold`).

## Recommended JVM flags

For long-running computations, heap tuning and GC choice matter more than flag micro-optimisation:

```bash
# 5B-digit run (scalable engine, 16 threads, ZGC for low pauses)
java -Xms32g -Xmx32g \
     -XX:+UseZGC -XX:+ZGenerational \
     -XX:+AlwaysPreTouch \
     -XX:+UseLargePages \
     -Djava.io.tmpdir=/fast/nvme/tmp \
     -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar \
     -d 5000000000 -a scalable -t 16
```

| Flag | Purpose |
|---|---|
| `-Xms<N>g -Xmx<N>g` | Pin heap size; prevents mid-run heap growth pauses |
| `-XX:+UseG1GC` | Default for heaps ≤ 32 GB; balanced latency/throughput |
| `-XX:+UseZGC -XX:+ZGenerational` | Recommended for heaps > 32 GB; concurrent, sub-ms pauses |
| `-XX:MaxGCPauseMillis=200` | G1 soft pause target |
| `-XX:+AlwaysPreTouch` | Touch all heap pages at startup — avoids page-fault stalls during the first huge FFT multiply |
| `-XX:+UseLargePages` | Use OS huge pages if configured (reduces TLB pressure for > 8 GB heaps) |
| `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints` | Enables accurate profiling with async-profiler / JFR |
| `-Djava.io.tmpdir=<fast-ssd>` | Point Apfloat's temp dir at a fast NVMe (big I/O win for scalable runs) |
| `-Dapfloat.cleanupAtExit=false` | Skip Apfloat shutdown cleanup for faster exit on very long runs |

## Benchmark Results (1000 digits, 8 threads)

```
  Algorithm                         Time (ms)    Correct        Terms  Digits/ms
  ----------------------------------------------------------------------------
  Binary Splitting (Parallel)          10.916       1000          462      91.61
  Taylor Series (Sequential)           75.263       1000          457      13.29
  Continued Fraction                   23.531       1000         2100      42.50
  Monte Carlo Simulation              243.574          3     50000000       0.01
```

Binary splitting is **6.9x faster** than Taylor series and **2.2x faster** than continued fraction at 1000 digits.

## Project Structure

```
src/main/java/org/example/
├── Main.java                              # CLI, auto-selection, help text
├── algorithm/
│   ├── EulerAlgorithm.java
│   ├── AlgorithmResult.java
│   ├── BinarySplittingAlgorithm.java      # BigInteger binary splitting
│   ├── ApfloatBinarySplittingAlgorithm.java
│   ├── ScalableApfloatAlgorithm.java      # Disk-backed segmented splitting
│   ├── TaylorSeriesAlgorithm.java
│   ├── ContinuedFractionAlgorithm.java
│   └── MonteCarloAlgorithm.java
├── benchmark/
│   └── BenchmarkRunner.java
└── util/
    ├── ComputationLogger.java
    ├── EulerReference.java
    ├── CheckpointManager.java             # Resume metadata (properties file)
    ├── StreamingDigitWriter.java          # Streaming decimal output for huge quotients
    └── ChunkedOutputWriter.java           # Optional chunked / gzip output for scalable runs
```

## Requirements

- **Java 21** (see `pom.xml`)
- **Maven 3.6+**
- Dependency: **apfloat** (for `apfloat` and `scalable` algorithms)

## Build & Run

```bash
# Build
mvn clean package

# Run with defaults (see Main for default digit count and auto-selected algorithm)
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar

# Custom precision
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 1000

# Explicit algorithm
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 500 -a taylor

# Large in-memory run (Apfloat)
java -Xmx16g -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 1000000000 -a apfloat -t 10

# Scalable: billions of digits, resume after interruption (auto memory threshold)
java -Xmx48g -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 10000000000 -a scalable -w euler_work --resume

# Scalable: 20B digits, chunked output (e.g. 2B digits per file), optional gzip
java -Xmx64g -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 20000000000 -a scalable -w euler_work --chunk-digits 2000000000 --compress

# Benchmark all algorithms
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 100 -b

# Debug logging with file output
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 1000 -l DEBUG --file-log
```

Or run directly via Maven:

```bash
mvn -q exec:java -Dexec.args="-d 1000 -b"
```

### Memory guidelines (from `--help`)

| Scale | Suggested `-Xmx` (indicative) |
|------|-------------------------------|
| 100M digits | 4g |
| 350M digits | 8g |
| 1B digits | 16g |
| 10B digits | 32g–48g or more |
| 20B digits | 64g or more (indicative) |
| Trillion-scale | 128g+ and fast storage; each FFT multiply still allocates large buffers |

## CLI Options

| Option | Description | Default |
|---|---|---|
| `-d, --digits <n>` | Number of decimal digits | See `Main` (large default for long runs) |
| `-a, --algorithm <name>` | `binary-splitting`, `apfloat`, `scalable`, `taylor`, `continued-fraction`, `monte-carlo` | Auto by digit count |
| `-b, --benchmark` | Run all algorithms and compare | off |
| `-t, --threads <n>` | Thread count for parallel algorithms | CPU cores |
| `-l, --log-level <lvl>` | `DEBUG`, `INFO`, `WARN`, `ERROR` | `INFO` |
| `--file-log` | Also write logs to a timestamped file | on (`Main` default) |
| `-w, --work-dir <path>` | Scalable: intermediate files directory | `euler_work` |
| `-s, --segment-size <n>` | Scalable: terms per segment; `0` = auto | `0` |
| `-r, --resume` | Scalable: resume from checkpoint in work dir | off |
| `--mem-threshold <mb>` | Scalable: Apfloat RAM before spilling to disk; `0` = auto (~50% heap) | `0` |
| `--chunk-digits <n>` | Digits per output part file (Scalable + Apfloat); `0` = default | **500,000,000** |
| `--compress` | Gzip each output part file (`.txt.gz`) | off |
| `-h, --help` | Show help | — |

## Example Output

```
================================================================================

     EULER'S NUMBER (e) HIGH-PRECISION COMPUTATION ENGINE
     Multi-algorithm | Multi-threaded | Benchmarkable

================================================================================

[01:25:44.571] [INFO ] [main] Selected algorithm  : Binary Splitting (Parallel)
[01:25:44.571] [INFO ] [main] [Binary Splitting] Starting: 265 terms for 500 digits, parallelism=8
[01:25:44.577] [INFO ] [main] [Binary Splitting] Split phase: 3.583 ms
[01:25:44.577] [INFO ] [main] [Binary Splitting] Division phase: 1.073 ms
[01:25:44.577] [INFO ] [main] [Binary Splitting] Completed: 500 correct digits in 9.488 ms

================================================================================
  COMPUTATION RESULT
================================================================================

  Algorithm        : Binary Splitting (Parallel)
  Requested digits : 500
  Correct digits   : 500
  Computation time : 0.009 s (9 ms)
  Velocity         : 52.70 digits/ms

  e = 2.718281828459045235360287471352662497757247093699...

  Accuracy : PASS (500/500 verifiable digits correct)
================================================================================
```

## License

This project is open source and available under the [MIT License](LICENSE).
