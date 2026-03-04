package org.example.algorithm;

import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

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
 * final high-precision division. This dramatically reduces the number of large-number
 * multiplications compared to iterative BigDecimal accumulation.
 * <p>
 * The recursion:
 * <pre>
 *   Base case [a, a+1):  T=1, Q=max(a,1)
 *   Merge [a,m) + [m,b): T = T_L * Q_R + T_R,  Q = Q_L * Q_R
 * </pre>
 * The final answer is T(0,N) / Q(0,N).
 */
public class BinarySplittingAlgorithm implements EulerAlgorithm {

    private static final int SEQUENTIAL_THRESHOLD = 80;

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
        return "Parallel binary splitting with ForkJoinPool (" + parallelism + " threads)";
    }

    @Override
    public AlgorithmResult compute(int digits) {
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

        logger.info("[Binary Splitting] Split phase: %.3f ms | T has %d digits, Q has %d digits",
                splitTime / 1_000_000.0, T.toString().length(), Q.toString().length());

        // Phase 2: High-precision division T/Q -> BigDecimal
        long divStart = System.nanoTime();
        MathContext mc = new MathContext(digits + 20, RoundingMode.HALF_EVEN);
        BigDecimal value = new BigDecimal(T).divide(new BigDecimal(Q), mc);
        value = value.round(new MathContext(digits + 1, RoundingMode.HALF_EVEN));
        long divTime = System.nanoTime() - divStart;

        logger.info("[Binary Splitting] Division phase: %.3f ms", divTime / 1_000_000.0);

        long totalTime = System.nanoTime() - startTime;
        int correctDigits = EulerReference.countCorrectDigits(value, digits);

        logger.info("[Binary Splitting] Completed: %d correct digits in %.3f ms",
                correctDigits, totalTime / 1_000_000.0);

        return new AlgorithmResult(getName(), value, digits, totalTime, numTerms, correctDigits);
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

    /**
     * ForkJoinPool recursive task for parallel binary splitting.
     * Forks subtasks when the range is large enough; falls back to
     * sequential recursion for small ranges.
     */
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

    /**
     * Sequential binary splitting for small ranges (avoids ForkJoin overhead).
     */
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
        // T = T_L * Q_R + T_R;  Q = Q_L * Q_R
        BigInteger t = tL.multiply(qR).add(tR);
        BigInteger q = qL.multiply(qR);
        return new BigInteger[]{t, q};
    }
}
