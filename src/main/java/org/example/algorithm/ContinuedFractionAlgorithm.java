package org.example.algorithm;

import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Computes e using its regular continued fraction representation.
 * <p>
 * e = [2; 1, 2, 1, 1, 4, 1, 1, 6, 1, 1, 8, ...]
 * <p>
 * The partial quotients follow the pattern: a_0 = 2, and for i >= 1:
 *   a_i = 2*((i+1)/3)  when  i % 3 == 2
 *   a_i = 1             otherwise
 * <p>
 * Uses the classical convergent recurrence with BigInteger numerators
 * and denominators, then performs a single final BigDecimal division.
 */
public class ContinuedFractionAlgorithm implements EulerAlgorithm {

    private final ComputationLogger logger;

    public ContinuedFractionAlgorithm(ComputationLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "Continued Fraction";
    }

    @Override
    public String getDescription() {
        return "Regular continued fraction [2; 1,2,1,1,4,1,1,6,...] with BigInteger convergents";
    }

    @Override
    public AlgorithmResult compute(long digits) {
        if (digits > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Continued fraction is limited to ~2B digits. Use scalable algorithm.");
        }
        int d = (int) digits;
        long startTime = System.nanoTime();
        int numTerms = estimateTerms(d);

        logger.info("[Continued Fraction] Computing %d convergent terms for %d digits", numTerms, d);

        BigInteger hPrev = BigInteger.ONE;
        BigInteger hCurr = BigInteger.valueOf(2);
        BigInteger kPrev = BigInteger.ZERO;
        BigInteger kCurr = BigInteger.ONE;

        int progressInterval = Math.max(1, numTerms / 10);

        for (int i = 1; i <= numTerms; i++) {
            BigInteger a = getPartialQuotient(i);

            BigInteger hNext = a.multiply(hCurr).add(hPrev);
            BigInteger kNext = a.multiply(kCurr).add(kPrev);

            hPrev = hCurr;
            hCurr = hNext;
            kPrev = kCurr;
            kCurr = kNext;

            if (i % progressInterval == 0) {
                double elapsed = (System.nanoTime() - startTime) / 1_000_000.0;
                logger.info("[Continued Fraction] Progress: term %d/%d | denominator has %d digits | %.1f ms",
                        i, numTerms, kCurr.toString().length(), elapsed);
            }
        }

        logger.info("[Continued Fraction] Convergent: numerator %d digits, denominator %d digits",
                hCurr.toString().length(), kCurr.toString().length());

        long divStart = System.nanoTime();
        MathContext mc = new MathContext(d + 20, RoundingMode.HALF_EVEN);
        BigDecimal value = new BigDecimal(hCurr).divide(new BigDecimal(kCurr), mc);
        value = value.round(new MathContext(d + 1, RoundingMode.HALF_EVEN));
        long divTime = System.nanoTime() - divStart;

        logger.info("[Continued Fraction] Division completed in %.3f ms", divTime / 1_000_000.0);

        long totalTime = System.nanoTime() - startTime;
        int correctDigits = EulerReference.countCorrectDigits(value, d);

        logger.info("[Continued Fraction] Completed: %d correct digits in %.3f ms",
                correctDigits, totalTime / 1_000_000.0);

        return new AlgorithmResult(getName(), value, d, totalTime, numTerms, correctDigits);
    }

    /**
     * Returns the i-th partial quotient (i >= 1) of the regular CF for e.
     */
    private static BigInteger getPartialQuotient(int i) {
        if (i % 3 == 2) {
            return BigInteger.valueOf(2L * ((i + 1) / 3));
        }
        return BigInteger.ONE;
    }

    /**
     * Estimates terms needed. For D digits, the convergent denominators must
     * satisfy log10(k_n) > D/2. Using the growth rate of the CF of e:
     * log10(k_n) ~ (n/3) * log10(2n/3), we solve for n.
     * We use a generous 2*D + 100 for safety.
     */
    static int estimateTerms(int digits) {
        return 2 * digits + 100;
    }
}
