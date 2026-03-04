package org.example.benchmark;

import org.example.algorithm.AlgorithmResult;
import org.example.algorithm.EulerAlgorithm;
import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs all algorithms at specified precision levels and produces a
 * formatted comparison table showing time, accuracy, and velocity.
 */
public class BenchmarkRunner {

    private final ComputationLogger logger;

    public BenchmarkRunner(ComputationLogger logger) {
        this.logger = logger;
    }

    public List<AlgorithmResult> runBenchmark(List<EulerAlgorithm> algorithms, int digits) {
        logger.raw("");
        logger.raw(repeat("=", 80));
        logger.raw("  BENCHMARK: %d digits of Euler's number (e)", digits);
        logger.raw(repeat("=", 80));
        logger.raw("");

        List<AlgorithmResult> results = new ArrayList<>();

        for (EulerAlgorithm algo : algorithms) {
            logger.raw(repeat("-", 80));
            logger.info("Running: %s", algo.getName());
            logger.info("  -> %s", algo.getDescription());
            logger.raw("");

            try {
                AlgorithmResult result = algo.compute(digits);
                results.add(result);
                logger.raw("");
            } catch (Exception e) {
                logger.error("Algorithm '%s' FAILED: %s", algo.getName(), e.getMessage());
                logger.raw("");
            }
        }

        printComparisonTable(results, digits);
        printSummary(results, digits);

        return results;
    }

    private void printComparisonTable(List<AlgorithmResult> results, int digits) {
        logger.raw("");
        logger.raw(repeat("=", 80));
        logger.raw("  COMPARISON TABLE (%d digits)", digits);
        logger.raw(repeat("=", 80));
        logger.raw("");
        logger.raw("  %-30s %12s %10s %12s %10s",
                "Algorithm", "Time (ms)", "Correct", "Terms", "Digits/ms");
        logger.raw("  " + repeat("-", 76));

        AlgorithmResult fastest = null;

        for (AlgorithmResult r : results) {
            logger.raw("  %-30s %12.3f %10d %12d %10.2f",
                    r.getAlgorithmName(),
                    r.getComputationTimeMs(),
                    r.getCorrectDigits(),
                    r.getTermsComputed(),
                    r.getVelocity());

            if (fastest == null || r.getComputationTimeNanos() < fastest.getComputationTimeNanos()) {
                fastest = r;
            }
        }

        logger.raw("  " + repeat("-", 76));
        logger.raw("");

        if (fastest != null && results.size() > 1) {
            logger.raw("  FASTEST: %s (%.3f ms)", fastest.getAlgorithmName(), fastest.getComputationTimeMs());

            for (AlgorithmResult r : results) {
                if (r != fastest) {
                    double ratio = r.getComputationTimeMs() / fastest.getComputationTimeMs();
                    logger.raw("    %s is %.1fx slower", r.getAlgorithmName(), ratio);
                }
            }
        }
    }

    private static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private void printSummary(List<AlgorithmResult> results, int digits) {
        logger.raw("");
        logger.raw(repeat("=", 80));
        logger.raw("  ACCURACY SUMMARY");
        logger.raw(repeat("=", 80));
        logger.raw("");

        for (AlgorithmResult r : results) {
            int verifiable = Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            boolean perfect = r.getCorrectDigits() >= verifiable;
            String status = perfect ? "PASS" : "PARTIAL";
            logger.raw("  [%7s] %-30s -> %d / %d digits correct",
                    status, r.getAlgorithmName(), r.getCorrectDigits(), digits);
        }

        logger.raw("");
        logger.raw(repeat("=", 80));
    }
}
