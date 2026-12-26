import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Optional;

public class ResumableDownloader {

    public static void downloadWithResume(URI uri, Path destination, int maxRetries)
            throws IOException, InterruptedException {

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        Path partFile = destination.resolveSibling(destination.getFileName() + ".part");
        Path metaFile = destination.resolveSibling(destination.getFileName() + ".etag");

        int attempt = 0;

        while (true) {
            long existingBytes = Files.exists(partFile) ? Files.size(partFile) : 0L;
            String savedValidator = readValidator(metaFile);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri).GET();

            if (existingBytes > 0) {
                reqBuilder.header("Range", "bytes=" + existingBytes + "-");
                if (savedValidator != null) {
                    reqBuilder.header("If-Range", savedValidator);
                }
            }

            try {
                HttpResponse<InputStream> response =
                        client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());

                int status = response.statusCode();

                if (status == 416) {
                    finalizeDownload(partFile, metaFile, destination);
                    System.out.println("\rDownload already complete.");
                    return;
                }

                if (status != 200 && status != 206) {
                    throw new IOException("Unexpected HTTP status: " + status);
                }

                extractValidator(response.headers()).ifPresent(token -> writeValidator(metaFile, token));

                StandardOpenOption writeMode;
                long startOffset;
                if (status == 206) {
                    writeMode = StandardOpenOption.APPEND;
                    startOffset = existingBytes;
                } else {
                    if (existingBytes > 0) {
                        System.out.println("\nRemote file changed or Range ignored; restarting from byte 0.");
                    }
                    writeMode = StandardOpenOption.TRUNCATE_EXISTING;
                    startOffset = 0L;
                }

                long totalBytes = resolveTotalBytes(response.headers(), status, startOffset);

                try (InputStream in = response.body();
                     OutputStream out = Files.newOutputStream(
                             partFile, StandardOpenOption.CREATE, writeMode)) {
                    copyWithProgress(in, out, startOffset, totalBytes);
                }

                finalizeDownload(partFile, metaFile, destination);
                System.out.println("\nDownload finished successfully.");
                return;

            } catch (IOException e) {
                attempt++;
                System.out.println(); // Move off progress bar line before printing error
                if (attempt > maxRetries) {
                    throw new IOException("Failed after " + maxRetries + " retries", e);
                }
                long currentSize = Files.exists(partFile) ? Files.size(partFile) : 0L;
                System.err.printf("Disconnected (%s). Retrying (%d/%d) from byte %d...%n",
                        e.getMessage(), attempt, maxRetries, currentSize);

                Thread.sleep(Duration.ofSeconds(Math.min(2L * attempt, 10L)));
            }
        }
    }

    private static void copyWithProgress(InputStream in, OutputStream out,
                                         long startOffset, long totalBytes) throws IOException {
        byte[] buffer = new byte[64 * 1024]; // 64 KB buffer
        long downloadedTotal = startOffset;
        long sessionBytes = 0L;

        long startTimeNanos = System.nanoTime();
        long lastPrintNanos = startTimeNanos;
        long lastSampleNanos = startTimeNanos;
        long lastSampleBytes = 0L;
        double smoothedBytesPerSec = 0.0;

        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            downloadedTotal += read;
            sessionBytes += read;

            long now = System.nanoTime();
            // Refresh console ~5 times per second (every 200ms)
            if (now - lastPrintNanos >= 200_000_000L) {
                double intervalSec = (now - lastSampleNanos) / 1_000_000_000.0;
                double instantSpeed = (sessionBytes - lastSampleBytes) / intervalSec;

                // Exponential moving average (30% new sample, 70% history) for stable ETA
                smoothedBytesPerSec = (smoothedBytesPerSec == 0.0)
                        ? instantSpeed
                        : (0.3 * instantSpeed) + (0.7 * smoothedBytesPerSec);

                printProgressBar(downloadedTotal, totalBytes, smoothedBytesPerSec);

                lastPrintNanos = now;
                lastSampleNanos = now;
                lastSampleBytes = sessionBytes;
            }
        }

        // Final 100% render
        double totalElapsedSec = Math.max((System.nanoTime() - startTimeNanos) / 1_000_000_000.0, 0.001);
        double avgSpeed = sessionBytes / totalElapsedSec;
        printProgressBar(downloadedTotal, totalBytes, avgSpeed);
    }

    private static void printProgressBar(long current, long total, double bytesPerSec) {
        String speedStr = formatBytes((long) bytesPerSec) + "/s";

        if (total > 0) {
            int barWidth = 30;
            double ratio = Math.min(1.0, (double) current / total);
            int filled = (int) (ratio * barWidth);

            String bar = "=".repeat(Math.max(0, filled > 0 ? filled - 1 : 0))
                    + (filled > 0 && filled < barWidth ? ">" : (filled == barWidth ? "=" : ""))
                    + " ".repeat(Math.max(0, barWidth - filled));

            long remainingBytes = Math.max(0L, total - current);
            String etaStr = (bytesPerSec > 0)
                    ? formatDuration((long) (remainingBytes / bytesPerSec))
                    : "--:--";

            System.out.printf("\r[%s] %5.1f%% | %s / %s | %s | ETA %s   ",
                    bar, ratio * 100.0, formatBytes(current), formatBytes(total), speedStr, etaStr);
        } else {
            // Fallback when server uses chunked encoding without Content-Length
            System.out.printf("\rDownloaded: %s | %s   ", formatBytes(current), speedStr);
        }
        System.out.flush();
    }

    private static long resolveTotalBytes(HttpHeaders headers, int status, long startOffset) {
        if (status == 206) {
            // Content-Range format: "bytes 1024-2047/2048" or "bytes 1024-2047/*"
            Optional<String> contentRange = headers.firstValue("Content-Range");
            if (contentRange.isPresent()) {
                String val = contentRange.get();
                int slashIdx = val.lastIndexOf('/');
                if (slashIdx != -1) {
                    String totalPart = val.substring(slashIdx + 1).trim();
                    if (!totalPart.equals("*")) {
                        try {
                            return Long.parseLong(totalPart);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
        }
        long contentLength = headers.firstValueAsLong("Content-Length").orElse(-1L);
        return contentLength > 0 ? startOffset + contentLength : -1L;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        int exp = (int) (Math.log(bytes) / Math.log(1024));
        char unit = "KMGTPE".charAt(exp - 1);
        return String.format("%.1f %ciB", bytes / Math.pow(1024, exp), unit);
    }

    private static String formatDuration(long seconds) {
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%02d:%02d", m, s);
    }

    private static Optional<String> extractValidator(HttpHeaders headers) {
        Optional<String> etag = headers.firstValue("ETag")
                .map(String::trim)
                .filter(tag -> !tag.startsWith("W/"));
        return etag.isPresent() ? etag : headers.firstValue("Last-Modified").map(String::trim);
    }

    private static String readValidator(Path metaFile) {
        try {
            if (Files.exists(metaFile)) {
                String val = Files.readString(metaFile).trim();
                return val.isEmpty() ? null : val;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static void writeValidator(Path metaFile, String token) {
        try {
            Files.writeString(metaFile, token,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    private static void finalizeDownload(Path partFile, Path metaFile, Path destination)
            throws IOException {
        Files.move(partFile, destination,
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        Files.deleteIfExists(metaFile);
    }

    public static void main(String[] args) throws Exception {
        downloadWithResume(
                URI.create("https://example.com"),
                Path.of("large-archive.zip"),
                5
        );
    }
}
