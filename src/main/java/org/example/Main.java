package org.example;

import org.example.algorithm.*;
import org.example.benchmark.BenchmarkRunner;
import org.example.util.ComputationLogger;
import org.example.util.ComputationLogger.Level;
import org.example.util.EulerReference;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

public class Main {

    private static final int DEFAULT_DIGITS = 50000;

    public static void main(String[] args) {
        int digits = DEFAULT_DIGITS;
        String algorithmName = null;
        boolean benchmark = false;
        int threads = Runtime.getRuntime().availableProcessors();
        Level logLevel = Level.INFO;
        boolean fileLog = false;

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

        ComputationLogger logger = new ComputationLogger(logLevel, fileLog);

        printBanner(logger);
        logger.info("Requested precision : %d digits", digits);
        logger.info("Available threads   : %d", threads);
        logger.info("Log level           : %s", logLevel);
        logger.info("Reference digits    : %d (max verifiable)", EulerReference.MAX_REFERENCE_DIGITS);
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
            EulerAlgorithm selected = selectAlgorithm(algorithms, algorithmName);

            if (selected == null) {
                logger.error("Unknown algorithm: '%s'. Available: taylor, binary-splitting, continued-fraction, monte-carlo",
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
        list.add(new TaylorSeriesAlgorithm(logger));
        list.add(new ContinuedFractionAlgorithm(logger));
        list.add(new MonteCarloAlgorithm(logger, threads));
        return list;
    }

    private static EulerAlgorithm selectAlgorithm(List<EulerAlgorithm> algorithms, String name) {
        if (name == null) {
            return algorithms.get(0); // Binary Splitting is default (fastest)
        }
        if (name.equals("taylor")) return algorithms.get(1);
        if (name.equals("binary-splitting") || name.equals("bs")) return algorithms.get(0);
        if (name.equals("continued-fraction") || name.equals("cf")) return algorithms.get(2);
        if (name.equals("monte-carlo") || name.equals("mc")) return algorithms.get(3);
        return null;
    }

    private static void printResult(AlgorithmResult result, ComputationLogger logger) {
        logger.raw("");
        logger.raw(repeat("=", 80));
        logger.raw("  COMPUTATION RESULT");
        logger.raw(repeat("=", 80));
        logger.raw("");
        logger.raw("  Algorithm        : %s", result.getAlgorithmName());
        logger.raw("  Requested digits : %d", result.getRequestedDigits());
        logger.raw("  Correct digits   : %d", result.getCorrectDigits());
        logger.raw("  Terms computed   : %,d", result.getTermsComputed());
        logger.raw("  Computation time : %.3f ms", result.getComputationTimeMs());
        logger.raw("  Velocity         : %.2f digits/ms", result.getVelocity());
        logger.raw("");

        BigDecimal value = result.getValue();
        String valueStr = value.toPlainString();

        if (result.getRequestedDigits() <= 200) {
            logger.raw("  e = %s", valueStr);
        } else {
            int previewLen = Math.min(102, valueStr.length());
            logger.raw("  e = %s", valueStr.substring(0, previewLen));
            logger.raw("      ... (%d more digits)", valueStr.length() - previewLen);
            logger.raw("");
            logger.raw("  Full value:");
            printWrapped(valueStr, logger, 70);
        }

        int verifiable = Math.min(result.getRequestedDigits(), EulerReference.MAX_REFERENCE_DIGITS);
        boolean pass = result.getCorrectDigits() >= verifiable;
        logger.raw("");
        logger.raw("  Accuracy : %s (%d/%d verifiable digits correct)",
                pass ? "PASS" : "PARTIAL", result.getCorrectDigits(), verifiable);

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
        System.out.println("  -d, --digits <n>        Number of decimal digits (default: 50)");
        System.out.println("  -a, --algorithm <name>  Algorithm to use:");
        System.out.println("                            taylor             - Taylor series (sequential)");
        System.out.println("                            binary-splitting   - Binary splitting (parallel, default)");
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
        System.out.println("  java -jar euler.jar -d 1000");
        System.out.println("  java -jar euler.jar -d 500 -a taylor -l DEBUG");
        System.out.println("  java -jar euler.jar -d 100 -b");
        System.out.println("  java -jar euler.jar -d 5000 -a binary-splitting -t 8");
        System.out.println();
    }
}
