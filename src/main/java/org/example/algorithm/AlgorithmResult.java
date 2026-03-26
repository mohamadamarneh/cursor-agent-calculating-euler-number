package org.example.algorithm;

import java.math.BigDecimal;

/**
 * Holds the result of an Euler number computation, including the computed value,
 * timing information, accuracy metrics, and algorithm metadata.
 * <p>
 * Supports both small results (held in BigDecimal) and ultra-large results
 * (hundreds of millions of digits) stored only as a string.
 */
public class AlgorithmResult {

    private final String algorithmName;
    private final BigDecimal value;
    private final String valueString;
    private final long requestedDigits;
    private final long computationTimeNanos;
    private final long termsComputed;
    private final long correctDigits;

    /**
     * Constructor for results that fit in BigDecimal (up to ~640M digits).
     */
    public AlgorithmResult(String algorithmName, BigDecimal value, int requestedDigits,
                           long computationTimeNanos, int termsComputed, int correctDigits) {
        this(algorithmName, value, value != null ? value.toPlainString() : "",
                requestedDigits, computationTimeNanos, termsComputed, correctDigits);
    }

    /**
     * Constructor for ultra-large results where BigDecimal cannot hold the value.
     */
    public AlgorithmResult(String algorithmName, BigDecimal value, String valueString,
                           long requestedDigits, long computationTimeNanos,
                           long termsComputed, long correctDigits) {
        this.algorithmName = algorithmName;
        this.value = value;
        this.valueString = valueString;
        this.requestedDigits = requestedDigits;
        this.computationTimeNanos = computationTimeNanos;
        this.termsComputed = termsComputed;
        this.correctDigits = correctDigits;
    }

    public String getAlgorithmName() {
        return algorithmName;
    }

    /** May be null for ultra-large results that exceed BigDecimal capacity. */
    public BigDecimal getValue() {
        return value;
    }

    /** Always available — the decimal string representation of e. */
    public String getValueString() {
        return valueString;
    }

    public long getRequestedDigits() {
        return requestedDigits;
    }

    public long getComputationTimeNanos() {
        return computationTimeNanos;
    }

    public double getComputationTimeMs() {
        return computationTimeNanos / 1_000_000.0;
    }

    public double getComputationTimeSec() {
        return computationTimeNanos / 1_000_000_000.0;
    }

    public long getTermsComputed() {
        return termsComputed;
    }

    public long getCorrectDigits() {
        return correctDigits;
    }

    public double getVelocity() {
        double ms = getComputationTimeMs();
        return ms > 0 ? correctDigits / ms : 0;
    }
}
