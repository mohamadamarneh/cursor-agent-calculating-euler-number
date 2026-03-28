package org.example.algorithm;

/**
 * Common interface for all Euler's number computation algorithms.
 */
public interface EulerAlgorithm {

    String getName();

    String getDescription();

    AlgorithmResult compute(long digits);
}
