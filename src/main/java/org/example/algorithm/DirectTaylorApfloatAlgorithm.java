package org.example.algorithm;

import org.apfloat.Apfloat;
import org.apfloat.ApfloatContext;
import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.io.BufferedWriter;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * Computes e by direct high-precision summation of the Taylor series
 * e = sum 1/k! using Apfloat — no binary splitting, no explicit rational T/Q.
 * Guard digits limit rounding error; runtime is much worse than binary splitting at large D.
 */
public class DirectTaylorApfloatAlgorithm implements EulerAlgorithm {

    private static final long GUARD_DIGITS = 30;

    private final ComputationLogger logger;

    public DirectTaylorApfloatAlgorithm(ComputationLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "Direct Taylor Sum (Apfloat)";
    }

    @Override
    public String getDescription() {
        return "Sequential Apfloat Taylor series e = sum 1/k! at fixed precision (no T/Q binary splitting)";
    }

    @Override
    public AlgorithmResult compute(long digits) {
        if (digits <= 0) {
            throw new IllegalArgumentException("digits must be positive");
        }

        long startTime = System.nanoTime();
        long numTerms = ScalableApfloatAlgorithm.estimateTerms(digits);

        long workingPrec = digits + GUARD_DIGITS;
        configureContext();

        logger.info("[Direct Taylor Apfloat] Terms ~ %,d for %,d digits (working precision %,d decimal digits)",
                numTerms, digits, workingPrec);

        Apfloat sum = new Apfloat(1, workingPrec);
        Apfloat term = new Apfloat(1, workingPrec);

        long progressInterval = Math.max(1L, numTerms / 20);

        for (long k = 1; k <= numTerms; k++) {
            term = term.divide(new Apfloat(k, workingPrec));
            sum = sum.add(term);

            if (k % progressInterval == 0) {
                double elapsed = (System.nanoTime() - startTime) / 1e9;
                logger.info("[Direct Taylor Apfloat] Progress: term %,d / %,d | %.1f s",
                        k, numTerms, elapsed);
            }
        }

        sum = sum.precision(Math.min(digits + 2, sum.precision()));

        String outputFile = "e_" + digits + "_digits.txt";
        String valueStr = formatAndWriteOutput(sum, digits, outputFile);

        long totalTime = System.nanoTime() - startTime;
        long correctDigits = verifyPrefix(valueStr, digits);

        logger.info("[Direct Taylor Apfloat] Completed in %.3f s", totalTime / 1e9);

        return new AlgorithmResult(getName(), null, valueStr,
                digits, totalTime, numTerms, correctDigits);
    }

    private void configureContext() {
        ApfloatContext ctx = ApfloatContext.getContext();
        long maxMem = Runtime.getRuntime().maxMemory();
        long threshold = Math.min(maxMem / 4, 512L * 1024 * 1024);
        ctx.setMemoryThreshold(Math.max(1L, threshold));
        ctx.setNumberOfProcessors(1);
    }

    private String formatAndWriteOutput(Apfloat sum, long digits, String outputFile) {
        try {
            if (digits <= 1_900_000_000L) {
                logger.info("[Direct Taylor Apfloat] Formatting result (%,d digits)...", digits);
                String raw = sum.toString(true);
                String valueStr = trimToDigits(raw, digits);

                try (BufferedWriter bw = new BufferedWriter(new FileWriter(outputFile), 1 << 20)) {
                    bw.write(valueStr);
                }
                return valueStr;
            }

            logger.info("[Direct Taylor Apfloat] Streaming %,d digits to %s via writeTo...", digits, outputFile);
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(outputFile), 1 << 20)) {
                sum.writeTo(bw, true);
            }
            return readPreviewPrefix(outputFile);

        } catch (IOException e) {
            throw new RuntimeException("Failed to write result: " + e.getMessage(), e);
        }
    }

    private static String trimToDigits(String apfloatStr, long digits) {
        int maxLen = (int) Math.min(apfloatStr.length(), digits + 2);
        return apfloatStr.substring(0, maxLen);
    }

    private static String readPreviewPrefix(String outputFile) {
        try {
            char[] buf = new char[256];
            try (FileReader fr = new FileReader(outputFile)) {
                int n = fr.read(buf);
                if (n <= 0) return "";
                return new String(buf, 0, n);
            }
        } catch (IOException e) {
            return "";
        }
    }

    private long verifyPrefix(String valueStr, long digits) {
        if (EulerReference.MAX_REFERENCE_DIGITS <= 0 || valueStr == null || valueStr.length() < 3) {
            return -1;
        }
        try {
            int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            int substringLen = Math.min(valueStr.length(), verifyDigits + 20);
            BigDecimal bd = new BigDecimal(valueStr.substring(0, substringLen));
            return EulerReference.countCorrectDigits(bd, verifyDigits);
        } catch (Exception e) {
            logger.warn("[Direct Taylor Apfloat] Verification skipped: %s", e.getMessage());
            return -1;
        }
    }
}
