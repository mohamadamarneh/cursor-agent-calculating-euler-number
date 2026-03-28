package org.example.algorithm;

import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Computes e using the Taylor series expansion: e = sum(1/k!, k=0..N).
 * <p>
 * Sequential implementation using BigDecimal arithmetic with iterative
 * term computation: term(k) = term(k-1) / k. This avoids recomputing
 * factorials from scratch and minimizes rounding error via guard digits.
 */
public class TaylorSeriesAlgorithm implements EulerAlgorithm {

    private final ComputationLogger logger;

    public TaylorSeriesAlgorithm(ComputationLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "Taylor Series (Sequential)";
    }

    @Override
    public String getDescription() {
        return "Iterative BigDecimal Taylor series: e = sum(1/k!) with guard digits";
    }

    @Override
    public AlgorithmResult compute(long digits) {
        if (digits > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Taylor series is limited to ~2B digits. Use scalable algorithm.");
        }
        int d = (int) digits;
        long startTime = System.nanoTime();
        int guardDigits = 20;
        MathContext mc = new MathContext(d + guardDigits, RoundingMode.HALF_EVEN);

        int numTerms = estimateTerms(d);
        logger.info("[Taylor Series] Computing %d terms for %d digits (guard=%d)",
                numTerms, d, guardDigits);

        BigDecimal sum = BigDecimal.ONE;
        BigDecimal term = BigDecimal.ONE;
        int progressInterval = Math.max(1, numTerms / 10);

        for (int k = 1; k <= numTerms; k++) {
            term = term.divide(BigDecimal.valueOf(k), mc);
            sum = sum.add(term, mc);

            if (k % progressInterval == 0) {
                int correct = EulerReference.countCorrectDigits(sum, d);
                double elapsed = (System.nanoTime() - startTime) / 1_000_000.0;
                logger.info("[Taylor Series] Progress: term %d/%d | %d correct digits | %.1f ms",
                        k, numTerms, correct, elapsed);
            }
        }

        sum = sum.round(new MathContext(d + 1, RoundingMode.HALF_EVEN));

        long totalTime = System.nanoTime() - startTime;
        int correctDigits = EulerReference.countCorrectDigits(sum, d);

        logger.info("[Taylor Series] Completed: %d correct digits in %.3f ms",
                correctDigits, totalTime / 1_000_000.0);

        return new AlgorithmResult(getName(), sum, d, totalTime, numTerms, correctDigits);
    }

    /**
     * Estimates the number of Taylor series terms needed for D decimal digits.
     * We need N such that 1/N! < 10^(-D), i.e., log(N!) > D*ln(10).
     */
    static int estimateTerms(int digits) {
        double target = digits * Math.log(10) + 10;
        double logFact = 0;
        int n = 1;
        while (logFact < target) {
            n++;
            logFact += Math.log(n);
        }
        return n + 5;
    }
}
