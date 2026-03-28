package org.example.algorithm;

import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/**
 * Estimates e via multi-threaded Monte Carlo simulation.
 * <p>
 * Method: Generate uniform random numbers in [0,1] and count how many are
 * needed until their sum exceeds 1. The expected value of this count is e.
 * <p>
 * Repeat many trials and average the counts. By the CLT, the estimation
 * error is ~0.87/sqrt(N) for N trials, so this method is inherently limited
 * to a few decimal digits regardless of the number of trials. It is included
 * for algorithmic comparison rather than practical high-precision computation.
 */
public class MonteCarloAlgorithm implements EulerAlgorithm {

    private static final int MAX_TRIALS = 50_000_000;

    private final ComputationLogger logger;
    private final int numThreads;

    public MonteCarloAlgorithm(ComputationLogger logger, int numThreads) {
        this.logger = logger;
        this.numThreads = numThreads;
    }

    @Override
    public String getName() {
        return "Monte Carlo Simulation";
    }

    @Override
    public String getDescription() {
        return "Multi-threaded Monte Carlo (sum-exceeds-1 method) with " + numThreads + " threads";
    }

    @Override
    public AlgorithmResult compute(long digits) {
        int d = (int) Math.min(digits, Integer.MAX_VALUE);
        long startTime = System.nanoTime();

        int totalTrials = Math.min(MAX_TRIALS, (int) Math.min(
                (long) Math.pow(10, Math.min(2.0 * d + 2, 8)), Integer.MAX_VALUE));
        int trialsPerThread = totalTrials / numThreads;

        logger.info("[Monte Carlo] Starting %,d trials across %d threads", totalTrials, numThreads);
        if (d > 5) {
            logger.warn("[Monte Carlo] Precision limited to ~4-5 digits due to statistical nature");
        }

        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        List<Future<long[]>> futures = new ArrayList<>();

        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            final int trials = (t == numThreads - 1)
                    ? totalTrials - trialsPerThread * (numThreads - 1)
                    : trialsPerThread;

            futures.add(executor.submit(() -> {
                long totalCount = 0;
                ThreadLocalRandom rng = ThreadLocalRandom.current();

                for (int i = 0; i < trials; i++) {
                    double sum = 0;
                    int count = 0;
                    while (sum <= 1.0) {
                        sum += rng.nextDouble();
                        count++;
                    }
                    totalCount += count;
                }

                logger.debug("[Monte Carlo] Thread-%d completed %,d trials (sum=%,d)",
                        threadId, trials, totalCount);
                return new long[]{totalCount, trials};
            }));
        }

        long grandTotal = 0;
        long grandTrials = 0;
        try {
            for (Future<long[]> f : futures) {
                long[] r = f.get();
                grandTotal += r[0];
                grandTrials += r[1];
            }
        } catch (InterruptedException | ExecutionException e) {
            logger.error("[Monte Carlo] Thread execution failed: %s", e.getMessage());
            executor.shutdownNow();
            throw new RuntimeException("Monte Carlo computation failed", e);
        }
        executor.shutdown();

        double estimate = (double) grandTotal / grandTrials;
        double expectedError = 0.87 / Math.sqrt(grandTrials);

        MathContext mc = new MathContext(d + 1, RoundingMode.HALF_EVEN);
        BigDecimal value = new BigDecimal(estimate).round(mc);

        long totalTime = System.nanoTime() - startTime;
        int correctDigits = EulerReference.countCorrectDigits(value, d);

        logger.info("[Monte Carlo] Estimate: %.15f (expected error: %.2e)", estimate, expectedError);
        logger.info("[Monte Carlo] Completed: %d correct digits in %.3f ms (%,d trials)",
                correctDigits, totalTime / 1_000_000.0, grandTrials);

        return new AlgorithmResult(getName(), value, d, totalTime, (int) grandTrials, correctDigits);
    }
}
