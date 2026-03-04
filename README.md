# Euler's Number (e) High-Precision Computation Engine

A Java program that computes Euler's number **e** to arbitrary precision using multiple algorithms, multi-threading, detailed logging, and built-in benchmarking.

## Features

- **4 Algorithms** — Binary Splitting (parallel), Taylor Series (sequential), Continued Fraction, and Monte Carlo Simulation
- **Multi-threaded** — ForkJoinPool-based parallelism for Binary Splitting; ExecutorService thread pool for Monte Carlo
- **Arbitrary Precision** — User-defined digit count (default: 50, tested up to 1000+)
- **Benchmarking** — Side-by-side comparison of all algorithms with timing, accuracy, and velocity metrics
- **Detailed Logging** — Thread-safe, level-based logging (DEBUG/INFO/WARN/ERROR) with optional file output
- **Accuracy Verification** — Results verified against a 1100-digit reference value of e

## Algorithms

| Algorithm | Type | Parallelism | Speed | Precision |
|---|---|---|---|---|
| **Binary Splitting** | Divide-and-conquer on Taylor series via BigInteger | `ForkJoinPool` + `RecursiveTask` | Fastest | Unlimited |
| **Taylor Series** | Iterative BigDecimal: `e = Σ(1/k!)` | Sequential | Moderate | Unlimited |
| **Continued Fraction** | Convergent recurrence `[2; 1,2,1,1,4,1,1,6,...]` | Sequential | Fast | Unlimited |
| **Monte Carlo** | Random sum-exceeds-1 sampling, `E[N] = e` | `ExecutorService` multi-threaded | Slow | ~4-5 digits max |

### How Binary Splitting Works

The Taylor series `e = Σ 1/k!` is converted into a single rational number `T/Q` using a divide-and-conquer recursion on BigIntegers:

```
Base case [a, a+1):  T = 1,  Q = max(a, 1)
Merge [a,m) + [m,b): T = T_left * Q_right + T_right
                      Q = Q_left * Q_right
```

A single high-precision BigDecimal division `T(0,N) / Q(0,N)` produces the final result. The recursion is parallelized with Java's `ForkJoinPool`, forking left subtasks to worker threads.

## Benchmark Results (1000 digits, 8 threads)

```
  Algorithm                         Time (ms)    Correct        Terms  Digits/ms
  ----------------------------------------------------------------------------
  Binary Splitting (Parallel)          10.916       1000          462      91.61
  Taylor Series (Sequential)           75.263       1000          457      13.29
  Continued Fraction                   23.531       1000         2100      42.50
  Monte Carlo Simulation              243.574          3     50000000       0.01
```

Binary Splitting is **6.9x faster** than Taylor Series and **2.2x faster** than Continued Fraction at 1000 digits.

## Project Structure

```
src/main/java/org/example/
├── Main.java                              # CLI entry point & result display
├── algorithm/
│   ├── EulerAlgorithm.java                # Common interface
│   ├── AlgorithmResult.java               # Result DTO (value, time, accuracy)
│   ├── TaylorSeriesAlgorithm.java         # Sequential BigDecimal Taylor series
│   ├── BinarySplittingAlgorithm.java      # Parallel binary splitting (ForkJoinPool)
│   ├── ContinuedFractionAlgorithm.java    # Regular continued fraction for e
│   └── MonteCarloAlgorithm.java           # Multi-threaded Monte Carlo simulation
├── benchmark/
│   └── BenchmarkRunner.java               # Runs all algorithms & prints comparison
└── util/
    ├── ComputationLogger.java             # Thread-safe leveled logger
    └── EulerReference.java                # 1100-digit verified reference value
```

## Requirements

- **Java 8** or higher
- **Maven 3.6+**

## Build & Run

```bash
# Build
mvn clean package

# Run with defaults (50 digits, binary splitting)
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar

# Custom precision
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 1000

# Choose algorithm
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 500 -a taylor

# Benchmark all algorithms
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 100 -b

# Debug logging with file output
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 1000 -l DEBUG --file-log

# Specify thread count
java -jar target/cursure-ai-euler-number-1.0-SNAPSHOT.jar -d 5000 -a binary-splitting -t 8
```

Or run directly via Maven:

```bash
mvn -q exec:java -Dexec.args="-d 1000 -b"
```

## CLI Options

| Option | Description | Default |
|---|---|---|
| `-d, --digits <n>` | Number of decimal digits | 50 |
| `-a, --algorithm <name>` | `taylor`, `binary-splitting`, `continued-fraction`, `monte-carlo` | `binary-splitting` |
| `-b, --benchmark` | Run all algorithms and compare | off |
| `-t, --threads <n>` | Thread count for parallel algorithms | CPU cores |
| `-l, --log-level <lvl>` | `DEBUG`, `INFO`, `WARN`, `ERROR` | `INFO` |
| `--file-log` | Also write logs to a timestamped file | off |
| `-h, --help` | Show help message | — |

## Example Output

```
================================================================================

     EULER'S NUMBER (e) HIGH-PRECISION COMPUTATION ENGINE
     Multi-algorithm | Multi-threaded | Benchmarkable

================================================================================

[01:25:44.571] [INFO ] Selected algorithm  : Binary Splitting (Parallel)
[01:25:44.571] [INFO ] [Binary Splitting] Starting: 265 terms for 500 digits, parallelism=8
[01:25:44.577] [INFO ] [Binary Splitting] Split phase: 3.583 ms
[01:25:44.577] [INFO ] [Binary Splitting] Division phase: 1.073 ms
[01:25:44.577] [INFO ] [Binary Splitting] Completed: 500 correct digits in 9.488 ms

================================================================================
  COMPUTATION RESULT
================================================================================

  Algorithm        : Binary Splitting (Parallel)
  Requested digits : 500
  Correct digits   : 500
  Computation time : 9.488 ms
  Velocity         : 52.70 digits/ms

  e = 2.718281828459045235360287471352662497757247093699...

  Accuracy : PASS (500/500 verifiable digits correct)
================================================================================
```

## License

This project is open source and available under the [MIT License](LICENSE).
