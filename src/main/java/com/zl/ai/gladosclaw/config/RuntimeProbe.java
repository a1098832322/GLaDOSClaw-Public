package com.zl.ai.gladosclaw.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Bounded, read-only process probe for version and capability discovery. */
public final class RuntimeProbe {
    public enum Status { SUCCESS, FAILED, TIMEOUT, UNAVAILABLE }
    public record Result(Status status, String output, long durationMs) { }

    private static final int MAX_OUTPUT_BYTES = 16 * 1024;
    private RuntimeProbe() { }

    public static Result run(List<String> command, long timeoutMs) {
        long start = System.nanoTime();
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException | RuntimeException e) {
            return result(Status.UNAVAILABLE, "", start);
        }
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> drain(process.getInputStream(), captured), "runtime-probe-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                return result(Status.TIMEOUT, "", start);
            }
            // A descendant may keep the pipe open after the probe exits.
            reader.join(100);
            if (reader.isAlive()) return result(Status.FAILED, "", start);
            return result(process.exitValue() == 0 ? Status.SUCCESS : Status.FAILED,
                    decode(captured.toByteArray()), start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return result(Status.FAILED, "", start);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            try { process.getInputStream().close(); } catch (IOException ignored) { }
        }
    }

    private static void drain(InputStream stream, ByteArrayOutputStream output) {
        try (stream) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                int remaining = MAX_OUTPUT_BYTES - output.size();
                if (remaining > 0) output.write(buffer, 0, Math.min(count, remaining));
            }
        } catch (IOException ignored) { }
    }

    static String decode(byte[] bytes) {
        boolean utf16le = bytes.length >= 2 && ((bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe)
                || (bytes[1] == 0 && bytes[0] != 0));
        return new String(bytes, utf16le ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8)
                .replace("\uFEFF", "").replace("\u0000", "").trim();
    }

    private static Result result(Status status, String output, long start) {
        return new Result(status, output, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }
}
