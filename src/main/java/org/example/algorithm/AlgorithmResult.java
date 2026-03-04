package org.example.algorithm;

import java.math.BigDecimal;

/**
 * Holds the result of an Euler number computation, including the computed value,
 * timing information, accuracy metrics, and algorithm metadata.
 */
public class AlgorithmResult {

    private final String algorithmName;
    private final BigDecimal value;
    private final int requestedDigits;
    private final long computationTimeNanos;
    private final int termsComputed;
    private final int correctDigits;

    public AlgorithmResult(String algorithmName, BigDecimal value, int requestedDigits,
                           long computationTimeNanos, int termsComputed, int correctDigits) {
        this.algorithmName = algorithmName;
        this.value = value;
        this.requestedDigits = requestedDigits;
        this.computationTimeNanos = computationTimeNanos;
        this.termsComputed = termsComputed;
        this.correctDigits = correctDigits;
    }

    public String getAlgorithmName() {
        return algorithmName;
    }

    public BigDecimal getValue() {
        return value;
    }

    public int getRequestedDigits() {
        return requestedDigits;
    }

    public long getComputationTimeNanos() {
        return computationTimeNanos;
    }

    public double getComputationTimeMs() {
        return computationTimeNanos / 1_000_000.0;
    }

    public int getTermsComputed() {
        return termsComputed;
    }

    public int getCorrectDigits() {
        return correctDigits;
    }

    /**
     * Digits computed per millisecond — a measure of computation velocity.
     */
    public double getVelocity() {
        double ms = getComputationTimeMs();
        return ms > 0 ? correctDigits / ms : 0;
    }
}
