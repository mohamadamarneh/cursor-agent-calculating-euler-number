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

    private static final int DEFAULT_DIGITS = 1000000000;

    public static void main(String[] args) {
        int digits = DEFAULT_DIGITS;
        String algorithmName = null;
        boolean benchmark = false;
        int threads = Runtime.getRuntime().availableProcessors();
        Level logLevel = Level.INFO;
        boolean fileLog = true;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--digits") || arg.equals("-d")) {
                digits = Integer.parseInt(args[++i]);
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
            } else if (arg.equals("--help") || arg.equals("-h")) {
                printHelp();
                return;
            } else {
                System.err.println("Unknown option: " + args[i]);
                printHelp();
                return;
            }
        }

        ComputationLogger logger = new ComputationLogger(logLevel, fileLog, algorithmName, DEFAULT_DIGITS);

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

        List<EulerAlgorithm> algorithms = createAlgorithms(logger, threads);

        if (benchmark) {
            BenchmarkRunner runner = new BenchmarkRunner(logger);
            runner.runBenchmark(algorithms, digits);
        } else {
            EulerAlgorithm selected = selectAlgorithm(algorithms, algorithmName, digits, logger);

            if (selected == null) {
                logger.error("Unknown algorithm: '%s'. Available: taylor, binary-splitting, continued-fraction, monte-carlo, apfloat",
                        algorithmName);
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

    private static List<EulerAlgorithm> createAlgorithms(ComputationLogger logger, int threads) {
        List<EulerAlgorithm> list = new ArrayList<>();
        list.add(new BinarySplittingAlgorithm(logger, threads));
        list.add(new ApfloatBinarySplittingAlgorithm(logger, threads));
        list.add(new TaylorSeriesAlgorithm(logger));
        list.add(new ContinuedFractionAlgorithm(logger));
        list.add(new MonteCarloAlgorithm(logger, threads));
        return list;
    }

    private static EulerAlgorithm selectAlgorithm(List<EulerAlgorithm> algorithms, String name,
                                                    int digits, ComputationLogger logger) {
        if (name == null) {
            if (digits > 10_000_000) {
                logger.info("Auto-selecting Apfloat engine for %,d digits (faster FFT-based multiplication)", digits);
                return algorithms.get(1); // ApfloatBinarySplitting
            }
            return algorithms.get(0); // BinarySplitting
        }
        switch (name) {
            case "taylor": return algorithms.get(2);
            case "binary-splitting": case "bs": return algorithms.get(0);
            case "apfloat": case "apfloat-bs": return algorithms.get(1);
            case "continued-fraction": case "cf": return algorithms.get(3);
            case "monte-carlo": case "mc": return algorithms.get(4);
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
                // <= 50M digits: print full value to console + log
                int previewLen = Math.min(102, valueStr.length());
                logger.raw("  e = %s", valueStr.substring(0, previewLen));
                logger.raw("      ... (%,d more digits)", valueStr.length() - previewLen);
                logger.raw("");
                logger.raw("  Full value:");
                printWrapped(valueStr, logger, 7000000);
            } else {
                // > 50M digits: print summary only, full value is in the output file
                int previewLen = Math.min(102, valueStr.length());
                logger.raw("  e = %s", valueStr.substring(0, previewLen));
                logger.raw("      ... %,d digits omitted ...", result.getRequestedDigits() - 200);
                if (valueStr.length() > 100) {
                    logger.raw("      ...%s", valueStr.substring(valueStr.length() - 100));
                }
                logger.raw("");

                String outputFile = "e_" + result.getRequestedDigits() + "_digits.txt";
                File f = new File(outputFile);
                if (f.exists()) {
                    double sizeMB = f.length() / (1024.0 * 1024.0);
                    String sizeStr = sizeMB >= 1024
                            ? String.format("%.2f GB", sizeMB / 1024.0)
                            : String.format("%.1f MB", sizeMB);
                    logger.raw("  Full value written to: %s (%s)", outputFile, sizeStr);
                } else {
                    logger.raw("  Full value written to: %s", outputFile);
                }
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
        System.out.println("  -d, --digits <n>        Number of decimal digits (default: " + DEFAULT_DIGITS + ")");
        System.out.println("  -a, --algorithm <name>  Algorithm to use:");
        System.out.println("                            binary-splitting   - BigInteger binary splitting (up to ~640M digits)");
        System.out.println("                            apfloat            - Apfloat FFT binary splitting (no digit limit)");
        System.out.println("                            taylor             - Taylor series (sequential, small scale)");
        System.out.println("                            continued-fraction - Regular continued fraction");
        System.out.println("                            monte-carlo        - Monte Carlo simulation");
        System.out.println("  -b, --benchmark         Run all algorithms and compare performance");
        System.out.println("  -t, --threads <n>       Number of threads for parallel algorithms");
        System.out.println("                          (default: available processors)");
        System.out.println("  -l, --log-level <lvl>   Log level: DEBUG, INFO, WARN, ERROR (default: INFO)");
        System.out.println("  --file-log              Also write logs to a timestamped file");
        System.out.println("  -h, --help              Show this help message");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  java -Xmx4g -jar euler.jar -d 350000000");
        System.out.println("  java -Xmx16g -jar euler.jar -d 1000000000 -a apfloat -t 10");
        System.out.println("  java -jar euler.jar -d 1000 -b");
        System.out.println();
        System.out.println("Memory guidelines:");
        System.out.println("  100M digits  → -Xmx4g");
        System.out.println("  350M digits  → -Xmx8g");
        System.out.println("  1B digits    → -Xmx16g");
        System.out.println("  10B digits   → -Xmx120g (or use Apfloat disk mode)");
        System.out.println();
    }
}
