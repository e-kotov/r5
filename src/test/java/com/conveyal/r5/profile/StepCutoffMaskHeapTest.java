package com.conveyal.r5.profile;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// End-to-end memory checks of the step-cutoff mask path through PerTargetPropagater.propagate(), each in a separate
/// JVM with a fixed maximum heap (StepCutoffMaskHeapProbe). 240 iterations, 1,000,000 targets and six cutoffs need
/// 192,000,000 bytes of masks, which cannot be allocated in a 128 MiB heap.
public class StepCutoffMaskHeapTest {

    private record Run (int exit, String output) {
        String line (String prefix) {
            for (String l : output.split("\n")) if (l.startsWith(prefix)) return l;
            return null;
        }
        long counter (String name) {
            String counters = line("COUNTERS ");
            Matcher m = Pattern.compile("\\b" + name + "=(\\d+)").matcher(counters == null ? "" : counters);
            return m.find() ? Long.parseLong(m.group(1)) : -1;
        }
    }

    private static Run probe (String maxHeap, int width, int height, int n) throws Exception {
        return probe(maxHeap, width, height, n, 0);
    }

    private static Run probe (String maxHeap, int width, int height, int n, int leaveUnusedMib) throws Exception {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        Path log = Files.createTempFile("step-cutoff-mask-heap", ".log");
        try {
            Process process = new ProcessBuilder(List.of(java, "-Xmx" + maxHeap, "-cp",
                    System.getProperty("java.class.path"), StepCutoffMaskHeapProbe.class.getName(),
                    Integer.toString(width), Integer.toString(height), Integer.toString(n),
                    Integer.toString(leaveUnusedMib)))
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (!process.waitFor(10, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new AssertionError("Probe did not finish within ten minutes.");
            }
            String output = Files.readString(log, StandardCharsets.UTF_8);
            // Keep the probe's own report in the test output; R5 logging lines are dropped.
            for (String l : output.split("\n")) {
                if (l.startsWith("ACCESSIBILITY") || l.startsWith("COUNTERS") || l.startsWith("MAX_HEAP")
                        || l.startsWith("BALLAST_OK") || l.startsWith("\tat ")
                        || l.contains("OutOfMemoryError") || l.contains("Exception")) {
                    System.out.println("probe -Xmx" + maxHeap + " " + width + "x" + height + " n=" + n + ": " + l);
                }
            }
            return new Run(process.exitValue(), output);
        } finally {
            Files.deleteIfExists(log);
        }
    }

    /// At the reviewed dimensions in a 128 MiB heap the masks do not fit. Propagation must complete through the
    /// per-iteration fallback, recorded as one memory denial, and give exactly the accessibility of the mask path in
    /// a heap large enough for the masks.
    @Test
    public void reviewedDimensionsInSmallHeapCompleteThroughFallback () throws Exception {
        Run small = probe("128m", 1000, 1000, 240);
        assertEquals(0, small.exit(), "Probe in 128 MiB failed:\n" + tail(small.output()));
        assertEquals(1, small.counter("memoryDenied"), small.line("COUNTERS "));
        assertEquals(1, small.counter("fallbackPropagations"), small.line("COUNTERS "));
        assertEquals(0, small.counter("maskOrigins"), small.line("COUNTERS "));

        Run large = probe("1g", 1000, 1000, 240);
        assertEquals(0, large.exit(), "Probe in 1 GiB failed:\n" + tail(large.output()));
        assertEquals(1, large.counter("maskOrigins"), large.line("COUNTERS "));
        assertEquals(0, large.counter("fallbackPropagations"), large.line("COUNTERS "));
        assertTrue(small.line("ACCESSIBILITY ") != null && !small.line("ACCESSIBILITY ").endsWith("total=0.0"));
        assertEquals(large.line("ACCESSIBILITY "), small.line("ACCESSIBILITY "),
                "The fallback and mask paths gave different accessibility.");
    }

    /// Masks of 30,912,000 bytes stay within a quarter of a 128 MiB heap, but other live data leave only 16 MiB of it
    /// unused. Only the free-heap check can deny this case. Propagation must complete through the fallback with the
    /// accessibility of the mask path in a larger heap.
    @Test
    public void liveDataLeavingTooLittleHeapDeniesMasksWithinShare () throws Exception {
        Run crowded = probe("128m", 460, 350, 240, 16);
        assertTrue(crowded.line("BALLAST_OK") != null, "The live data did not fit:\n" + tail(crowded.output()));
        assertEquals(0, crowded.exit(), "Probe in 128 MiB with 16 MiB unused failed:\n" + tail(crowded.output()));
        assertEquals(1, crowded.counter("memoryDenied"), crowded.line("COUNTERS "));
        assertEquals(1, crowded.counter("fallbackPropagations"), crowded.line("COUNTERS "));

        Run roomy = probe("1g", 460, 350, 240);
        assertEquals(0, roomy.exit(), "Probe in 1 GiB failed:\n" + tail(roomy.output()));
        assertEquals(1, roomy.counter("maskOrigins"), roomy.line("COUNTERS "));
        assertEquals(roomy.line("ACCESSIBILITY "), crowded.line("ACCESSIBILITY "),
                "The fallback and mask paths gave different accessibility.");
    }

    /// Dimensions whose masks fit in the same small heap must still take the mask path.
    @Test
    public void fittingDimensionsInSmallHeapTakeMaskPath () throws Exception {
        Run run = probe("128m", 100, 100, 240);
        assertEquals(0, run.exit(), "Probe failed:\n" + tail(run.output()));
        assertEquals(1, run.counter("maskOrigins"), run.line("COUNTERS "));
        assertEquals(0, run.counter("fallbackPropagations"), run.line("COUNTERS "));
        assertTrue(run.counter("memoryDenied") <= 0, run.line("COUNTERS "));
    }

    private static String tail (String output) {
        String[] lines = output.split("\n");
        StringBuilder b = new StringBuilder();
        for (int i = Math.max(0, lines.length - 25); i < lines.length; i++) b.append(lines[i]).append('\n');
        return b.toString();
    }
}
