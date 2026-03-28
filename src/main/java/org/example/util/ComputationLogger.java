package org.example.util;

import java.io.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Thread-safe logger for tracking computation progress, thread activity,
 * and performance metrics across all Euler number algorithms.
 */
public class ComputationLogger {

    public enum Level {
        DEBUG(0), INFO(1), WARN(2), ERROR(3);

        final int value;

        Level(int value) {
            this.value = value;
        }
    }

    private final Level minLevel;
    private final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private PrintWriter fileWriter;

    public ComputationLogger(Level minLevel, boolean fileLogging, String algorithmName, long defaultDigits) {
        this.minLevel = minLevel;
        if (fileLogging) {
            try {
                String filename = "euler_" + LocalDateTime.now().format(
                        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".log";
                fileWriter = new PrintWriter(new BufferedWriter(new FileWriter(filename)), true);
                System.out.println("Log file: " + filename);
            } catch (IOException e) {
                System.err.println("Warning: Could not create log file: " + e.getMessage());
            }
        }
    }

    public synchronized void log(Level level, String format, Object... args) {
        if (level.value < minLevel.value) return;

        String timestamp = LocalDateTime.now().format(formatter);
        String threadName = Thread.currentThread().getName();
        String message = args.length > 0 ? String.format(format, args) : format;
        String line = String.format("[%s] [%-5s] [%-20s] %s", timestamp, level, truncate(threadName, 20), message);

        System.out.println(line);
        if (fileWriter != null) {
            fileWriter.println(line);
        }
    }

    public void debug(String format, Object... args) {
        log(Level.DEBUG, format, args);
    }

    public void info(String format, Object... args) {
        log(Level.INFO, format, args);
    }

    public void warn(String format, Object... args) {
        log(Level.WARN, format, args);
    }

    public void error(String format, Object... args) {
        log(Level.ERROR, format, args);
    }

    /**
     * Prints a raw line without formatting (for results/tables).
     */
    public synchronized void raw(String format, Object... args) {
        String message = args.length > 0 ? String.format(format, args) : format;
        System.out.println(message);
        if (fileWriter != null) {
            fileWriter.println(message);
        }
    }

    public synchronized void close() {
        if (fileWriter != null) {
            fileWriter.flush();
            fileWriter.close();
        }
    }

    private static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen - 2) + "..";
    }
}
