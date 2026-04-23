package org.example;

import org.example.algorithm.*;
import org.example.benchmark.BenchmarkRunner;
import org.example.util.ComputationLogger;
import org.example.util.ComputationLogger.Level;
import org.example.util.EulerReference;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class Main {

    private static final long DEFAULT_DIGITS = 2_000_000_000L;

    /** Default chunk size: 500 million digits per part file, per the project spec. */
    private static final long DEFAULT_CHUNK_DIGITS = 500_000_001L;

    public static void main(String[] args) {
        long digits = DEFAULT_DIGITS;
        String algorithmName = null;
        boolean benchmark = false;
        int threads = Runtime.getRuntime().availableProcessors();
        Level logLevel = Level.INFO;
        boolean fileLog = true;

        // Scalable algorithm options
        String workDir = "euler_work";
        long segmentSize = 0;
        boolean resumeCheckpoint = false;
        long memThresholdMB = 512;                    // 0 = auto (~50 % of -Xmx) 512
        long chunkDigits = DEFAULT_CHUNK_DIGITS;    // 500M digits per part file
        boolean compressOutput = false;             // plain .txt parts by default

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--digits") || arg.equals("-d")) {
                digits = Long.parseLong(args[++i]);
            } else if (arg.equals("--algorithm") || arg.equals("-a")) {
                algorithmName = args[++i].toLowerCase();
            } else if (arg.equals("--benchmark") || arg.equals("-b")) {
                benchmark = true;
            } else if (arg.equals("--threads") || arg.equals("-t")) {
                threads = Integer.parseInt(args[++i]);
            } else if (arg.equals("--log-level") || arg.equals("-l")) {
                logLevel = Level.valueOf(args[++i].toUpperCase());
            } else if (arg.equals("--file-log")) {
                fileLog = true;
            } else if (arg.equals("--work-dir") || arg.equals("-w")) {
                workDir = args[++i];
            } else if (arg.equals("--segment-size") || arg.equals("-s")) {
                segmentSize = Long.parseLong(args[++i]);
            } else if (arg.equals("--resume") || arg.equals("-r")) {
                resumeCheckpoint = true;
            } else if (arg.equals("--mem-threshold")) {
                memThresholdMB = Long.parseLong(args[++i]);
            } else if (arg.equals("--chunk-digits")) {
                chunkDigits = Long.parseLong(args[++i]);
            } else if (arg.equals("--compress")) {
                compressOutput = true;
            } else if (arg.equals("--help") || arg.equals("-h")) {
                printHelp();
                return;
            } else {
                System.err.println("Unknown option: " + args[i]);
                printHelp();
                return;
            }
        }

        ComputationLogger logger = new ComputationLogger(logLevel, fileLog, algorithmName, digits);

        printBanner(logger);
        logger.info("Requested precision : %,d digits", digits);
        logger.info("Available threads   : %d", threads);
        logger.info("Log level           : %s", logLevel);
        logger.info("Reference digits    : %d (max verifiable)", EulerReference.MAX_REFERENCE_DIGITS);
        logger.info("JVM max memory      : %,d MB", Runtime.getRuntime().maxMemory() / (1024 * 1024));
        logger.raw("");

        if (digits <= 0) {
            logger.error("Digit count must be positive. Using default: %d", DEFAULT_DIGITS);
            digits = DEFAULT_DIGITS;
        }

        List<EulerAlgorithm> algorithms = createAlgorithms(
                logger, threads, workDir, segmentSize, resumeCheckpoint, memThresholdMB,
                chunkDigits, compressOutput);

        if (benchmark) {
            BenchmarkRunner runner = new BenchmarkRunner(logger);
            runner.runBenchmark(algorithms, digits);
        } else {
            EulerAlgorithm selected = selectAlgorithm(algorithms, algorithmName, digits, logger);

            if (selected == null) {
                logger.error("Unknown algorithm: '%s'. Available: taylor, direct-taylor, binary-splitting, " +
                        "continued-fraction, monte-carlo, apfloat, scalable", algorithmName);
                logger.close();
                return;
            }

            logger.info("Selected algorithm  : %s", selected.getName());
            logger.info("Description         : %s", selected.getDescription());
            logger.raw("");

            AlgorithmResult result = selected.compute(digits);
            printResult(result, logger);
        }

        logger.close();
    }

    private static List<EulerAlgorithm> createAlgorithms(ComputationLogger logger, int threads,
                                                          String workDir, long segmentSize,
                                                          boolean resume, long memThresholdMB,
                                                          long chunkDigits, boolean compressOutput) {
        List<EulerAlgorithm> list = new ArrayList<>();
        list.add(new BinarySplittingAlgorithm(logger, threads));
        list.add(new ApfloatBinarySplittingAlgorithm(logger, threads, chunkDigits, compressOutput));
        list.add(new ScalableApfloatAlgorithm(logger, threads, segmentSize, workDir, resume,
                memThresholdMB, chunkDigits, compressOutput));
        list.add(new TaylorSeriesAlgorithm(logger));
        list.add(new DirectTaylorApfloatAlgorithm(logger));
        list.add(new ContinuedFractionAlgorithm(logger));
        list.add(new MonteCarloAlgorithm(logger, threads));
        return list;
    }

    private static EulerAlgorithm selectAlgorithm(List<EulerAlgorithm> algorithms, String name,
                                                    long digits, ComputationLogger logger) {
        if (name == null) {
            if (digits > 1_000_000_000L) {
                logger.info("Auto-selecting Scalable engine for %,d digits (disk-backed, checkpointed)", digits);
                return algorithms.get(2); // ScalableApfloat
            } else if (digits > 10_000_000) {
                logger.info("Auto-selecting Apfloat engine for %,d digits (faster FFT-based multiplication)", digits);
                return algorithms.get(1); // ApfloatBinarySplitting
            }
            return algorithms.get(0); // BinarySplitting
        }
        switch (name) {
            case "taylor": return algorithms.get(3);
            case "direct-taylor": case "taylor-direct": case "taylor-apfloat":
                return algorithms.get(4);
            case "binary-splitting": case "bs": return algorithms.get(0);
            case "apfloat": case "apfloat-bs": return algorithms.get(1);
            case "scalable": case "scalable-bs": return algorithms.get(2);
            case "continued-fraction": case "cf": return algorithms.get(5);
            case "monte-carlo": case "mc": return algorithms.get(6);
            default: return null;
        }
    }

    private static final long FULL_PRINT_THRESHOLD = 50_000_000L;

    private static void printResult(AlgorithmResult result, ComputationLogger logger) {
        logger.raw("");
        logger.raw(repeat("=", 80));
        logger.raw("  COMPUTATION RESULT");
        logger.raw(repeat("=", 80));
        logger.raw("");
        logger.raw("  Algorithm        : %s", result.getAlgorithmName());
        logger.raw("  Requested digits : %,d", result.getRequestedDigits());
        logger.raw("  Terms computed   : %,d", result.getTermsComputed());
        logger.raw("  Computation time : %.3f s (%.0f ms)", result.getComputationTimeSec(), result.getComputationTimeMs());
        if (result.getCorrectDigits() >= 0) {
            logger.raw("  Correct digits   : %,d", result.getCorrectDigits());
            logger.raw("  Velocity         : %.2f digits/ms", result.getVelocity());
        }
        logger.raw("");

        String valueStr = result.getValueString();
        if (valueStr != null) {
            if (valueStr.length() <= 200) {
                logger.raw("  e = %s", valueStr);
            } else if (result.getRequestedDigits() <= FULL_PRINT_THRESHOLD) {
                int previewLen = Math.min(102, valueStr.length());
                logger.raw("  e = %s", valueStr.substring(0, previewLen));
                logger.raw("      ... (%,d more digits)", valueStr.length() - previewLen);
                logger.raw("");
                logger.raw("  Full value:");
                printWrapped(valueStr, logger, 7000000);
            } else {
                int previewLen = Math.min(102, valueStr.length());
                logger.raw("  e = %s", valueStr.substring(0, previewLen));
                logger.raw("      ... %,d digits omitted ...", result.getRequestedDigits() - 200);
                if (valueStr.length() > 100) {
                    logger.raw("      ...%s", valueStr.substring(valueStr.length() - 100));
                }
                logger.raw("");
                reportChunkedOutput(logger);
            }
        }

        if (result.getCorrectDigits() >= 0) {
            long verifiable = Math.min(result.getRequestedDigits(), EulerReference.MAX_REFERENCE_DIGITS);
            boolean pass = result.getCorrectDigits() >= verifiable;
            logger.raw("");
            logger.raw("  Accuracy : %s (%,d/%,d verifiable digits correct)",
                    pass ? "PASS" : "PARTIAL", result.getCorrectDigits(), verifiable);
        }

        logger.raw("");
        logger.raw(repeat("=", 80));
    }

    /** Enumerates {@code e_digits_part_*.txt(.gz)} files in the CWD and reports sizes. */
    private static void reportChunkedOutput(ComputationLogger logger) {
        File cwd = new File(".");
        File[] parts = cwd.listFiles((dir, name) ->
                (name.startsWith("e_digits_part_") || name.startsWith("e_"))
                        && (name.endsWith(".txt") || name.endsWith(".txt.gz")));
        if (parts == null || parts.length == 0) {
            logger.raw("  Full value written to: (no output files found in %s)",
                    cwd.getAbsolutePath());
            return;
        }
        java.util.Arrays.sort(parts, (a, b) -> a.getName().compareTo(b.getName()));
        logger.raw("  Full value written to %d part file(s):", parts.length);
        long total = 0;
        for (File f : parts) {
            total += f.length();
            logger.raw("    %s  (%s)", f.getName(), humanSize(f.length()));
        }
        logger.raw("  Combined size: %s", humanSize(total));
    }

    private static String humanSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024)
            return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
        if (bytes >= 1024L * 1024)
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return bytes + " B";
    }

    private static void printWrapped(String s, ComputationLogger logger, int width) {
        for (int i = 0; i < s.length(); i += width) {
            int end = Math.min(i + width, s.length());
            logger.raw("    %s", s.substring(i, end));
        }
    }

    private static void printBanner(ComputationLogger logger) {
        logger.raw(repeat("=", 80));
        logger.raw("");
        logger.raw("     EULER'S NUMBER (e) HIGH-PRECISION COMPUTATION ENGINE");
        logger.raw("     Multi-algorithm | Multi-threaded | Benchmarkable");
        logger.raw("");
        logger.raw(repeat("=", 80));
        logger.raw("");
    }

    static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private static void printHelp() {
        System.out.println();
        System.out.println("Euler's Number (e) Computation Engine");
        System.out.println("=====================================");
        System.out.println();
        System.out.println("Usage: java -jar euler.jar [options]");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  -d, --digits <n>         Number of decimal digits (default: " + DEFAULT_DIGITS + ")");
        System.out.println("  -a, --algorithm <name>   Algorithm to use:");
        System.out.println("                             binary-splitting  - BigInteger binary splitting (up to ~640M digits)");
        System.out.println("                             apfloat           - Apfloat FFT binary splitting (up to ~2B digits)");
        System.out.println("                             scalable          - Segmented disk-backed Apfloat (trillion+ digits)");
        System.out.println("                             taylor            - Taylor series (sequential, small scale)");
        System.out.println("                             direct-taylor     - Direct Apfloat Taylor sum (no T/Q splitting)");
        System.out.println("                             continued-fraction- Regular continued fraction");
        System.out.println("                             monte-carlo       - Monte Carlo simulation");
        System.out.println("  -b, --benchmark          Run all algorithms and compare performance");
        System.out.println("  -t, --threads <n>        Number of threads for parallel algorithms");
        System.out.println("                           (default: available processors)");
        System.out.println("  -l, --log-level <lvl>    Log level: DEBUG, INFO, WARN, ERROR (default: INFO)");
        System.out.println("  --file-log               Also write logs to a timestamped file");
        System.out.println();
        System.out.println("Scalable algorithm options:");
        System.out.println("  -w, --work-dir <path>    Directory for intermediate files (default: euler_work)");
        System.out.println("  -s, --segment-size <n>   Terms per segment, 0=auto (default: auto)");
        System.out.println("  -r, --resume             Resume from checkpoint in work directory");
        System.out.println("  --mem-threshold <mb>     Apfloat RAM before spilling to disk");
        System.out.println("                           0=auto (~50% of -Xmx), >0 = explicit MB (default: 0)");
        System.out.println("  --chunk-digits <n>       Digits per output part file (default: 500,000,000)");
        System.out.println("                           0 = use default (500M). Output files are named");
        System.out.println("                           e_digits_part_1.txt, e_digits_part_2.txt, ...");
        System.out.println("  --compress               Gzip-compress output files (.txt.gz per part)");
        System.out.println();
        System.out.println("  -h, --help               Show this help message");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  java -Xmx4g -jar euler.jar -d 350000000");
        System.out.println("  java -Xmx16g -jar euler.jar -d 1000000000 -a apfloat -t 10");
        System.out.println("  java -Xmx48g -jar euler.jar -d 20000000000 -a scalable --resume");
        System.out.println("  java -Xmx48g -jar euler.jar -d 20000000000 -a scalable --chunk-digits 1000000000");
        System.out.println("  java -jar euler.jar -d 1000 -b");
        System.out.println();
        System.out.println("Auto-selection:");
        System.out.println("  <= 10M digits   -> BigInteger binary splitting");
        System.out.println("  10M - 1B digits -> Apfloat in-memory binary splitting (chunked streaming output)");
        System.out.println("  > 1B digits     -> Scalable disk-backed binary splitting (chunked streaming output)");
        System.out.println();
        System.out.println("Output layout (all large runs):");
        System.out.println("  Digits are streamed directly to disk in part files of 500,000,000");
        System.out.println("  digits each (configurable via --chunk-digits). Naming:");
        System.out.println("    e_digits_part_1.txt  -> '2.' + first 500M-1 digits after the point");
        System.out.println("    e_digits_part_2.txt  -> next 500M digits, raw");
        System.out.println("    e_digits_part_N.txt  -> next 500M digits, raw");
        System.out.println("  Concatenate parts in order to reconstruct the full value.");
        System.out.println();
        System.out.println("Memory guidelines (-Xmx):");
        System.out.println("  100M digits  -> -Xmx4g");
        System.out.println("  350M digits  -> -Xmx8g");
        System.out.println("  1B   digits  -> -Xmx16g");
        System.out.println("  10B  digits  -> -Xmx32g to -Xmx48g   (FFT multiply needs large heap)");
        System.out.println("  20B  digits  -> -Xmx64g or more");
        System.out.println("  1T   digits  -> 128g+ heap and fast NVMe; Apfloat still allocates big");
        System.out.println("                  buffers per multiply");
        System.out.println();
        System.out.println("Recommended JVM flags for long computations:");
        System.out.println("  -Xmx<N>g                       Heap size (see table above)");
        System.out.println("  -Xms<N>g                       Same as -Xmx to disable heap growth/resize");
        System.out.println("  -XX:+UseG1GC                   G1 for large heaps (<= 32 GB)");
        System.out.println("  -XX:+UseZGC -XX:+ZGenerational ZGC for >32 GB heaps, low-pause");
        System.out.println("  -XX:MaxGCPauseMillis=200       G1 pause target");
        System.out.println("  -XX:+AlwaysPreTouch            Touch all heap pages at startup (avoids");
        System.out.println("                                 page-fault pauses during FFT buffer growth)");
        System.out.println("  -XX:+UseLargePages             Use OS large pages if available");
        System.out.println("  -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints");
        System.out.println("                                 Better profiling (async-profiler, JFR)");
        System.out.println("  -Dapfloat.cleanupAtExit=false  Skip Apfloat temp cleanup on shutdown");
        System.out.println("  -Djava.io.tmpdir=<fast-ssd>    Point temp dir at a fast NVMe");
        System.out.println();
        System.out.println("Example for a 5B-digit run:");
        System.out.println("  java -Xms32g -Xmx32g -XX:+UseZGC -XX:+ZGenerational -XX:+AlwaysPreTouch \\");
        System.out.println("       -jar euler.jar -d 5000000000 -a scalable -t 16");
        System.out.println();
    }
}
