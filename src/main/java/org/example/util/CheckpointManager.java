package org.example.util;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

/**
 * Persists computation progress to disk so that a long-running Euler computation
 * can resume after interruption without recomputing completed work.
 * <p>
 * State is stored in a {@link Properties} file with keys for each completed segment
 * and merge operation. The file is flushed after every significant milestone.
 */
public class CheckpointManager {

    private final Path checkpointFile;
    private final Properties state;
    private final long digits;
    private final long numTerms;
    private final long segmentSize;
    private final int numSegments;

    public CheckpointManager(Path checkpointFile, long digits, long numTerms,
                             long segmentSize, int numSegments) {
        this.checkpointFile = checkpointFile;
        this.state = new Properties();
        this.digits = digits;
        this.numTerms = numTerms;
        this.segmentSize = segmentSize;
        this.numSegments = numSegments;
    }

    public void init() {
        state.clear();
        state.setProperty("digits", String.valueOf(digits));
        state.setProperty("terms", String.valueOf(numTerms));
        state.setProperty("segmentSize", String.valueOf(segmentSize));
        state.setProperty("numSegments", String.valueOf(numSegments));
        state.setProperty("phase", "INIT");
        save();
    }

    /**
     * Loads an existing checkpoint. Validates that the saved configuration matches
     * the current request; throws if there is a mismatch (prevents corruption from
     * accidentally resuming an incompatible computation).
     */
    public void load() {
        if (!Files.exists(checkpointFile)) {
            init();
            return;
        }
        try (InputStream is = Files.newInputStream(checkpointFile)) {
            state.load(is);
            long savedDigits = Long.parseLong(state.getProperty("digits", "0"));
            if (savedDigits != digits) {
                throw new IllegalStateException(
                        "Checkpoint mismatch: saved=" + savedDigits + " digits, requested=" + digits
                                + ". Delete work directory to start fresh.");
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to load checkpoint: " + checkpointFile, e);
        }
    }

    public void save() {
        try (OutputStream os = Files.newOutputStream(checkpointFile)) {
            state.store(os, "Euler computation checkpoint — do not edit manually");
        } catch (IOException e) {
            throw new RuntimeException("Failed to save checkpoint: " + checkpointFile, e);
        }
    }

    public void markSegmentDone(int index) {
        state.setProperty("segment." + index, "DONE");
    }

    public boolean isSegmentDone(int index) {
        return "DONE".equals(state.getProperty("segment." + index));
    }

    public void markMergeDone(int level, int index) {
        state.setProperty("merge." + level + "." + index, "DONE");
    }

    public boolean isMergeDone(int level, int index) {
        return "DONE".equals(state.getProperty("merge." + level + "." + index));
    }

    public void setPhase(String phase) {
        state.setProperty("phase", phase);
    }

    public String getPhase() {
        return state.getProperty("phase", "INIT");
    }

    public int getCompletedSegmentCount() {
        int count = 0;
        for (int i = 0; i < numSegments; i++) {
            if (isSegmentDone(i)) count++;
        }
        return count;
    }

    public void setOutputDigitsWritten(long digits) {
        state.setProperty("output.digitsWritten", String.valueOf(digits));
    }

    public long getOutputDigitsWritten() {
        return Long.parseLong(state.getProperty("output.digitsWritten", "0"));
    }
}
