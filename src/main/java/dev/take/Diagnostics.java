package dev.take;

import java.time.Duration;
import java.util.Locale;
import jdk.jfr.consumer.RecordingStream;

/** Opt-in sampling, never on a Minecraft or Netty callback. */
final class Diagnostics {
    private static RecordingStream stream;
    static volatile String status = "Ative Medir custos em Arquivos";

    static synchronized void sampling(boolean active) {
        if (!active) {
            if (stream != null) stream.close();
            stream = null;
            status = "Medição desativada";
            return;
        }
        if (stream != null) return;
        var events = new RecordingStream();
        stream = events;
        var samples = new Diagnostics();
        events.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10)).withStackTrace();
        events.enable("jdk.FileWrite").withoutThreshold().withoutStackTrace();
        events.onEvent("jdk.ExecutionSample", event -> {
            var trace = event.getStackTrace();
            if (trace == null) return;
            samples.total++;
            for (var frame : trace.getFrames()) {
                if (frame.getMethod().getType().getName().startsWith("dev.take.")) {
                    samples.take++;
                    break;
                }
            }
        });
        events.onEvent("jdk.FileWrite", event -> {
            String path = event.getString("path");
            if (path != null && (path.contains("replays-private") ||
                    path.replace('\\','/').contains("flashback/replays/export-")))
                samples.bytes += event.getLong("bytesWritten");
        });
        events.onFlush(samples::publish);
        Thread.ofPlatform().daemon().name("take-profile").start(() -> {
            try (events) { events.start(); }
            catch (Exception ex) { Take.LOG.warn("Take JFR stopped", ex); }
        });
    }

    private long since = System.nanoTime(), total, take, bytes;
    private void publish() {
        long now = System.nanoTime();
        if (now - since < 2_000_000_000L) return;
        String cpu = total == 0 ? "—" : String.format(Locale.ROOT, "%.1f%%", take * 100.0 / total);
        status = String.format(Locale.ROOT, "CPU* %s • %.1f KiB/s", cpu, bytes * 1e9 / (now - since) / 1024);
        Costs.JFR_SAMPLES.sample(take);
        Costs.JFR_TOTAL.sample(total);
        since = now;
        total = take = bytes = 0;
    }
}
