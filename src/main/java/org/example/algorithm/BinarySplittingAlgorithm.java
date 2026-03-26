package org.example.algorithm;

import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;

/**
 * Computes e via binary splitting of the Taylor series, parallelized with ForkJoinPool.
 * <p>
 * Binary splitting converts the summation e = sum(1/k!, k=0..N) into a single
 * rational number T/Q using divide-and-conquer on BigIntegers, then performs one
 * final high-precision division.
 * <p>
 * For digit counts above ~300M, BigDecimal.divide() overflows because its internal
 * bigMultiplyPowerTen creates intermediates exceeding BigInteger's MAX_MAG_LENGTH
 * (67,108,865 ints ≈ 646M decimal digits). This implementation detects that case
 * and falls back to a chunked long-division that stays within the limit.
 * <p>
 * Hard ceiling: ~640M digits. For 1B+, use {@code ApfloatBinarySplittingAlgorithm}.
 */
public class BinarySplittingAlgorithm implements EulerAlgorithm {

    private static final int SEQUENTIAL_THRESHOLD = 80;

    /**
     * BigInteger's internal int[] has max length ~67.1M. A number with D decimal
     * digits needs D * log2(10) / 32 ≈ D * 0.1038 ints. During chunked division,
     * the intermediate (remainder * 10^chunk) must fit, so:
     *   (digits + chunk) * 0.1038 < 65,000,000  (with safety margin)
     * We solve for the max safe single-division threshold.
     */
    private static final long BIGDECIMAL_DIVIDE_SAFE_LIMIT = 300_000_000L;
    private static final long BIGINTEGER_HARD_LIMIT = 640_000_000L;

    private final ComputationLogger logger;
    private final int parallelism;

    public BinarySplittingAlgorithm(ComputationLogger logger, int parallelism) {
        this.logger = logger;
        this.parallelism = parallelism;
    }

    @Override
    public String getName() {
        return "Binary Splitting (Parallel)";
    }

    @Override
    public String getDescription() {
        return "Parallel binary splitting with ForkJoinPool (" + parallelism + " threads), BigInteger";
    }

    @Override
    public AlgorithmResult compute(int digits) {
        if (digits > BIGINTEGER_HARD_LIMIT) {
            throw new IllegalArgumentException(
                    "BigInteger cannot hold " + digits + " digits. Use ApfloatBinarySplittingAlgorithm for >640M.");
        }

        long startTime = System.nanoTime();
        int numTerms = estimateTerms(digits);

        logger.info("[Binary Splitting] Starting: %d terms for %d digits, parallelism=%d",
                numTerms, digits, parallelism);

        // Phase 1: Binary splitting to compute T and Q as BigIntegers
        long splitStart = System.nanoTime();
        BigInteger[] tq;

        ForkJoinPool pool = new ForkJoinPool(parallelism);
        try {
            tq = pool.invoke(new SplitTask(0, numTerms));
        } finally {
            pool.shutdown();
        }

        BigInteger T = tq[0];
        BigInteger Q = tq[1];
        long splitTime = System.nanoTime() - splitStart;

        int tDigits = T.bitLength() * 3 / 10 + 1; // fast approximation
        int qDigits = Q.bitLength() * 3 / 10 + 1;
        logger.info("[Binary Splitting] Split phase: %.3f s | T ~%d digits, Q ~%d digits",
                splitTime / 1e9, tDigits, qDigits);

        // Phase 2: Division — choose strategy based on size
        long divStart = System.nanoTime();
        String valueStr;

        if (digits <= BIGDECIMAL_DIVIDE_SAFE_LIMIT) {
            logger.info("[Binary Splitting] Using direct BigDecimal.divide (within safe range)");
            MathContext mc = new MathContext(digits + 20, RoundingMode.HALF_EVEN);
            BigDecimal value = new BigDecimal(T).divide(new BigDecimal(Q), mc);
            value = value.round(new MathContext(digits + 1, RoundingMode.HALF_EVEN));
            valueStr = value.toPlainString();
        } else {
            logger.info("[Binary Splitting] Using chunked long-division (digits=%d > safe limit %d)",
                    digits, BIGDECIMAL_DIVIDE_SAFE_LIMIT);
            valueStr = chunkedDivide(T, Q, digits);
        }

        long divTime = System.nanoTime() - divStart;
        logger.info("[Binary Splitting] Division phase: %.3f s", divTime / 1e9);

        // Phase 3: Write result to file for large computations
        if (digits > 1_000_000) {
            String outputFile = "e_" + digits + "_digits.txt";
            long writeStart = System.nanoTime();
            try (PrintWriter pw = new PrintWriter(new BufferedWriter(new FileWriter(outputFile), 1 << 20))) {
                pw.print(valueStr);
                logger.info("[Binary Splitting] Full result written to: %s (%.3f s)",
                        outputFile, (System.nanoTime() - writeStart) / 1e9);
            } catch (IOException e) {
                logger.error("[Binary Splitting] Failed to write result file: %s", e.getMessage());
            }
        }

        long totalTime = System.nanoTime() - startTime;

        int correctDigits = 0;
        if (EulerReference.MAX_REFERENCE_DIGITS > 0) {
            int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            int substringLen = Math.min(valueStr.length(), verifyDigits + 20);
            BigDecimal bdValue = new BigDecimal(valueStr.substring(0, substringLen));
            correctDigits = EulerReference.countCorrectDigits(bdValue, verifyDigits);
        }

        logger.info("[Binary Splitting] Completed in %.3f s (%d verifiable digits correct)",
                totalTime / 1e9, correctDigits);

        return new AlgorithmResult(getName(), null, valueStr,
                digits, totalTime, numTerms, correctDigits);
    }

    /**
     * Divides T/Q producing D decimal digits using iterative long division.
     * Each chunk is sized so that (remainder * 10^chunk) stays within BigInteger's
     * internal array limit (~67M ints ≈ 645M decimal digits).
     */
    private String chunkedDivide(BigInteger T, BigInteger Q, int digits) {
        int qDecDigits = (int) ((Q.bitLength() * Math.log(2) / Math.log(10)) + 1);
        int maxChunkDigits = 620_000_000 - qDecDigits; // conservative to keep intermediate < 645M digits
        if (maxChunkDigits <= 0) {
            throw new IllegalStateException("Q is too large for chunked BigInteger division");
        }

        StringBuilder result = new StringBuilder(digits + 10);

        // Integer part
        BigInteger[] dr = T.divideAndRemainder(Q);
        result.append(dr[0].toString());
        result.append('.');

        BigInteger remainder = dr[1];
        int digitsRemaining = digits;
        int chunkNum = 0;

        while (digitsRemaining > 0) {
            int thisChunk = Math.min(maxChunkDigits, digitsRemaining);
            chunkNum++;

            logger.info("[Binary Splitting] Chunk %d: computing %d digits (remaining: %d)...",
                    chunkNum, thisChunk, digitsRemaining);

            long chunkStart = System.nanoTime();
            BigInteger scale = BigInteger.TEN.pow(thisChunk);
            BigInteger scaled = remainder.multiply(scale);
            BigInteger[] qr = scaled.divideAndRemainder(Q);

            String chunkStr = qr[0].toString();
            // Pad with leading zeros if the quotient has fewer digits than expected
            int padding = thisChunk - chunkStr.length();
            for (int i = 0; i < padding; i++) {
                result.append('0');
            }
            result.append(chunkStr);

            remainder = qr[1];
            digitsRemaining -= thisChunk;

            logger.info("[Binary Splitting] Chunk %d done: %.3f s",
                    chunkNum, (System.nanoTime() - chunkStart) / 1e9);
        }

        return result.toString();
    }

    static int estimateTerms(int digits) {
        double target = digits * Math.log(10) + 10;
        double logFact = 0;
        int n = 1;
        while (logFact < target) {
            n++;
            logFact += Math.log(n);
        }
        return n + 10;
    }

    private static class SplitTask extends RecursiveTask<BigInteger[]> {
        private final int lo, hi;

        SplitTask(int lo, int hi) {
            this.lo = lo;
            this.hi = hi;
        }

        @Override
        protected BigInteger[] compute() {
            if (hi - lo <= SEQUENTIAL_THRESHOLD) {
                return splitSequential(lo, hi);
            }

            int mid = (lo + hi) / 2;
            SplitTask leftTask = new SplitTask(lo, mid);
            SplitTask rightTask = new SplitTask(mid, hi);

            leftTask.fork();
            BigInteger[] rightResult = rightTask.compute();
            BigInteger[] leftResult = leftTask.join();

            return merge(leftResult, rightResult);
        }
    }

    private static BigInteger[] splitSequential(int lo, int hi) {
        if (hi - lo == 1) {
            BigInteger q = (lo <= 1) ? BigInteger.ONE : BigInteger.valueOf(lo);
            return new BigInteger[]{BigInteger.ONE, q};
        }

        int mid = (lo + hi) / 2;
        BigInteger[] left = splitSequential(lo, mid);
        BigInteger[] right = splitSequential(mid, hi);
        return merge(left, right);
    }

    private static BigInteger[] merge(BigInteger[] left, BigInteger[] right) {
        BigInteger tL = left[0], qL = left[1];
        BigInteger tR = right[0], qR = right[1];
        BigInteger t = tL.multiply(qR).add(tR);
        BigInteger q = qL.multiply(qR);
        return new BigInteger[]{t, q};
    }
}
