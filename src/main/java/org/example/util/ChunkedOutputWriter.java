package org.example.util;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.GZIPOutputStream;

/**
 * Streams the decimal expansion of a very large integer (e.g. the scaled
 * quotient representing Euler's number) directly to one or more disk files
 * without ever materialising the full digit string in memory.
 *
 * <p><b>Design goals</b>
 * <ul>
 *   <li><b>Zero full-value buffering</b> — digits are consumed as soon as
 *       {@code Apint.writeTo(Writer, pretty)} produces them and written straight
 *       to the underlying {@link OutputStream}. Heap usage is bounded by a
 *       fixed-size 16 MB byte buffer regardless of the total digit count.</li>
 *   <li><b>Byte-level I/O</b> — the writer extends {@link Writer} (required by
 *       Apfloat), but internally maintains a byte buffer and writes single-byte
 *       ASCII digits directly, bypassing the per-character char→byte encoder
 *       of {@link java.io.OutputStreamWriter}. This roughly doubles throughput
 *       on large outputs.</li>
 *   <li><b>Chunked output</b> — the digit stream is split across numbered part
 *       files. Default chunk size is 500 million digits. Filenames follow the
 *       pattern {@code <baseName>_part_N.txt} (or {@code .txt.gz} when
 *       compression is enabled), with {@code N} starting at 1.</li>
 *   <li><b>Batched writes</b> — each flush to disk is at most 16 MB; the OS
 *       page cache and NVMe sequential throughput do the rest.</li>
 *   <li><b>Resume support</b> — if a computation is re-run with {@code skipDigits}
 *       greater than zero, the writer silently discards that many source digits
 *       before emitting and picks up on the correct part file / offset.</li>
 * </ul>
 *
 * <p><b>Format</b> — the first emitted digit (Euler's "2") is followed
 * immediately by a decimal point; subsequent parts contain raw digits only.
 * Concatenating all part files in order reproduces the full decimal
 * representation of {@code e} to the requested precision.
 */
public class ChunkedOutputWriter extends Writer {

    /** Size of the in-memory byte buffer used to batch disk writes. */
    private static final int WRITE_BUFFER_SIZE = 16 * 1024 * 1024; // 16 MB

    /** Buffer size handed to the underlying {@link BufferedOutputStream}. */
    private static final int OS_BUFFER_SIZE = 1 << 20;             // 1 MB

    /** Default chunk size when the caller passes {@code chunkDigits <= 0}. */
    public static final long DEFAULT_CHUNK_DIGITS = 500_000_000L;

    private final Path outputDir;
    private final String baseName;
    private final long maxSourceDigits;   // includes the single integer digit ("2")
    private final long chunkDigits;       // digits per part file (always > 0 internally)
    private final boolean compress;
    private final ComputationLogger logger;

    /** Dedicated byte buffer that collects ASCII output between disk flushes. */
    private final byte[] buf = new byte[WRITE_BUFFER_SIZE];
    private int bufPos = 0;

    /** Stream for the currently-open part file. */
    private OutputStream out;

    /** Number of source digits seen so far (including discarded guard digits). */
    private long sourceDigitsSeen;

    /** Number of source digits actually written to disk (for progress / resume). */
    private long sourceDigitsWritten;

    /** Source digits still to be silently discarded (resume support). */
    private long skipRemaining;

    /** 1-indexed part number currently being written. */
    private int partNumber;

    /** Digit count inside the current part file (does NOT include the decimal point). */
    private long digitsInChunk;

    /** True when we still need to emit a '.' right after the first written digit. */
    private boolean decimalPointPending;

    private boolean closed;

    /**
     * @param outputDir     directory where part files are written; created if missing
     * @param baseName      base file name (e.g. "e_digits") — part number appended
     * @param decimalDigits number of decimal digits after the point (excludes "2")
     * @param chunkDigits   digits per part; {@code <= 0} means {@link #DEFAULT_CHUNK_DIGITS}
     * @param compress      gzip-compress every part file
     * @param skipDigits    source digits to silently discard (resume); 0 = start fresh
     * @param logger        progress logger
     */
    public ChunkedOutputWriter(Path outputDir, String baseName, long decimalDigits,
                               long chunkDigits, boolean compress, long skipDigits,
                               ComputationLogger logger) throws IOException {
        if (decimalDigits < 0) {
            throw new IllegalArgumentException("decimalDigits must be non-negative");
        }
        this.outputDir = outputDir;
        this.baseName = baseName;
        this.maxSourceDigits = decimalDigits + 1;          // '2' + D decimals
        this.chunkDigits = chunkDigits > 0 ? chunkDigits : DEFAULT_CHUNK_DIGITS;
        this.compress = compress;
        this.skipRemaining = Math.max(0L, skipDigits);
        this.logger = logger;
        this.decimalPointPending = (skipDigits == 0);

        Files.createDirectories(outputDir);

        // If resuming, jump straight to the part that contains the first digit we must write.
        long skippedDigitsInPrevParts = this.skipRemaining;
        this.partNumber = 1 + (int) (skippedDigitsInPrevParts / this.chunkDigits);
        this.digitsInChunk = 0;

        openCurrentPart();
    }

    // ═══════════════════════════════════════════════════════════════════════════
    //  Part-file lifecycle
    // ═══════════════════════════════════════════════════════════════════════════

    /** Returns the absolute path to a specific part number (1-indexed). */
    public Path partPath(int partNumber) {
        String ext = compress ? ".txt.gz" : ".txt";
        return outputDir.resolve(baseName + "_part_" + partNumber + ext);
    }

    /** Returns the path to the first part — useful for preview / verification. */
    public Path getFirstChunkPath() {
        return partPath(1);
    }

    /** Returns the 1-indexed number of part files that have been created. */
    public int getChunkCount() {
        return partNumber;
    }

    /** Total source digits successfully streamed to disk. */
    public long getDigitsWritten() {
        return sourceDigitsWritten;
    }

    /** Total source digits consumed from the producer (including guard digits). */
    public long getSourceDigitsSeen() {
        return sourceDigitsSeen;
    }

    private void openCurrentPart() throws IOException {
        flushInternal();
        if (out != null) {
            out.close();
            out = null;
        }
        Path path = partPath(partNumber);
        OutputStream raw = Files.newOutputStream(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        OutputStream wrapped = new BufferedOutputStream(raw, OS_BUFFER_SIZE);
        if (compress) {
            wrapped = new GZIPOutputStream(wrapped, OS_BUFFER_SIZE);
        }
        this.out = wrapped;
        this.digitsInChunk = 0;
        if (logger != null) {
            logger.debug("[Output] Opened part %d -> %s", partNumber, path.getFileName());
        }
    }

    private void rotatePart() throws IOException {
        flushInternal();
        out.close();
        out = null;
        if (logger != null) {
            logger.info("[Output] Part %d finalized (%,d digits written total)",
                    partNumber, sourceDigitsWritten);
        }
        partNumber++;
        openCurrentPart();
    }

    // ═══════════════════════════════════════════════════════════════════════════
    //  Byte-level buffer management (hot path)
    // ═══════════════════════════════════════════════════════════════════════════

    private void appendByte(byte b) throws IOException {
        if (bufPos == buf.length) {
            flushInternal();
        }
        buf[bufPos++] = b;
    }

    /** Drains the in-memory byte buffer into the current part stream. */
    private void flushInternal() throws IOException {
        if (bufPos > 0 && out != null) {
            out.write(buf, 0, bufPos);
        }
        bufPos = 0;
    }

    // ═══════════════════════════════════════════════════════════════════════════
    //  Writer contract (called by Apint.writeTo)
    // ═══════════════════════════════════════════════════════════════════════════

    @Override
    public void write(int c) throws IOException {
        processChar((char) c);
    }

    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        if (closed) throw new IOException("writer closed");
        final int end = off + len;
        for (int i = off; i < end; i++) {
            if (sourceDigitsSeen >= maxSourceDigits) return;
            processChar(cbuf[i]);
        }
    }

    @Override
    public void write(String str, int off, int len) throws IOException {
        if (closed) throw new IOException("writer closed");
        final int end = off + len;
        for (int i = off; i < end; i++) {
            if (sourceDigitsSeen >= maxSourceDigits) return;
            processChar(str.charAt(i));
        }
    }

    /** Core per-character state machine. Non-digit characters are silently dropped. */
    private void processChar(char ch) throws IOException {
        if (sourceDigitsSeen >= maxSourceDigits) return;
        if (ch < '0' || ch > '9') return;

        sourceDigitsSeen++;

        if (skipRemaining > 0) {
            skipRemaining--;
            return;
        }

        appendByte((byte) ch);
        sourceDigitsWritten++;
        digitsInChunk++;

        if (decimalPointPending) {
            appendByte((byte) '.');
            decimalPointPending = false;
        }

        if (digitsInChunk >= chunkDigits && sourceDigitsSeen < maxSourceDigits) {
            rotatePart();
        }
    }

    @Override
    public void flush() throws IOException {
        flushInternal();
        if (out != null) {
            out.flush();
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            flushInternal();
        } finally {
            if (out != null) {
                out.close();
                out = null;
            }
        }
    }
}
