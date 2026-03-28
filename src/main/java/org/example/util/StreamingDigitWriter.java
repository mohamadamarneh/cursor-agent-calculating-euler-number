package org.example.util;

import java.io.*;

/**
 * A Writer wrapper that transforms the raw integer output of {@code Apint.writeTo()}
 * into a formatted decimal string suitable for an output file.
 * <p>
 * Apint.writeTo() outputs the plain integer digits (e.g., "271828182845..."). This
 * writer intercepts the stream and:
 * <ol>
 *   <li>Passes through only digit characters (strips any formatting whitespace)</li>
 *   <li>Inserts a decimal point after the first digit ("2" → "2.")</li>
 *   <li>Stops accepting input after {@code decimalDigits + 1} source digits,
 *       discarding any guard digits beyond the requested precision</li>
 * </ol>
 * <p>
 * This avoids materializing the full digit string in memory — critical for
 * trillion-digit computations where the string alone would exceed available RAM.
 */
public class StreamingDigitWriter extends FilterWriter {

    private long digitsFromSource = 0;
    private final long maxDigitsFromSource;

    /**
     * @param out            underlying writer (typically a BufferedWriter to a file)
     * @param decimalDigits  number of decimal digits to write (excludes the integer part "2")
     */
    public StreamingDigitWriter(Writer out, long decimalDigits) {
        super(out);
        this.maxDigitsFromSource = decimalDigits + 1; // integer digit ('2') + D decimal digits
    }

    @Override
    public void write(int c) throws IOException {
        if (digitsFromSource >= maxDigitsFromSource) return;

        char ch = (char) c;
        if (ch < '0' || ch > '9') return; // skip non-digit chars (formatting, signs, etc.)

        out.write(c);
        digitsFromSource++;

        if (digitsFromSource == 1) {
            out.write('.');
        }
    }

    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        for (int i = 0; i < len && digitsFromSource < maxDigitsFromSource; i++) {
            write(cbuf[off + i]);
        }
    }

    @Override
    public void write(String str, int off, int len) throws IOException {
        for (int i = 0; i < len && digitsFromSource < maxDigitsFromSource; i++) {
            write(str.charAt(off + i));
        }
    }

    public long getDigitsWritten() {
        return digitsFromSource;
    }
}
