package org.example.algorithm;

import org.apfloat.ApfloatContext;
import org.apfloat.Apint;
import org.apfloat.ApintMath;
import org.example.util.CheckpointManager;
import org.example.util.ComputationLogger;
import org.example.util.EulerReference;
import org.example.util.StreamingDigitWriter;

import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;

/**
 * Scalable Euler's number computation designed for trillion+ digits.
 *
 * <h3>Architecture (each optimization targets RAM reduction)</h3>
 * <ul>
 *   <li><b>Apfloat disk-backed storage</b>: {@link ApfloatContext#setMemoryThreshold} causes
 *       Apint values exceeding the threshold to be stored on disk transparently.
 *       Large values still load into heap during FFT-based {@code multiply} — each huge
 *       multiplication needs temporary buffers proportional to operand size, so JVM heap
 *       ({@code -Xmx}) must still be large enough for the biggest merge step (often many tens
 *       of GB for multi-billion-digit runs).</li>
 *   <li><b>Segmented binary splitting</b>: The N-term Taylor series is divided into
 *       fixed-size segments, each computed independently with a ForkJoinPool and then
 *       serialized to disk. Only one segment's working set is in memory at a time.</li>
 *   <li><b>Tournament merge</b>: Segments are merged pairwise in ceil(log2(S)) rounds.
 *       Each merge loads exactly two (T,Q) pairs, computes the merged result, writes
 *       it to disk, and deletes the inputs — bounding live data to ~6 large values.</li>
 *   <li><b>Checkpointing</b>: A properties file records every completed segment and merge.
 *       On restart with {@code --resume}, finished work is skipped entirely.</li>
 *   <li><b>Streaming output</b>: The final Apint quotient is streamed to the output file
 *       via {@code Apint.writeTo(Writer)} through a {@link StreamingDigitWriter} that
 *       inserts the decimal point and caps output at the requested precision.
 *       No multi-GB String is ever created in memory.</li>
 *   <li><b>FFT multiplication</b>: Apfloat's internal FFT-based multiplication is
 *       O(n log n) versus BigInteger's Toom-Cook O(n^1.465), providing orders-of-magnitude
 *       speedup at billion+ digit scales.</li>
 *   <li><b>Disk-oriented tuning</b>: {@link #configureApfloat()} sets a low
 *       {@link ApfloatContext#setMemoryThreshold}, {@link ApfloatContext#setMaxMemoryBlockSize},
 *       {@code java.io.tmpdir}, and {@code filePath} so coefficient data spills to SSD early.
 *       <b>This does not make NTT multiply fully out-of-core</b> — operands still touch the heap
 *       during each {@code Apint.multiply}. Use {@code --mem-threshold 1} (1 MiB) for aggressive
 *       spilling (more I/O). {@link org.apfloat.FixedPrecisionApfloatHelper} applies to
 *       {@link org.apfloat.Apfloat} only, not {@link Apint}; this pipeline stays exact-integer.</li>
 * </ul>
 *
 * <h3>Disk usage</h3>
 * Intermediate files total roughly 2× the output size and are cleaned up after each
 * merge round. The final output file is approximately 1 byte per digit.
 *
 * <h3>Configuration</h3>
 * <pre>
 *   --segment-size  Terms per segment (default: auto based on heap)
 *   --work-dir      Directory for intermediate files (default: euler_work)
 *   --mem-threshold  Apfloat memory threshold in MB (default: 512)
 *   --resume        Resume from last checkpoint
 * </pre>
 */
public class ScalableApfloatAlgorithm implements EulerAlgorithm {

    private static final int SEQUENTIAL_THRESHOLD = 500;
    private static final Apint APINT_ONE = new Apint(1);
    private static final long GUARD_DIGITS = 50;

    private final ComputationLogger logger;
    private final int parallelism;
    private final long segmentSize;
    private final Path workDir;
    private final boolean resume;
    private final long memoryThresholdBytes;

    public ScalableApfloatAlgorithm(ComputationLogger logger, int parallelism,
                                     long segmentSize, String workDir,
                                     boolean resume, long memoryThresholdMB) {
        this.logger = logger;
        this.parallelism = parallelism;
        this.segmentSize = segmentSize > 0 ? segmentSize : autoSegmentSize();
        this.workDir = Paths.get(workDir);
        this.resume = resume;
        this.memoryThresholdBytes = memoryThresholdMB * 1024L * 1024L;
    }

    @Override
    public String getName() {
        return "Scalable Apfloat Binary Splitting";
    }

    @Override
    public String getDescription() {
        return String.format(
                "Segmented binary splitting with disk I/O, checkpointing, %d threads, %,d terms/segment",
                parallelism, segmentSize);
    }

    @Override
    public AlgorithmResult compute(long digits) {
        long startTime = System.nanoTime();

        configureApfloat();
        ensureWorkDir();

        long numTerms = estimateTerms(digits);
        int numSegments = (int) ((numTerms + segmentSize - 1) / segmentSize);

        CheckpointManager checkpoint = new CheckpointManager(
                workDir.resolve("checkpoint.properties"), digits, numTerms, segmentSize, numSegments);
        if (resume) {
            checkpoint.load();
            logger.info("[Scalable] Resuming from checkpoint (%d/%d segments done)",
                    checkpoint.getCompletedSegmentCount(), numSegments);
        } else {
            checkpoint.init();
        }

        logger.info("[Scalable] Configuration:");
        logger.info("[Scalable]   Digits           : %,d", digits);
        logger.info("[Scalable]   Terms            : %,d", numTerms);
        logger.info("[Scalable]   Segments         : %,d (each %,d terms)", numSegments, segmentSize);
        logger.info("[Scalable]   Work directory   : %s", workDir.toAbsolutePath());
        logger.info("[Scalable]   Mem threshold    : %,d MB (Apfloat disk-backs above this)",
                memoryThresholdBytes / (1024 * 1024));
        logger.info("[Scalable]   Parallelism      : %d threads", parallelism);
        logger.info("[Scalable]   JVM max memory   : %,d MB",
                Runtime.getRuntime().maxMemory() / (1024 * 1024));
        warnIfHeapLikelyTooSmall(digits);

        // Phase 1: Compute segments
        logger.info("[Scalable] ═══ Phase 1: Segment computation ═══");
        long segStart = System.nanoTime();
        computeSegments(numTerms, numSegments, checkpoint);
        logger.info("[Scalable] Phase 1 complete: %.1f s", (System.nanoTime() - segStart) / 1e9);

        // Phase 2: Tournament merge
        logger.info("[Scalable] ═══ Phase 2: Tournament merge ═══");
        long mergeStart = System.nanoTime();
        int finalLevel = tournamentMerge(numSegments, checkpoint);
        logger.info("[Scalable] Phase 2 complete: %.1f s", (System.nanoTime() - mergeStart) / 1e9);
        gcHintAfterHeavyStep();

        // Phase 3: Scaled division
        logger.info("[Scalable] ═══ Phase 3: Scaled division ═══");
        long divStart = System.nanoTime();
        Apint quotient = scaledDivision(digits, finalLevel, checkpoint);
        logger.info("[Scalable] Phase 3 complete: %.1f s", (System.nanoTime() - divStart) / 1e9);

        // Phase 4: Stream digits to output file
        logger.info("[Scalable] ═══ Phase 4: Streaming output ═══");
        long outStart = System.nanoTime();
        String outputFile = "e_" + digits + "_digits.txt";
        streamDigitsToFile(quotient, digits, outputFile);
        quotient = null;
        logger.info("[Scalable] Phase 4 complete: %.1f s", (System.nanoTime() - outStart) / 1e9);

        // Phase 5: Verification against reference digits
        long correctDigits = verify(outputFile, digits);

        checkpoint.setPhase("COMPLETE");
        checkpoint.save();

        long totalTime = System.nanoTime() - startTime;
        logger.info("[Scalable] TOTAL TIME: %.1f s (%.1f min)", totalTime / 1e9, totalTime / 6e10);

        String preview = readPreview(outputFile, digits);
        return new AlgorithmResult(getName(), null, preview, digits, totalTime, numTerms, correctDigits);
    }

    // ─── Configuration ────────────────────────────────────────────────────────

    /**
     * Tunes Apfloat for SSD-backed coefficient storage and parallel NTT. Disk threshold pushes
     * large {@link Apint} backing arrays to files when idle; {@link #setMaxMemoryBlockSize}
     * caps a single in-RAM block size to reduce peak allocations. Multiplication still loads
     * operands into heap for convolution — heap must fit the largest multiply working set.
     */
    private void configureApfloat() {
        try {
            ApfloatContext ctx = ApfloatContext.getContext();

            ctx.setMemoryThreshold(memoryThresholdBytes);
            ctx.setNumberOfProcessors(Math.max(1, parallelism));

            long maxHeap = Runtime.getRuntime().maxMemory();
            // Cap one apfloat memory block: leave headroom for JVM, GC, and non-Apfloat objects
            long blockCap = Math.max(4L * 1024 * 1024, Math.min(maxHeap / 8, 512L * 1024 * 1024));
            ctx.setMaxMemoryBlockSize(blockCap);

            Path tempDir = workDir.resolve("apfloat_temp");
            Files.createDirectories(tempDir);
            String tempPath = tempDir.toAbsolutePath().toString();
            System.setProperty("java.io.tmpdir", tempPath);

            try {
                ctx.setProperty(ApfloatContext.FILE_PATH, tempPath);
            } catch (org.apfloat.ApfloatConfigurationException e) {
                logger.debug("[Scalable] filePath property not set: %s", e.getMessage());
            }

            logger.info("[Scalable] Apfloat context: memThreshold=%,d MB, maxBlock=%,d MB, "
                            + "processors=%d, tempDir=%s",
                    memoryThresholdBytes / (1024 * 1024),
                    blockCap / (1024 * 1024),
                    parallelism,
                    tempPath);
        } catch (Exception e) {
            logger.warn("[Scalable] Could not fully configure ApfloatContext: %s", e.getMessage());
        }
    }

    private void ensureWorkDir() {
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            throw new RuntimeException("Cannot create work directory: " + workDir, e);
        }
    }

    /**
     * Estimates a segment size that keeps each segment's working set within ~1/8
     * of the available heap. Caps at 100M terms per segment to keep serialization
     * times reasonable.
     */
    private long autoSegmentSize() {
        long maxMem = Runtime.getRuntime().maxMemory();
        long bytesPerSegment = maxMem / 8;
        long maxDigitsPerValue = bytesPerSegment / 4;
        long k = Math.max(1_000_000L, maxDigitsPerValue / 8);
        return Math.min(k, 100_000_000L);
    }

    // ─── Phase 1: Segment computation ─────────────────────────────────────────

    private void computeSegments(long numTerms, int numSegments, CheckpointManager checkpoint) {
        checkpoint.setPhase("SEGMENTS");
        checkpoint.save();

        ForkJoinPool pool = new ForkJoinPool(parallelism);
        try {
            for (int seg = 0; seg < numSegments; seg++) {
                if (checkpoint.isSegmentDone(seg)) {
                    Path existing = dataFilePath(0, seg);
                    if (Files.exists(existing)) {
                        logger.info("[Scalable] Segment %d/%d: skipped (checkpoint, %,d MB on disk)",
                                seg + 1, numSegments, Files.size(existing) / (1024 * 1024));
                    } else {
                        logger.info("[Scalable] Segment %d/%d: skipped (checkpoint)", seg + 1, numSegments);
                    }
                    continue;
                }

                long lo = (long) seg * segmentSize;
                long hi = Math.min(lo + segmentSize, numTerms);

                long segStartNanos = System.nanoTime();
                logger.info("[Scalable] Segment %d/%d: computing terms [%,d, %,d) (%,d terms)...",
                        seg + 1, numSegments, lo, hi, hi - lo);

                Apint[] tq = pool.invoke(new LongSplitTask(lo, hi));

                Path outFile = dataFilePath(0, seg);
                serializePair(tq[0], tq[1], outFile);
                tq = null;

                double elapsed = (System.nanoTime() - segStartNanos) / 1e9;
                long fileSizeMB = Files.size(outFile) / (1024 * 1024);
                logger.info("[Scalable] Segment %d/%d: done in %.1f s (%,d MB on disk)",
                        seg + 1, numSegments, elapsed, fileSizeMB);

                checkpoint.markSegmentDone(seg);
                checkpoint.save();

                logMemoryUsage();
            }
        } catch (IOException e) {
            throw new RuntimeException("Segment computation failed", e);
        } finally {
            pool.shutdown();
        }
    }

    // ─── Phase 2: Tournament merge ────────────────────────────────────────────

    /**
     * Merges segments pairwise in a tournament bracket. Each round halves the
     * number of items. Only two (T,Q) pairs are in memory at any time; inputs
     * are deleted after each successful merge to reclaim disk space.
     *
     * @return the level index of the final merged result file
     */
    private int tournamentMerge(int numSegments, CheckpointManager checkpoint) {
        checkpoint.setPhase("MERGE");
        checkpoint.save();

        if (numSegments == 1) {
            return 0;
        }

        int currentCount = numSegments;
        int level = 0;

        while (currentCount > 1) {
            int pairs = currentCount / 2;
            int nextCount = (currentCount + 1) / 2;
            int mergeLevel = level + 1;

            logger.info("[Scalable] Merge round %d: %d items → %d (%d pair merges%s)",
                    mergeLevel, currentCount, nextCount, pairs,
                    currentCount % 2 == 1 ? " + 1 carry" : "");

            for (int i = 0; i < pairs; i++) {
                if (checkpoint.isMergeDone(mergeLevel, i)) {
                    logger.info("[Scalable]   Pair %d/%d: skipped (checkpoint)", i + 1, pairs);
                    continue;
                }

                int leftIdx = 2 * i;
                int rightIdx = 2 * i + 1;

                try {
                    long pairStart = System.nanoTime();
                    logger.info("[Scalable]   Pair %d/%d: loading [level=%d, idx=%d] and [level=%d, idx=%d]...",
                            i + 1, pairs, level, leftIdx, level, rightIdx);

                    Apint[] left = deserializePair(dataFilePath(level, leftIdx));
                    Apint[] right = deserializePair(dataFilePath(level, rightIdx));

                    /*
                     * Euler binary splitting (standard form): Q = Q_L * Q_R,
                     * T = T_L * Q_R + T_R (not T_L*Q_R + Q_L*T_R). Spill merged Q to disk before
                     * the T merge so a full merged Q is not on-heap during tL×Q_R NTT buffers.
                     */
                    logger.info("[Scalable]   Pair %d/%d: merging T=T_L*Q_R+T_R, Q=Q_L*Q_R...", i + 1, pairs);
                    Apint tL = left[0];
                    Apint qL = left[1];
                    Apint tR = right[0];
                    Apint qR = right[1];
                    left = null;
                    right = null;

                    Apint qMerged = qL.multiply(qR);
                    qL = null;
                    gcHintAfterHeavyStep();

                    Path qSpill = workDir.resolve(String.format("merge_spill_q_l%d_i%d.dat", mergeLevel, i));
                    Apint tMerged;
                    try {
                        serializeApint(qMerged, qSpill);
                        qMerged = null;
                        gcHintAfterHeavyStep();

                        tMerged = tL.multiply(qR).add(tR);
                        tL = null;
                        qR = null;
                        tR = null;

                        qMerged = deserializeApint(qSpill);
                    } finally {
                        Files.deleteIfExists(qSpill);
                    }

                    Path outPath = dataFilePath(mergeLevel, i);
                    serializePair(tMerged, qMerged, outPath);
                    tMerged = null;
                    qMerged = null;

                    Files.deleteIfExists(dataFilePath(level, leftIdx));
                    Files.deleteIfExists(dataFilePath(level, rightIdx));

                    double elapsed = (System.nanoTime() - pairStart) / 1e9;
                    long fileSizeMB = Files.size(outPath) / (1024 * 1024);
                    logger.info("[Scalable]   Pair %d/%d: done in %.1f s (%,d MB on disk)",
                            i + 1, pairs, elapsed, fileSizeMB);

                    checkpoint.markMergeDone(mergeLevel, i);
                    checkpoint.save();

                    logMemoryUsage();
                    gcHintAfterHeavyStep();

                } catch (IOException | ClassNotFoundException e) {
                    throw new RuntimeException(
                            String.format("Merge failed at level %d, pair %d", mergeLevel, i), e);
                }
            }

            if (currentCount % 2 == 1) {
                int carryFrom = currentCount - 1;
                int carryTo = nextCount - 1;
                try {
                    Path src = dataFilePath(level, carryFrom);
                    Path dst = dataFilePath(mergeLevel, carryTo);
                    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    checkpoint.markMergeDone(mergeLevel, carryTo);
                    checkpoint.save();
                    logger.info("[Scalable]   Carry-over: level %d idx %d → level %d idx %d",
                            level, carryFrom, mergeLevel, carryTo);
                } catch (IOException e) {
                    throw new RuntimeException("Failed to move carry-over file", e);
                }
            }

            level = mergeLevel;
            currentCount = nextCount;
        }

        return level;
    }

    // ─── Phase 3: Scaled division ─────────────────────────────────────────────

    private Apint scaledDivision(long digits, int finalLevel, CheckpointManager checkpoint) {
        checkpoint.setPhase("DIVISION");
        checkpoint.save();

        try {
            Path finalFile = dataFilePath(finalLevel, 0);
            logger.info("[Scalable] Loading final T, Q from %s (%,d MB)...",
                    finalFile.getFileName(), Files.size(finalFile) / (1024 * 1024));

            Apint[] tq = deserializePair(finalFile);
            Apint T = tq[0];
            Apint Q = tq[1];
            tq = null;

            long totalPrecision = digits + GUARD_DIGITS;

            logger.info("[Scalable] Computing 10^%,d for scaling...", totalPrecision);
            Apint tenPow = ApintMath.pow(new Apint(10), totalPrecision);

            logger.info("[Scalable] Computing T × 10^%,d...", totalPrecision);
            Apint scaledT = T.multiply(tenPow);
            T = null;
            tenPow = null;
            logMemoryUsage();

            logger.info("[Scalable] Computing integer quotient (scaledT ÷ Q)...");
            Apint quotient = scaledT.divide(Q);
            scaledT = null;
            Q = null;
            logMemoryUsage();

            Files.deleteIfExists(finalFile);

            return quotient;

        } catch (IOException | ClassNotFoundException e) {
            throw new RuntimeException("Scaled division failed", e);
        }
    }

    // ─── Phase 4: Streaming output ────────────────────────────────────────────

    private void streamDigitsToFile(Apint quotient, long digits, String outputFile) {
        try {
            if (digits <= 1_900_000_000L) {
                // String fits within Java's max array size — use the reliable toString path
                logger.info("[Scalable] Converting quotient to string (%,d digits)...", digits);
                String qStr = quotient.toString(true);

                try (BufferedWriter bw = new BufferedWriter(new FileWriter(outputFile), 1 << 20)) {
                    bw.write(qStr.charAt(0));
                    bw.write('.');
                    int end = (int) Math.min(qStr.length(), digits + 1);
                    bw.write(qStr, 1, end - 1);
                }
                qStr = null;
            } else {
                // True streaming for multi-billion digit output
                logger.info("[Scalable] Streaming %,d digits to %s via writeTo...", digits, outputFile);
                try (BufferedWriter bw = new BufferedWriter(new FileWriter(outputFile), 1 << 20);
                     StreamingDigitWriter sdw = new StreamingDigitWriter(bw, digits)) {
                    quotient.writeTo(sdw, true);
                    sdw.flush();
                    logger.info("[Scalable] Streamed %,d source digits", sdw.getDigitsWritten());
                }
            }

            Path outputPath = Paths.get(outputFile);
            long fileSizeBytes = Files.size(outputPath);
            String sizeStr = fileSizeBytes >= 1024L * 1024 * 1024
                    ? String.format("%.2f GB", fileSizeBytes / (1024.0 * 1024 * 1024))
                    : String.format("%.1f MB", fileSizeBytes / (1024.0 * 1024));
            logger.info("[Scalable] Output written: %s (%s)", outputFile, sizeStr);

        } catch (IOException e) {
            throw new RuntimeException("Failed to stream digits to file: " + e.getMessage(), e);
        }
    }

    // ─── Phase 5: Verification ────────────────────────────────────────────────

    private long verify(String outputFile, long digits) {
        if (EulerReference.MAX_REFERENCE_DIGITS <= 0) return -1;

        try {
            int verifyChars = (int) Math.min(digits + 2, EulerReference.MAX_REFERENCE_DIGITS + 20);
            char[] buf = new char[verifyChars];
            int read;
            try (Reader r = new BufferedReader(new FileReader(outputFile))) {
                read = r.read(buf, 0, verifyChars);
            }
            if (read <= 0) return -1;

            String prefix = new String(buf, 0, read);
            int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            BigDecimal bdValue = new BigDecimal(prefix.substring(0, Math.min(prefix.length(), verifyDigits + 20)));
            long correct = EulerReference.countCorrectDigits(bdValue, verifyDigits);
            logger.info("[Scalable] Verification: %,d / %,d reference digits correct", correct, verifyDigits);
            return correct;
        } catch (Exception e) {
            logger.warn("[Scalable] Verification failed: %s", e.getMessage());
            return -1;
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private String readPreview(String outputFile, long digits) {
        try (BufferedReader br = new BufferedReader(new FileReader(outputFile))) {
            char[] first = new char[102];
            int read = br.read(first, 0, 102);
            if (read <= 0) return "";
            String prefix = new String(first, 0, read);

            if (digits <= 200) return prefix;

            try (RandomAccessFile raf = new RandomAccessFile(outputFile, "r")) {
                long fileLen = raf.length();
                int tailLen = (int) Math.min(100, fileLen);
                raf.seek(fileLen - tailLen);
                byte[] lastBytes = new byte[tailLen];
                raf.readFully(lastBytes);
                return prefix + "\n      ... " + String.format("%,d", digits - 200)
                        + " digits omitted ...\n      ..." + new String(lastBytes);
            }
        } catch (IOException e) {
            return "[could not read preview]";
        }
    }

    private Path dataFilePath(int level, int index) {
        return workDir.resolve(String.format("level_%d_%d.dat", level, index));
    }

    private void serializePair(Apint t, Apint q, Path file) throws IOException {
        try (ObjectOutputStream oos = new ObjectOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file), 1 << 20))) {
            oos.writeObject(t);
            oos.writeObject(q);
        }
    }

    private Apint[] deserializePair(Path file) throws IOException, ClassNotFoundException {
        try (ObjectInputStream ois = new ObjectInputStream(
                new BufferedInputStream(Files.newInputStream(file), 1 << 20))) {
            Apint t = (Apint) ois.readObject();
            Apint q = (Apint) ois.readObject();
            return new Apint[]{t, q};
        }
    }

    private void serializeApint(Apint a, Path file) throws IOException {
        try (ObjectOutputStream oos = new ObjectOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file), 1 << 20))) {
            oos.writeObject(a);
        }
    }

    private Apint deserializeApint(Path file) throws IOException, ClassNotFoundException {
        try (ObjectInputStream ois = new ObjectInputStream(
                new BufferedInputStream(Files.newInputStream(file), 1 << 20))) {
            return (Apint) ois.readObject();
        }
    }

    private void logMemoryUsage() {
        Runtime rt = Runtime.getRuntime();
        long usedMB = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long maxMB = rt.maxMemory() / (1024 * 1024);
        logger.debug("[Scalable] Memory: %,d / %,d MB (%.0f%%)", usedMB, maxMB, 100.0 * usedMB / maxMB);
    }

    /**
     * FFT-based multiply allocates large transient arrays; heap must be large enough for the
     * biggest merge. This is a conservative heuristic (not a guarantee).
     */
    private void warnIfHeapLikelyTooSmall(long digits) {
        long maxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        // ~1 GiB base + ~1 GiB per 200M digits of requested precision (empirical rule of thumb)
        long suggestedMb = 1024L + (digits / 200_000_000L) * 1024L;
        if (maxMb < suggestedMb) {
            logger.warn("[Scalable] JVM max heap may be too small for %,d digits: %,d MB configured; "
                            + "recommended at least ~%,d MB for merge/divide FFT steps. "
                            + "Raise -Xmx (e.g. -Xmx32g or -Xmx48g) and close other apps. "
                            + "Disk-backed Apfloat still needs heap during each multiply.",
                    digits, maxMb, suggestedMb);
        }
    }

    /** Suggests a full GC after large merges so the next multiply has more free heap. */
    private void gcHintAfterHeavyStep() {
        System.gc();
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

    // ─── ForkJoinPool task with long indices (supports trillion terms) ─────────

    private static class LongSplitTask extends RecursiveTask<Apint[]> {
        private final long lo, hi;

        LongSplitTask(long lo, long hi) {
            this.lo = lo;
            this.hi = hi;
        }

        @Override
        protected Apint[] compute() {
            if (hi - lo <= SEQUENTIAL_THRESHOLD) {
                return splitSequential(lo, hi);
            }
            long mid = lo + (hi - lo) / 2;
            LongSplitTask leftTask = new LongSplitTask(lo, mid);
            LongSplitTask rightTask = new LongSplitTask(mid, hi);

            leftTask.fork();
            Apint[] rightResult = rightTask.compute();
            Apint[] leftResult = leftTask.join();

            return merge(leftResult, rightResult);
        }
    }

    private static Apint[] splitSequential(long lo, long hi) {
        Apint t = APINT_ONE;
        Apint q = (lo <= 1) ? APINT_ONE : new Apint(lo);

        for (long k = lo + 1; k < hi; k++) {
            Apint kVal = new Apint(k);
            t = t.multiply(kVal).add(APINT_ONE);
            q = q.multiply(kVal);
        }

        return new Apint[]{t, q};
    }

    private static Apint[] merge(Apint[] left, Apint[] right) {
        Apint t = left[0].multiply(right[1]).add(right[0]);
        Apint q = left[1].multiply(right[1]);
        return new Apint[]{t, q};
    }
}
