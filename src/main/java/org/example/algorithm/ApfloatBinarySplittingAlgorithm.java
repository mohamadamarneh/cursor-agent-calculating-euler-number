package org.example.algorithm;

import org.apfloat.Apfloat;
import org.apfloat.Apint;
import org.apfloat.ApintMath;
import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;

/**
 * Computes e to arbitrary precision using Apfloat's arbitrary-precision integers,
 * parallelized with ForkJoinPool.
 * <p>
 * This algorithm has NO digit-count ceiling. It replaces java.math.BigInteger
 * (which caps at ~646M decimal digits) with org.apfloat.Apint, whose internal
 * representation is bounded only by available memory. Apfloat also uses
 * FFT-based multiplication — O(n log n) vs BigInteger's Toom-Cook O(n^1.465) —
 * which is dramatically faster for numbers with hundreds of millions of digits.
 * <p>
 * Architecture for 1 billion+ digits:
 * <ul>
 *   <li>Binary splitting produces exact integers T and Q using Apint</li>
 *   <li>Final division is integer-only: quotient = T * 10^(D+50) / Q</li>
 *   <li>Result string is written directly to a file (too large for console)</li>
 *   <li>ForkJoinPool handles high-level parallelism; Apfloat's FFT is single-threaded
 *       per operation to avoid over-subscription</li>
 * </ul>
 * <p>
 * Memory estimate: ~12 bytes per digit of e requested (for T, Q, and intermediates).
 * 1B digits ≈ 12 GB; run with {@code -Xmx16g} or higher.
 */
public class ApfloatBinarySplittingAlgorithm implements EulerAlgorithm {

    private static final int SEQUENTIAL_THRESHOLD = 500;
    private static final Apint APINT_ONE = new Apint(1);

    private final ComputationLogger logger;
    private final int parallelism;

    public ApfloatBinarySplittingAlgorithm(ComputationLogger logger, int parallelism) {
        this.logger = logger;
        this.parallelism = parallelism;
    }

    @Override
    public String getName() {
        return "Apfloat Binary Splitting (Parallel)";
    }

    @Override
    public String getDescription() {
        return "Parallel binary splitting with Apfloat FFT-based arithmetic (" + parallelism + " threads) — no digit limit";
    }

    @Override
    public AlgorithmResult compute(int digits) {
        long startTime = System.nanoTime();
        long numTerms = estimateTerms(digits);

        logger.info("[Apfloat BS] Starting: %,d terms for %,d digits, parallelism=%d",
                numTerms, digits, parallelism);
        logger.info("[Apfloat BS] Estimated memory: ~%d MB",
                (long) digits * 12 / 1_000_000);

        // Phase 1: Binary splitting with Apint
        long splitStart = System.nanoTime();
        Apint[] tq;

        ForkJoinPool pool = new ForkJoinPool(parallelism);
        try {
            tq = pool.invoke(new ApintSplitTask(0, (int) numTerms, logger, numTerms));
        } finally {
            pool.shutdown();
        }

        Apint T = tq[0];
        Apint Q = tq[1];
        long splitTime = System.nanoTime() - splitStart;

        logger.info("[Apfloat BS] Split phase complete: %.3f s", splitTime / 1e9);

        // Phase 2: Integer-only division via scaling
        //   quotient = T * 10^(D+50) / Q  (exact integer division gives D+50 digits)
        long divStart = System.nanoTime();
        long extraDigits = 50;
        long totalPrecision = (long) digits + extraDigits;

        logger.info("[Apfloat BS] Computing 10^%,d for scaling...", totalPrecision);
        Apint tenPow = ApintMath.pow(new Apint(10), totalPrecision);

        logger.info("[Apfloat BS] Scaling numerator (T * 10^%,d)...", totalPrecision);
        Apint scaledT = T.multiply(tenPow);

        // Release T and tenPow to free memory before the division
        T = null;
        tenPow = null;

        logger.info("[Apfloat BS] Computing integer quotient...");
        Apint quotient = scaledT.divide(Q);

        // Release intermediates
        scaledT = null;
        Q = null;

        long divTime = System.nanoTime() - divStart;
        logger.info("[Apfloat BS] Division phase complete: %.3f s", divTime / 1e9);

        // Phase 3: Format result and write to file
        long fmtStart = System.nanoTime();
        logger.info("[Apfloat BS] Converting quotient to string...");

        String qStr = quotient.toString(true);
        quotient = null; // release

        // Build decimal string: e.g. "271828..." → "2.71828..."
        String valueStr;
        String outputFile = "e_" + digits + "_digits.txt";

        if (qStr.length() <= digits + 2) {
            StringBuilder sb = new StringBuilder(qStr.length() + 1);
            sb.append(qStr.charAt(0));
            sb.append('.');
            sb.append(qStr, 1, Math.min(qStr.length(), digits + 1));
            valueStr = sb.toString();
        } else {
            StringBuilder sb = new StringBuilder(digits + 2);
            sb.append(qStr.charAt(0));
            sb.append('.');
            sb.append(qStr, 1, digits + 1);
            valueStr = sb.toString();
        }

        // Write full result to file (too large for console/log)
        try (PrintWriter pw = new PrintWriter(new BufferedWriter(new FileWriter(outputFile), 1 << 20))) {
            pw.print(valueStr);
            logger.info("[Apfloat BS] Full result written to: %s", outputFile);
        } catch (IOException e) {
            logger.error("[Apfloat BS] Failed to write result file: %s", e.getMessage());
        }

        long fmtTime = System.nanoTime() - fmtStart;
        logger.info("[Apfloat BS] Format/write phase: %.3f s", fmtTime / 1e9);

        // Phase 4: Accuracy verification against reference (first ~23K digits)
        long correctDigits = -1;
        if (EulerReference.MAX_REFERENCE_DIGITS > 0 && valueStr.length() > 2) {
            int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            int substringLen = Math.min(valueStr.length(), verifyDigits + 20);
            java.math.BigDecimal bdValue = new java.math.BigDecimal(valueStr.substring(0, substringLen));
            correctDigits = EulerReference.countCorrectDigits(bdValue, verifyDigits);
            logger.info("[Apfloat BS] Accuracy: %,d / %,d verifiable digits correct", correctDigits, verifyDigits);
        }

        long totalTime = System.nanoTime() - startTime;
        logger.info("[Apfloat BS] TOTAL TIME: %.3f s", totalTime / 1e9);
        logger.info("[Apfloat BS] Full result also saved to: %s", outputFile);

        return new AlgorithmResult(getName(), null, valueStr,
                digits, totalTime, numTerms, correctDigits);
    }

    static long estimateTerms(long digits) {
        double target = digits * Math.log(10) + 10;
        double logFact = 0;
        long n = 1;
        while (logFact < target) {
            n++;
            logFact += Math.log(n);
        }
        return n + 10;
    }

    /**
     * ForkJoinPool task using Apint (FFT-based multiplication, no size limit).
     * Logs progress at multiple granularity levels so long-running computations
     * (1B+ digits) report meaningful progress throughout.
     */
    private static class ApintSplitTask extends RecursiveTask<Apint[]> {
        private final int lo, hi;
        private final ComputationLogger logger;
        private final long totalTerms;
        private final long splitStartNanos;

        ApintSplitTask(int lo, int hi, ComputationLogger logger, long totalTerms) {
            this(lo, hi, logger, totalTerms, System.nanoTime());
        }

        ApintSplitTask(int lo, int hi, ComputationLogger logger, long totalTerms, long splitStartNanos) {
            this.lo = lo;
            this.hi = hi;
            this.logger = logger;
            this.totalTerms = totalTerms;
            this.splitStartNanos = splitStartNanos;
        }

        @Override
        protected Apint[] compute() {
            if (hi - lo <= SEQUENTIAL_THRESHOLD) {
                return splitSequential(lo, hi);
            }

            int mid = (lo + hi) / 2;
            ApintSplitTask leftTask = new ApintSplitTask(lo, mid, logger, totalTerms, splitStartNanos);
            ApintSplitTask rightTask = new ApintSplitTask(mid, hi, logger, totalTerms, splitStartNanos);

            leftTask.fork();
            Apint[] rightResult = rightTask.compute();
            Apint[] leftResult = leftTask.join();

            Apint[] merged = merge(leftResult, rightResult);

            long range = (long)(hi - lo);
            double elapsed = (System.nanoTime() - splitStartNanos) / 1e9;

            if (range > totalTerms / 2) {
                // Top-level merge (the final one) — always log
                logger.info("[Apfloat BS] Split COMPLETE: merged [%,d, %,d) — %.1f s elapsed",
                        lo, hi, elapsed);
            } else if (range > totalTerms / 4) {
                // 2nd level — two of these merges happen
                double pct = 100.0 * range / totalTerms;
                logger.info("[Apfloat BS] Merged ~%.0f%% [%,d, %,d) on %s — %.1f s elapsed",
                        pct, lo, hi, Thread.currentThread().getName(), elapsed);
            } else if (range > totalTerms / 16) {
                // 3rd-4th level — report progress with percentage
                double pct = 100.0 * range / totalTerms;
                logger.info("[Apfloat BS] Merged ~%.0f%% [%,d, %,d) on %s — %.1f s",
                        pct, lo, hi, Thread.currentThread().getName(), elapsed);
            } else if (range > totalTerms / 64) {
                // 5th-6th level — lighter logging
                logger.debug("[Apfloat BS] Merged [%,d, %,d) on %s — %.1f s",
                        lo, hi, Thread.currentThread().getName(), elapsed);
            }

            return merged;
        }
    }

    /**
     * Sequential computation for leaf ranges using iterative accumulation.
     * Avoids deep recursion and reduces Apint object creation.
     */
    private static Apint[] splitSequential(int lo, int hi) {
        Apint t = APINT_ONE;
        Apint q = (lo <= 1) ? APINT_ONE : new Apint(lo);

        for (int k = lo + 1; k < hi; k++) {
            Apint kVal = new Apint(k);
            t = t.multiply(kVal).add(APINT_ONE);
            q = q.multiply(kVal);
        }

        return new Apint[]{t, q};
    }

    private static Apint[] merge(Apint[] left, Apint[] right) {
        Apint tL = left[0], qL = left[1];
        Apint tR = right[0], qR = right[1];
        Apint t = tL.multiply(qR).add(tR);
        Apint q = qL.multiply(qR);
        return new Apint[]{t, q};
    }
}
