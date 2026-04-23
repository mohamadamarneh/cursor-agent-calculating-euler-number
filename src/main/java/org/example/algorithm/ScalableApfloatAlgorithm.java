package org.example.algorithm;

import org.apfloat.ApfloatContext;
import org.apfloat.Apint;
import org.apfloat.ApintMath;
import org.example.util.CheckpointManager;
import org.example.util.ChunkedOutputWriter;
import org.example.util.ComputationLogger;
import org.example.util.EulerReference;

import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;

/**
 * Scalable Euler's number computation designed for 20+ billion digits.
 *
 * <h3>Architecture</h3>
 * <ul>
 *   <li><b>Dynamic memory management</b>: When {@code memoryThresholdMB == 0} (default),
 *       the Apfloat memory threshold is derived from {@code Runtime.maxMemory()} (~50% of
 *       heap). Phase-adaptive tuning raises the threshold during segment computation (65%,
 *       CPU-bound) and lowers it during merge (30%, leaving room for FFT buffers). This
 *       dramatically reduces disk I/O and raises CPU utilization.</li>
 *   <li><b>Apfloat disk-backed storage</b>: {@link ApfloatContext#setMemoryThreshold} spills
 *       Apint data exceeding the threshold to disk transparently. FFT-based multiply still
 *       loads operands into heap, so {@code -Xmx} must fit the biggest merge step.</li>
 *   <li><b>Segmented binary splitting</b>: N-term Taylor series divided into segments
 *       computed independently via {@link ForkJoinPool}. Auto-sizing targets at most 32
 *       segments (5 merge rounds) while keeping each segment's working set within ~1/4
 *       of heap.</li>
 *   <li><b>Tournament merge</b>: Pairwise merge in ceil(log2(S)) rounds. Inputs are
 *       deleted after each merge to reclaim disk space.</li>
 *   <li><b>Disk space monitoring</b>: Pre-flight check warns if available space is likely
 *       insufficient. Apfloat temp files are cleaned between phases and periodically
 *       during segment computation.</li>
 *   <li><b>Chunked output</b>: When {@code --chunk-digits} is set, output splits across
 *       numbered files with optional gzip compression. Resume skips already-written digits.</li>
 *   <li><b>Checkpointing</b>: Segment and merge progress persisted for {@code --resume}.</li>
 * </ul>
 *
 * <h3>Configuration</h3>
 * <pre>
 *   --segment-size    Terms per segment  (0 = auto from heap + term count)
 *   --work-dir        Intermediate files (default: euler_work)
 *   --mem-threshold   Apfloat RAM in MB  (0 = auto ~50% of -Xmx)
 *   --chunk-digits    Digits per output chunk (0 = single file)
 *   --compress        Gzip-compress output files
 *   --resume          Resume from checkpoint
 * </pre>
 */
public class ScalableApfloatAlgorithm implements EulerAlgorithm {

    private static final int SEQUENTIAL_THRESHOLD = 500;
    private static final Apint APINT_ONE = new Apint(1);
    private static final long GUARD_DIGITS = 50;
    private static final int IO_BUFFER_SIZE = 1 << 23; // 8 MB

    private final ComputationLogger logger;
    private final int parallelism;
    private final long requestedSegmentSize;
    private final Path workDir;
    private final boolean resume;
    private final long requestedMemThresholdMB;
    private final long chunkDigits;
    private final boolean compressOutput;

    private long effectiveMemoryThresholdBytes;
    private long effectiveSegmentSize;

    public ScalableApfloatAlgorithm(ComputationLogger logger, int parallelism,
                                     long segmentSize, String workDir,
                                     boolean resume, long memoryThresholdMB) {
        this(logger, parallelism, segmentSize, workDir, resume, memoryThresholdMB, 0, false);
    }

    public ScalableApfloatAlgorithm(ComputationLogger logger, int parallelism,
                                     long segmentSize, String workDir,
                                     boolean resume, long memoryThresholdMB,
                                     long chunkDigits, boolean compressOutput) {
        this.logger = logger;
        this.parallelism = parallelism;
        this.requestedSegmentSize = segmentSize;
        this.workDir = Paths.get(workDir);
        this.resume = resume;
        this.requestedMemThresholdMB = memoryThresholdMB;
        this.chunkDigits = chunkDigits;
        this.compressOutput = compressOutput;
    }

    @Override
    public String getName() {
        return "Scalable Apfloat Binary Splitting";
    }

    @Override
    public String getDescription() {
        return String.format(
                "Segmented binary splitting with disk I/O, checkpointing, %d threads",
                parallelism);
    }

    // ═══════════════════════════════════════════════════════════════════════════
    //  Main orchestrator
    // ═══════════════════════════════════════════════════════════════════════════

    @Override
    public AlgorithmResult compute(long digits) {
        long startTime = System.nanoTime();

        effectiveMemoryThresholdBytes = requestedMemThresholdMB > 0
                ? requestedMemThresholdMB * 1024L * 1024L
                : autoMemoryThresholdBytes();

        long numTerms = estimateTerms(digits);
        effectiveSegmentSize = requestedSegmentSize > 0
                ? requestedSegmentSize
                : autoSegmentSize(numTerms);

        configureApfloat();
        ensureWorkDir();
        checkDiskSpace(digits);

        int numSegments = (int) ((numTerms + effectiveSegmentSize - 1) / effectiveSegmentSize);

        CheckpointManager checkpoint = new CheckpointManager(
                workDir.resolve("checkpoint.properties"), digits, numTerms,
                effectiveSegmentSize, numSegments);
        if (resume) {
            checkpoint.load();
            logger.info("[Scalable] Resuming from checkpoint (%d/%d segments done)",
                    checkpoint.getCompletedSegmentCount(), numSegments);
        } else {
            checkpoint.init();
        }

        logConfiguration(digits, numTerms, numSegments);
        warnIfHeapLikelyTooSmall(digits);

        // Phase 1: Compute segments (high threshold — maximise CPU, minimise I/O)
        logger.info("[Scalable] ═══ Phase 1: Segment computation ═══");
        tuneForPhase("segments");
        long segStart = System.nanoTime();
        computeSegments(numTerms, numSegments, checkpoint);
        logger.info("[Scalable] Phase 1 complete: %.1f s", (System.nanoTime() - segStart) / 1e9);
        cleanApfloatTemp();

        // Phase 2: Tournament merge (lower threshold — leave RAM for FFT buffers)
        logger.info("[Scalable] ═══ Phase 2: Tournament merge ═══");
        tuneForPhase("merge");
        long mergeStart = System.nanoTime();
        int finalLevel = tournamentMerge(numSegments, checkpoint);
        logger.info("[Scalable] Phase 2 complete: %.1f s", (System.nanoTime() - mergeStart) / 1e9);
        cleanApfloatTemp();
        gcHintIfPressured();

        // Phase 3: Scaled division
        logger.info("[Scalable] ═══ Phase 3: Scaled division ═══");
        tuneForPhase("division");
        long divStart = System.nanoTime();
        Apint quotient = scaledDivision(digits, finalLevel, checkpoint);
        logger.info("[Scalable] Phase 3 complete: %.1f s", (System.nanoTime() - divStart) / 1e9);

        // Phase 4: Stream digits to output file(s)
        logger.info("[Scalable] ═══ Phase 4: Streaming output ═══");
        long outStart = System.nanoTime();
        String outputFile = streamDigitsToFile(quotient, digits);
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

    // ─── Dynamic Configuration ─────────────────────────────────────────────────

    /**
     * Auto-derives a memory threshold from the current heap.  Higher threshold keeps more
     * Apint data in RAM, which dramatically reduces disk I/O and raises CPU utilisation.
     * Targets 50 % of max heap, minimum 256 MB.
     */
    private static long autoMemoryThresholdBytes() {
        long maxHeap = Runtime.getRuntime().maxMemory();
        long threshold = maxHeap / 2;
        return Math.max(threshold, 256L * 1024 * 1024);
    }

    /**
     * Estimates a segment size that balances memory pressure against merge-round count.
     * Targets at most 32 segments (≤ 5 merge rounds) while keeping each segment's working
     * set within ~1/4 of heap (empirical: ~64 bytes per term during binary splitting).
     */
    private long autoSegmentSize(long numTerms) {
        long maxMem = Runtime.getRuntime().maxMemory();
        long termsFromMemory = Math.max(1_000_000L, (maxMem / 4) / 64);
        long termsFromRounds = Math.max(1_000_000L, (numTerms + 31) / 32);
        long size = Math.max(termsFromMemory, termsFromRounds);
        return Math.min(size, 500_000_000L);
    }

    /**
     * Tunes the global {@link ApfloatContext}: memory threshold, max block size, processor
     * count, and temp directory.  Block size is set to min(heap/4, 4 GB) so large Apints
     * can use contiguous RAM blocks instead of many small ones.
     */
    private void configureApfloat() {
        try {
            ApfloatContext ctx = ApfloatContext.getContext();

            ctx.setMemoryThreshold(effectiveMemoryThresholdBytes);
            ctx.setNumberOfProcessors(Math.max(1, parallelism));

            long maxHeap = Runtime.getRuntime().maxMemory();
            long blockCap = Math.max(64L * 1024 * 1024,
                    Math.min(maxHeap / 4, 4L * 1024 * 1024 * 1024));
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
                    effectiveMemoryThresholdBytes / (1024 * 1024),
                    blockCap / (1024 * 1024),
                    parallelism,
                    tempPath);
        } catch (Exception e) {
            logger.warn("[Scalable] Could not fully configure ApfloatContext: %s", e.getMessage());
        }
    }

    /**
     * Adjusts the Apfloat memory threshold per computation phase.
     * <ul>
     *   <li><b>segments</b> — 65 % of heap: intermediate values stay in RAM → CPU-bound</li>
     *   <li><b>merge</b>    — 30 % of heap: leave room for FFT transient buffers</li>
     *   <li><b>division</b> — 40 % of heap: balanced for pow + multiply + divide</li>
     * </ul>
     * Only active when the user did not set an explicit {@code --mem-threshold}.
     */
    private void tuneForPhase(String phase) {
        if (requestedMemThresholdMB > 0) return;

        long maxHeap = Runtime.getRuntime().maxMemory();
        long threshold;
        switch (phase) {
            case "segments":  threshold = maxHeap * 65 / 100; break;
            case "merge":     threshold = maxHeap * 30 / 100; break;
            case "division":  threshold = maxHeap * 40 / 100; break;
            default:          threshold = effectiveMemoryThresholdBytes; break;
        }
        threshold = Math.max(threshold, 256L * 1024 * 1024);

        try {
            ApfloatContext.getContext().setMemoryThreshold(threshold);
            logger.info("[Scalable] Phase '%s': memory threshold → %,d MB", phase, threshold / (1024 * 1024));
        } catch (Exception e) {
            logger.debug("[Scalable] Could not tune for phase '%s': %s", phase, e.getMessage());
        }
    }

    private void logConfiguration(long digits, long numTerms, int numSegments) {
        logger.info("[Scalable] Configuration:");
        logger.info("[Scalable]   Digits           : %,d", digits);
        logger.info("[Scalable]   Terms            : %,d", numTerms);
        logger.info("[Scalable]   Segments         : %,d (each %,d terms)",
                numSegments, effectiveSegmentSize);
        logger.info("[Scalable]   Work directory   : %s", workDir.toAbsolutePath());
        logger.info("[Scalable]   Mem threshold    : %,d MB (%s)",
                effectiveMemoryThresholdBytes / (1024 * 1024),
                requestedMemThresholdMB > 0 ? "user-set" : "auto");
        logger.info("[Scalable]   Parallelism      : %d threads", parallelism);
        logger.info("[Scalable]   JVM max memory   : %,d MB",
                Runtime.getRuntime().maxMemory() / (1024 * 1024));
        if (chunkDigits > 0) {
            logger.info("[Scalable]   Output chunks    : %,d digits/chunk%s",
                    chunkDigits, compressOutput ? " (gzip)" : "");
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
     * Pre-flight disk space check.  Estimates ~4 bytes/digit of intermediate storage
     * (two large T,Q values serialised plus merge temporaries).
     */
    private void checkDiskSpace(long digits) {
        try {
            FileStore store = Files.getFileStore(workDir);
            long usable = store.getUsableSpace();
            long estimatedNeed = digits * 4;
            if (usable < estimatedNeed) {
                logger.warn("[Scalable] LOW DISK SPACE: %,d GB available, estimated need ~%,d GB. "
                                + "Risk of 'No space left on device'. Free disk space or raise --mem-threshold.",
                        usable / (1024L * 1024 * 1024),
                        estimatedNeed / (1024L * 1024 * 1024));
            } else {
                logger.info("[Scalable]   Disk available   : %,d GB (estimated need ~%,d GB)",
                        usable / (1024L * 1024 * 1024),
                        estimatedNeed / (1024L * 1024 * 1024));
            }
        } catch (IOException e) {
            logger.debug("[Scalable] Could not check disk space: %s", e.getMessage());
        }
    }

    /**
     * Sweeps the Apfloat temp directory to reclaim disk space between phases.
     * Apfloat's {@code DiskDataStorage} creates files that can persist after
     * their owning {@code Apint} is GC'd because finalizers are unreliable.
     */
    private void cleanApfloatTemp() {
        Path tempDir = workDir.resolve("apfloat_temp");
        if (!Files.isDirectory(tempDir)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tempDir)) {
            long freedBytes = 0;
            int count = 0;
            for (Path entry : stream) {
                try {
                    freedBytes += Files.size(entry);
                    Files.deleteIfExists(entry);
                    count++;
                } catch (IOException ignored) { }
            }
            if (count > 0) {
                logger.info("[Scalable] Cleaned %d Apfloat temp files (%,d MB freed)",
                        count, freedBytes / (1024 * 1024));
            }
        } catch (IOException e) {
            logger.debug("[Scalable] Temp cleanup failed: %s", e.getMessage());
        }
    }

    // ─── Phase 1: Segment computation ──────────────────────────────────────────

    private void computeSegments(long numTerms, int numSegments, CheckpointManager checkpoint) {
        checkpoint.setPhase("SEGMENTS");
        checkpoint.save();

        try (ForkJoinPool pool = new ForkJoinPool(parallelism)) {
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

                long lo = (long) seg * effectiveSegmentSize;
                long hi = Math.min(lo + effectiveSegmentSize, numTerms);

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

                if (seg % 4 == 3) {
                    cleanApfloatTemp();
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Segment computation failed", e);
        }
    }

    // ─── Phase 2: Tournament merge ─────────────────────────────────────────────

    /**
     * Merges segments pairwise in a tournament bracket.  Each round halves the item count.
     * Only two (T,Q) pairs are in memory at any time; inputs are deleted after each
     * successful merge to reclaim disk space.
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
                     * Euler binary splitting merge: Q = Q_L * Q_R,
                     * T = T_L * Q_R + T_R. We spill merged Q to disk before the T merge
                     * so a full Q is not on-heap during the tL*qR NTT buffers.
                     */
                    logger.info("[Scalable]   Pair %d/%d: merging T=T_L*Q_R+T_R, Q=Q_L*Q_R...",
                            i + 1, pairs);
                    Apint tL = left[0];
                    Apint qL = left[1];
                    Apint tR = right[0];
                    Apint qR = right[1];
                    left = null;
                    right = null;

                    Apint qMerged = qL.multiply(qR);
                    qL = null;
                    gcHintIfPressured();

                    Path qSpill = workDir.resolve(
                            String.format("merge_spill_q_l%d_i%d.dat", mergeLevel, i));
                    Apint tMerged;
                    try {
                        serializeApint(qMerged, qSpill);
                        qMerged = null;
                        gcHintIfPressured();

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
                    gcHintIfPressured();
                    cleanApfloatTemp();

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

    // ─── Phase 3: Scaled division ──────────────────────────────────────────────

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

    // ─── Phase 4: Streaming output ─────────────────────────────────────────────

    /**
     * Streams the decimal expansion to disk without ever materialising the full
     * digit string in memory.
     * <p>
     * The Apfloat integer {@code quotient} is piped through
     * {@link ChunkedOutputWriter}, which batches digits into a 16&nbsp;MB byte buffer
     * and rotates output files every {@code chunkDigits} digits. Files are named
     * {@code <baseName>_part_<N>.txt} starting at part&nbsp;1 and can optionally be
     * gzip-compressed. The producer reference is dropped immediately after the
     * stream is consumed so the GC can reclaim the huge Apint.
     *
     * @return path to the first part file (for preview / verification)
     */
    private String streamDigitsToFile(Apint quotient, long digits) {
        final String baseName = "e_digits";
        final long effectiveChunkDigits = chunkDigits > 0
                ? chunkDigits
                : ChunkedOutputWriter.DEFAULT_CHUNK_DIGITS;

        Path outputDir = Paths.get(".");
        logger.info("[Scalable] Streaming %,d digits (chunk = %,d digits, compress=%s)...",
                digits, effectiveChunkDigits, compressOutput);

        try (ChunkedOutputWriter cow = new ChunkedOutputWriter(
                outputDir, baseName, digits, effectiveChunkDigits, compressOutput, 0, logger)) {

            /*
             * Apint.writeTo pushes digit characters into the Writer in chunks; our
             * writer converts them to ASCII bytes, batches them, and rotates files
             * at chunk boundaries. The quotient reference is nulled right after the
             * call so the GC can reclaim the huge Apint before verification starts.
             */
            quotient.writeTo(cow, true);
            cow.flush();

            int parts = cow.getChunkCount();
            logger.info("[Scalable] Streamed %,d digits across %d file%s",
                    cow.getDigitsWritten(), parts, parts > 1 ? "s" : "");

            String firstFile = cow.getFirstChunkPath().toString();
            logAllChunkSizes(outputDir, baseName, parts);
            return firstFile;
        } catch (IOException e) {
            throw new RuntimeException("Failed to stream digits to file: " + e.getMessage(), e);
        }
    }

    /** Logs the size of every part file created — a cheap sanity check after streaming. */
    private void logAllChunkSizes(Path outputDir, String baseName, int parts) {
        String ext = compressOutput ? ".txt.gz" : ".txt";
        long total = 0;
        for (int i = 1; i <= parts; i++) {
            Path p = outputDir.resolve(baseName + "_part_" + i + ext);
            try {
                long bytes = Files.size(p);
                total += bytes;
                logger.info("[Scalable]   %s : %s", p.getFileName(), humanReadable(bytes));
            } catch (IOException ignored) { }
        }
        logger.info("[Scalable] Total output size: %s across %d file%s",
                humanReadable(total), parts, parts > 1 ? "s" : "");
    }

    private static String humanReadable(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
        }
        if (bytes >= 1024L * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        }
        return bytes + " B";
    }

    // ─── Phase 5: Verification ─────────────────────────────────────────────────

    private long verify(String outputFile, long digits) {
        if (EulerReference.MAX_REFERENCE_DIGITS <= 0) return -1;

        try {
            int verifyChars = (int) Math.min(digits + 2, EulerReference.MAX_REFERENCE_DIGITS + 20);
            char[] buf = new char[verifyChars];

            /*
             * Reader.read(char[], off, len) is not guaranteed to fill the buffer
             * in a single call — it may return early when the underlying byte
             * buffer decoder is drained. We loop until we have verifyChars chars
             * or hit EOF, so verification uses the complete prefix.
             */
            int totalRead = 0;
            try (Reader r = openOutputReader(outputFile)) {
                int n;
                while (totalRead < verifyChars
                        && (n = r.read(buf, totalRead, verifyChars - totalRead)) > 0) {
                    totalRead += n;
                }
            }
            if (totalRead <= 0) return -1;

            String prefix = new String(buf, 0, totalRead);
            int verifyDigits = (int) Math.min(digits, EulerReference.MAX_REFERENCE_DIGITS);
            BigDecimal bdValue = new BigDecimal(
                    prefix.substring(0, Math.min(prefix.length(), verifyDigits + 20)));
            long correct = EulerReference.countCorrectDigits(bdValue, verifyDigits);
            logger.info("[Scalable] Verification: %,d / %,d reference digits correct",
                    correct, verifyDigits);
            return correct;
        } catch (Exception e) {
            logger.warn("[Scalable] Verification failed: %s", e.getMessage());
            return -1;
        }
    }

    private Reader openOutputReader(String outputFile) throws IOException {
        Path p = Paths.get(outputFile);
        InputStream is = new BufferedInputStream(Files.newInputStream(p), IO_BUFFER_SIZE);
        if (outputFile.endsWith(".gz")) {
            is = new java.util.zip.GZIPInputStream(is, IO_BUFFER_SIZE);
        }
        return new InputStreamReader(is);
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Reads a human-friendly preview: the leading 102 characters from the first part
     * file plus — when practical — the last 100 bytes of the final part file. For
     * gzip-compressed output the tail is skipped (random access not possible).
     */
    private String readPreview(String outputFile, long digits) {
        try (Reader reader = openOutputReader(outputFile)) {
            char[] first = new char[102];
            int read = reader.read(first, 0, 102);
            if (read <= 0) return "";
            String prefix = new String(first, 0, read);

            if (digits <= 200) return prefix;

            if (compressOutput) {
                return prefix + "\n      ... " + String.format("%,d", digits - 100)
                        + " digits omitted";
            }

            // Determine the last part's filesystem path to show the final digits.
            String lastPart = outputFile;
            try {
                Path first1 = Paths.get(outputFile);
                Path dir = first1.getParent() != null ? first1.getParent() : Paths.get(".");
                String ext = ".txt";
                String base = "e_digits";
                int p = 1;
                while (Files.exists(dir.resolve(base + "_part_" + (p + 1) + ext))) p++;
                lastPart = dir.resolve(base + "_part_" + p + ext).toString();
            } catch (RuntimeException ignored) { }

            try (RandomAccessFile raf = new RandomAccessFile(lastPart, "r")) {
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
                new BufferedOutputStream(Files.newOutputStream(file), IO_BUFFER_SIZE))) {
            oos.writeObject(t);
            oos.writeObject(q);
        }
    }

    private Apint[] deserializePair(Path file) throws IOException, ClassNotFoundException {
        try (ObjectInputStream ois = new ObjectInputStream(
                new BufferedInputStream(Files.newInputStream(file), IO_BUFFER_SIZE))) {
            Apint t = (Apint) ois.readObject();
            Apint q = (Apint) ois.readObject();
            return new Apint[]{t, q};
        }
    }

    private void serializeApint(Apint a, Path file) throws IOException {
        try (ObjectOutputStream oos = new ObjectOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file), IO_BUFFER_SIZE))) {
            oos.writeObject(a);
        }
    }

    private Apint deserializeApint(Path file) throws IOException, ClassNotFoundException {
        try (ObjectInputStream ois = new ObjectInputStream(
                new BufferedInputStream(Files.newInputStream(file), IO_BUFFER_SIZE))) {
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
     * FFT-based multiply allocates large transient arrays.  Heap must be large enough for
     * the biggest merge.  This heuristic warns early; it is not a guarantee.
     */
    private void warnIfHeapLikelyTooSmall(long digits) {
        long maxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        long suggestedMb = 1024L + (digits / 200_000_000L) * 1024L;
        if (maxMb < suggestedMb) {
            logger.warn("[Scalable] JVM heap may be too small for %,d digits: %,d MB configured; "
                            + "recommended ~%,d MB. Raise -Xmx and close other apps.",
                    digits, maxMb, suggestedMb);
        }
    }

    /**
     * Triggers GC only when heap pressure exceeds 85 %, avoiding unnecessary
     * stop-the-world pauses during normal operation.
     */
    private void gcHintIfPressured() {
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        long max = rt.maxMemory();
        if (used > max * 85 / 100) {
            System.gc();
            logger.debug("[Scalable] GC hint: heap was at %.0f%%", 100.0 * used / max);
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

    // ─── ForkJoinPool task with long indices (supports trillion terms) ──────────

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
