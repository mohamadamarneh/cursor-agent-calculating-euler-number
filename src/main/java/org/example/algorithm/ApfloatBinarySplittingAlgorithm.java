package org.example.algorithm;

import org.apfloat.Apint;
import org.apfloat.ApintMath;
import org.example.util.ChunkedOutputWriter;
import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.io.IOException;
import java.io.Reader;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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

    /** Above this size, the result is streamed to disk instead of held as a String. */
    private static final long STREAMING_THRESHOLD_DIGITS = 50_000_000L;

    private final ComputationLogger logger;
    private final int parallelism;
    private final long chunkDigits;
    private final boolean compressOutput;

    public ApfloatBinarySplittingAlgorithm(ComputationLogger logger, int parallelism) {
        this(logger, parallelism, 0L, false);
    }

    public ApfloatBinarySplittingAlgorithm(ComputationLogger logger, int parallelism,
                                            long chunkDigits, boolean compressOutput) {
        this.logger = logger;
        this.parallelism = parallelism;
        this.chunkDigits = chunkDigits;
        this.compressOutput = compressOutput;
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
    public AlgorithmResult compute(long digits) {
        long startTime = System.nanoTime();
        long numTerms = estimateTerms(digits);

        logger.info("[Apfloat BS] Starting: %,d terms for %,d digits, parallelism=%d",
                numTerms, digits, parallelism);
        logger.info("[Apfloat BS] Estimated memory: ~%d MB",
                (long) digits * 12 / 1_000_000);

        // Phase 1: Binary splitting with Apint
        long splitStart = System.nanoTime();
        Apint[] tq;

        try (ForkJoinPool pool = new ForkJoinPool(parallelism)) {
            tq = pool.invoke(new ApintSplitTask(0, (int) numTerms, logger, numTerms));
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

        // Phase 3: Format + write result
        long fmtStart = System.nanoTime();
        String valueStr;            // populated only for small results or previews
        String outputFile;
        long correctDigits = -1;

        if (digits > STREAMING_THRESHOLD_DIGITS) {
            /*
             * Large path: never materialise the full digit string in heap. Stream
             * Apint.writeTo directly into a ChunkedOutputWriter (byte buffered,
             * rotates every chunkDigits digits). We read back only the first few
             * thousand characters for verification + result preview.
             */
            final long effectiveChunk = chunkDigits > 0
                    ? chunkDigits
                    : ChunkedOutputWriter.DEFAULT_CHUNK_DIGITS;
            logger.info("[Apfloat BS] Streaming %,d digits to disk (chunk=%,d, compress=%s)...",
                    digits, effectiveChunk, compressOutput);

            Path outDir = Paths.get(".");
            String baseName = "e_digits";
            try (ChunkedOutputWriter cow = new ChunkedOutputWriter(
                    outDir, baseName, digits, effectiveChunk, compressOutput, 0, logger)) {
                quotient.writeTo(cow, true);
                cow.flush();
                outputFile = cow.getFirstChunkPath().toString();
                logger.info("[Apfloat BS] Streamed %,d digits across %d file(s); first = %s",
                        cow.getDigitsWritten(), cow.getChunkCount(), outputFile);
            } catch (IOException e) {
                throw new RuntimeException("Failed to stream result to disk", e);
            }
            quotient = null; // release — the giant Apint is no longer needed

            valueStr = readPreview(outputFile, digits);
            correctDigits = verifyFromFile(outputFile, digits);
        } else {
            /*
             * Small path (≤ 50 M digits): the full string fits in memory comfortably,
             * so we keep the old behaviour for compatibility with result previewing.
             */
            logger.info("[Apfloat BS] Converting quotient to string (%,d digits)...", digits);
            String qStr = quotient.toString(true);
            quotient = null;

            int endIdx = (int) Math.min(qStr.length(), digits + 1);
            StringBuilder sb = new StringBuilder(endIdx + 2);
            sb.append(qStr.charAt(0)).append('.').append(qStr, 1, endIdx);
            valueStr = sb.toString();
            qStr = null;

            outputFile = "e_" + digits + "_digits.txt";
            try (java.io.BufferedWriter bw = new java.io.BufferedWriter(
                    new java.io.FileWriter(outputFile), 1 << 20)) {
                bw.write(valueStr);
                logger.info("[Apfloat BS] Result written to: %s", outputFile);
            } catch (IOException e) {
                logger.error("[Apfloat BS] Failed to write result file: %s", e.getMessage());
            }

            if (EulerReference.MAX_REFERENCE_DIGITS > 0 && valueStr.length() > 2) {
                int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
                int substringLen = Math.min(valueStr.length(), verifyDigits + 20);
                BigDecimal bdValue = new BigDecimal(valueStr.substring(0, substringLen));
                correctDigits = EulerReference.countCorrectDigits(bdValue, verifyDigits);
                logger.info("[Apfloat BS] Accuracy: %,d / %,d verifiable digits correct",
                        correctDigits, verifyDigits);
            }
        }

        long fmtTime = System.nanoTime() - fmtStart;
        logger.info("[Apfloat BS] Format/write phase: %.3f s", fmtTime / 1e9);

        long totalTime = System.nanoTime() - startTime;
        logger.info("[Apfloat BS] TOTAL TIME: %.3f s", totalTime / 1e9);
        logger.info("[Apfloat BS] Output file: %s", outputFile);

        return new AlgorithmResult(getName(), null, valueStr,
                digits, totalTime, numTerms, correctDigits);
    }

    /** Verifies the first reference digits by reading only the leading bytes of the output. */
    private long verifyFromFile(String outputFile, long digits) {
        if (EulerReference.MAX_REFERENCE_DIGITS <= 0) return -1;
        try {
            int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            int want = verifyDigits + 20;
            char[] buf = new char[want];
            // Fully drain the reader — Reader.read may return fewer chars than requested.
            int total = 0;
            try (Reader r = openReader(outputFile)) {
                int n;
                while (total < want && (n = r.read(buf, total, want - total)) > 0) {
                    total += n;
                }
            }
            if (total <= 0) return -1;
            BigDecimal bd = new BigDecimal(new String(buf, 0, total));
            long correct = EulerReference.countCorrectDigits(bd, verifyDigits);
            logger.info("[Apfloat BS] Accuracy: %,d / %,d verifiable digits correct",
                    correct, verifyDigits);
            return correct;
        } catch (Exception e) {
            logger.warn("[Apfloat BS] Verification failed: %s", e.getMessage());
            return -1;
        }
    }

    private Reader openReader(String outputFile) throws IOException {
        Path p = Paths.get(outputFile);
        java.io.InputStream is = new java.io.BufferedInputStream(Files.newInputStream(p), 1 << 20);
        if (outputFile.endsWith(".gz")) {
            is = new java.util.zip.GZIPInputStream(is, 1 << 16);
        }
        return new BufferedReader(new InputStreamReader(is));
    }

    /** Reads a short preview (first 102 chars) from the first output part file. */
    private String readPreview(String outputFile, long digits) {
        try (Reader r = openReader(outputFile)) {
            char[] buf = new char[102];
            int n = r.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n);
        } catch (IOException e) {
            return "[preview unavailable]";
        }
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
