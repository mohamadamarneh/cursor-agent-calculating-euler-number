package org.example.util;

import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPOutputStream;

/**
 * Streams the decimal expansion of a large integer to one or more output files.
 * Inserts a decimal point after the first digit and caps output at the requested precision.
 * <p>
 * Two modes:
 * <ul>
 *   <li><b>Single file</b> ({@code chunkDigits <= 0}): all output to {@code baseName.txt}</li>
 *   <li><b>Chunked</b> ({@code chunkDigits > 0}): splits across numbered chunk files</li>
 * </ul>
 * Filters non-digit characters so it plugs directly into {@code Apint.writeTo(Writer, boolean)}.
 * Optional per-file gzip compression. For resume, pass the number of source digits already
 * written; the writer silently discards that many digits before emitting output.
 */
public class ChunkedOutputWriter extends Writer {

    private static final int BUFFER_SIZE = 1 << 23; // 8 MB

    private final Path outputDir;
    private final String baseName;
    private final long maxSourceDigits;
    private final long chunkDigits;
    private final boolean compress;
    private final ComputationLogger logger;

    private long sourceDigitsSeen;
    private long sourceDigitsWritten;
    private long skipRemaining;
    private int chunkIndex;
    private Writer chunkWriter;
    private long digitsInChunk;
    private boolean decimalPointPending;

    /**
     * @param outputDir     directory for output file(s)
     * @param baseName      file name stem (e.g. "e_20000000000_digits")
     * @param decimalDigits number of decimal digits (excludes the leading "2")
     * @param chunkDigits   digits per chunk file; &le; 0 for single-file mode
     * @param compress      gzip-compress each output file
     * @param skipDigits    source digits to discard for resume; 0 = start fresh
     * @param logger        computation logger
     */
    public ChunkedOutputWriter(Path outputDir, String baseName, long decimalDigits,
                               long chunkDigits, boolean compress, long skipDigits,
                               ComputationLogger logger) throws IOException {
        this.outputDir = outputDir;
        this.baseName = baseName;
        this.maxSourceDigits = decimalDigits + 1;
        this.chunkDigits = chunkDigits;
        this.compress = compress;
        this.skipRemaining = skipDigits;
        this.logger = logger;
        this.decimalPointPending = (skipDigits == 0);

        Files.createDirectories(outputDir);

        if (chunkDigits > 0 && skipDigits > 0) {
            chunkIndex = (int) (skipDigits / chunkDigits);
        }
        openChunk();
    }

    // ── path helpers ──────────────────────────────────────────────────────────

    private Path chunkPath() {
        String ext = compress ? ".txt.gz" : ".txt";
        if (chunkDigits <= 0) {
            return outputDir.resolve(baseName + ext);
        }
        return outputDir.resolve(String.format("%s_chunk_%04d%s", baseName, chunkIndex, ext));
    }

    /** Returns the path to the first output file (for verification / preview). */
    public Path getFirstChunkPath() {
        String ext = compress ? ".txt.gz" : ".txt";
        if (chunkDigits <= 0) {
            return outputDir.resolve(baseName + ext);
        }
        return outputDir.resolve(String.format("%s_chunk_%04d%s", baseName, 0, ext));
    }

    // ── chunk lifecycle ───────────────────────────────────────────────────────

    private void openChunk() throws IOException {
        closeChunk();
        Path path = chunkPath();
        OutputStream raw = Files.newOutputStream(path,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        if (compress) {
            raw = new GZIPOutputStream(raw, 1 << 16);
        }
        chunkWriter = new BufferedWriter(new OutputStreamWriter(raw), BUFFER_SIZE);
        digitsInChunk = 0;
    }

    private void closeChunk() throws IOException {
        if (chunkWriter != null) {
            chunkWriter.flush();
            chunkWriter.close();
            chunkWriter = null;
        }
    }

    // ── Writer contract ───────────────────────────────────────────────────────

    @Override
    public void write(int c) throws IOException {
        processChar((char) c);
    }

    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        for (int i = 0; i < len && sourceDigitsSeen < maxSourceDigits; i++) {
            processChar(cbuf[off + i]);
        }
    }

    @Override
    public void write(String str, int off, int len) throws IOException {
        for (int i = 0; i < len && sourceDigitsSeen < maxSourceDigits; i++) {
            processChar(str.charAt(off + i));
        }
    }

    private void processChar(char ch) throws IOException {
        if (sourceDigitsSeen >= maxSourceDigits) return;
        if (ch < '0' || ch > '9') return;

        sourceDigitsSeen++;

        if (skipRemaining > 0) {
            skipRemaining--;
            return;
        }

        chunkWriter.write(ch);
        sourceDigitsWritten++;
        digitsInChunk++;

        if (decimalPointPending) {
            chunkWriter.write('.');
            decimalPointPending = false;
        }

        if (chunkDigits > 0 && digitsInChunk >= chunkDigits && sourceDigitsSeen < maxSourceDigits) {
            closeChunk();
            chunkIndex++;
            openChunk();
            logger.info("[Output] Chunk %d complete (%,d digits written so far)",
                    chunkIndex - 1, sourceDigitsWritten);
        }
    }

    @Override
    public void flush() throws IOException {
        if (chunkWriter != null) chunkWriter.flush();
    }

    @Override
    public void close() throws IOException {
        closeChunk();
    }

    // ── accessors ─────────────────────────────────────────────────────────────

    public long getSourceDigitsSeen() { return sourceDigitsSeen; }
    public long getDigitsWritten()    { return sourceDigitsWritten; }
    public int  getChunkCount()       { return chunkDigits <= 0 ? 1 : chunkIndex + 1; }
}
