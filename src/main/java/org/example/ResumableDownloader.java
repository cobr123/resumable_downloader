package org.example;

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
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;

import org.w3c.dom.Document;
import org.xml.sax.SAXException;

public final class ResumableDownloader {

    public static void main(String[] args) throws Exception {
        if (System.getProperty("url") == null) {
            System.err.println("'url' is required parameter");
            System.err.println("example: java -Durl='https://example.com/my-library-1.0.jar' ResumableDownloader.java");
            return;
        }
        ResumableDownloader downloader = ResumableDownloader.newBuilder()
                .bufferSize(Integer.parseInt(System.getProperty("buffer_size", String.valueOf(64 * 1024))))
                .threads(Integer.parseInt(System.getProperty("threads", "1")))
                .maxRetries(Integer.parseInt(System.getProperty("max_retries", "-10")))
                .retryBackoff(
                        Duration.parse(System.getProperty("initial_retry_delay", "PT1S")),
                        Duration.parse(System.getProperty("max_retry_delay", "PT2S"))
                )
                .readStallTimeout(Duration.parse(System.getProperty("read_stall_timeout", "PT10S")))
                .verifyChecksum(System.getProperty("checksum_algorithm", "SHA-256"), System.getProperty("checksum_expected_hex", ""))
                .progressListener(ResumableDownloader.ProgressListener.console())
                .build();

        downloader.download(URI.create(System.getProperty("url")));
    }

    public Path download(
            URI uri
    ) throws IOException, InterruptedException, XPathExpressionException, ParserConfigurationException, SAXException {
        Objects.requireNonNull(uri, "uri");

        PomMetadata pom = fetchPomMetadata(uri);
        String group = pom.group();
        String artifact = pom.artifact();
        String version = pom.version();

        Path destination = Path.of(System.getenv("HOME"), ".gradle")
                .resolve("manual-maven-repo", group.split("\\."))
                .resolve(artifact, version)
                .resolve(Path.of(uri.getPath()).getFileName());
        System.out.println("destination = " + destination);
        Path parent = destination.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        if (threads > 1) {
            Path result = downloadMultiThreaded(uri, destination);
            savePom(parent, artifact, version, pom.content());
            return result;
        } else {
            Path result = downloadSingleThreaded(uri, destination);
            savePom(parent, artifact, version, pom.content());
            return result;
        }
    }

    private PomMetadata fetchPomMetadata(URI uri) throws IOException, InterruptedException, ParserConfigurationException, SAXException, XPathExpressionException {
        String path = uri.getPath();
        int lastSlash = path.lastIndexOf('/');
        String filename = path.substring(lastSlash + 1);

        String pomFilename = filename;
        int dotIdx = filename.lastIndexOf('.');
        if (dotIdx != -1) {
            String nameWithoutExt = filename.substring(0, dotIdx);
            int dashIdx = nameWithoutExt.lastIndexOf('-');
            if (dashIdx != -1) {
                // Try to strip classifier (e.g., -sources, -javadoc)
                // This is a heuristic.
                String potentialBase = nameWithoutExt.substring(0, dashIdx);
                // In a real world scenario, we'd check if potentialBase.pom exists.
                // For simplicity, we'll try to strip the last part if it looks like a classifier.
                // Common classifiers: sources, javadoc, classifier-name.
                // If we can't be sure, we just use the filename without extension + .pom
                // But if it's "idea-2026.2.3-sources.jar", we want "idea-2026.2.3.pom"
                // Let's try to detect if there's a version-like pattern.
                // Since we don't have a full maven resolver, we'll try the most likely one:
                // remove the last dash-separated part and append .pom
                pomFilename = potentialBase + ".pom";
            } else {
                pomFilename = nameWithoutExt + ".pom";
            }
        }

        String pomUriStr = uri.getScheme() + "://" + uri.getHost() + path.substring(0, lastSlash + 1) + pomFilename;
        System.out.println("pom url " + pomUriStr);
        URI pomUri = URI.create(pomUriStr);

        HttpRequest request = HttpRequest.newBuilder(pomUri).GET().build();
        HttpResponse<byte[]> response = null;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            response = null;
        }

        if (response == null || response.statusCode() != 200) {
            // Fallback: try original filename without extension + .pom
            if (!pomFilename.equals(filename.substring(0, filename.lastIndexOf('.')) + ".pom")) {
                pomUriStr = uri.getScheme() + "://" + uri.getHost() + path.substring(0, lastSlash + 1) + filename.substring(0, filename.lastIndexOf('.')) + ".pom";
                System.out.println("Fallback: pom url " + pomUriStr);
                pomUri = URI.create(pomUriStr);
                response = client.send(HttpRequest.newBuilder(pomUri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            }
            if (response.statusCode() != 200) {
                throw new IOException("Failed to download POM from " + pomUri + " status: " + response.statusCode());
            }
        }

        byte[] content = response.body();
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new java.io.ByteArrayInputStream(content));
        XPath xpath = XPathFactory.newInstance().newXPath();

        String groupId = xpath.evaluate("/project/groupId", doc);
        String artifactId = xpath.evaluate("/project/artifactId", doc);
        String version = xpath.evaluate("/project/version", doc);

        if (groupId.isEmpty() || artifactId.isEmpty() || version.isEmpty()) {
            throw new IOException("POM is missing essential coordinates (group, artifact, or version)");
        }

        return new PomMetadata(groupId, artifactId, version, content);
    }

    private void savePom(Path parent, String artifact, String version, byte[] content) {
        Path pomPath = parent.resolve(artifact + "-" + version + ".pom");
        try {
            Files.write(pomPath, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            System.out.println("\nPom saved to " + pomPath);
        } catch (IOException ignored) {
        }
    }

    private Path downloadSingleThreaded(
            URI uri,
            Path destination
    ) throws IOException, InterruptedException {
        Path partFile = destination.resolveSibling(destination.getFileName() + ".part");
        Path metaFile = destination.resolveSibling(destination.getFileName() + ".etag");

        ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "resumable-download-watchdog");
            t.setDaemon(true);
            return t;
        });

        int attempt = 0;

        try {
            while (true) {
                long existingBytes = Files.exists(partFile) ? Files.size(partFile) : 0L;
                String savedValidator = readValidator(metaFile);

                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri).GET();
                headers.forEach(reqBuilder::header);

                if (existingBytes > 0) {
                    reqBuilder.header("Range", "bytes=" + existingBytes + "-");
                    if (savedValidator != null) {
                        reqBuilder.header("If-Range", savedValidator);
                    }
                }

                AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
                AtomicBoolean stalled = new AtomicBoolean(false);
                AtomicReference<InputStream> activeStream = new AtomicReference<>();
                Thread callerThread = Thread.currentThread();
                long stallTimeoutNanos = readStallTimeout.toNanos();

                ScheduledFuture<?> watchdogTask = watchdog.scheduleAtFixedRate(() -> {
                    if (System.nanoTime() - lastActivityNanos.get() > stallTimeoutNanos) {
                        if (stalled.compareAndSet(false, true)) {
                            InputStream in = activeStream.get();
                            if (in != null) {
                                try {
                                    in.close();
                                } catch (IOException ignored) {
                                }
                            } else {
                                callerThread.interrupt();
                            }
                        }
                    }
                }, 1, 1, TimeUnit.SECONDS);

                try {
                    HttpResponse<InputStream> response =
                            client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());

                    lastActivityNanos.set(System.nanoTime());
                    int status = response.statusCode();

                    if (status == 416) {
                        verifyChecksumIfConfigured(partFile);
                        finalizeDownload(partFile, metaFile, destination);
                        progressListener.onComplete(destination);
                        return destination;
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
                        writeMode = StandardOpenOption.TRUNCATE_EXISTING;
                        startOffset = 0L;
                    }

                    long totalBytes = resolveTotalBytes(response.headers(), status, startOffset);

                    try (InputStream in = response.body();
                         OutputStream out = Files.newOutputStream(
                                 partFile, StandardOpenOption.CREATE, writeMode)) {
                        activeStream.set(in);
                        copyWithProgress(in, out, startOffset, totalBytes, lastActivityNanos);
                    }

                    verifyChecksumIfConfigured(partFile);
                    finalizeDownload(partFile, metaFile, destination);
                    progressListener.onComplete(destination);
                    return destination;

                } catch (InterruptedException ie) {
                    if (stalled.get()) {
                        Thread.interrupted();
                        IOException stallErr = new IOException(
                                "Connection stalled waiting for headers (" + readStallTimeout.toSeconds() + "s)");
                        handleRetry(stallErr, ++attempt, partFile);
                    } else {
                        throw ie;
                    }
                } catch (IOException e) {
                    IOException effectiveError = stalled.get()
                            ? new IOException("Read stalled for " + readStallTimeout.toSeconds() + "s", e)
                            : e;
                    handleRetry(effectiveError, ++attempt, partFile);
                } finally {
                    watchdogTask.cancel(false);
                }
            }
        } finally {
            watchdog.shutdownNow();
        }
    }

    private Path downloadMultiThreaded(
            URI uri,
            Path destination
    ) throws IOException, InterruptedException {
        long totalBytes = getFileSize(uri);
        if (totalBytes == -1) {
            return downloadSingleThreaded(uri, destination);
        }

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(threads);
        AtomicLong totalDownloaded = new AtomicLong(0);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();

        long chunkSize = (totalBytes + threads - 1) / threads;

        for (int i = 0; i < threads; i++) {
            final int chunkIndex = i;
            final long start = (long) i * chunkSize;
            final long end = Math.min(start + chunkSize - 1, totalBytes - 1);

            if (start >= totalBytes) break;

            futures.add(executor.submit(() -> {
                try {
                    downloadChunk(chunkIndex, start, end, totalBytes, uri, destination, totalDownloaded);
                } catch (IOException | InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }));
        }

        // Progress monitor thread
        Thread monitor = new Thread(() -> {
            long startTime = System.nanoTime();
            long lastPrinted = 0;
            while (!executor.isShutdown()) {
                try {
                    Thread.sleep(200);
                    long current = totalDownloaded.get();
                    long now = System.nanoTime();
                    double elapsed = (now - startTime) / 1_000_000_000.0;
                    double speed = current / elapsed;
                    progressListener.onProgress(current, totalBytes, speed);
                } catch (InterruptedException e) {
                    break;
                }
            }
        });
        monitor.setDaemon(true);
        monitor.start();

        try {
            for (java.util.concurrent.Future<?> future : futures) {
                future.get();
            }
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof IOException ioException) throw ioException;
            if (e.getCause() instanceof InterruptedException ie) throw ie;
            throw new IOException(e.getCause());
        } finally {
            executor.shutdown();
        }

        mergeParts(destination, totalBytes);

        verifyChecksumIfConfigured(destination);
        progressListener.onComplete(destination);
        return destination;
    }

    private long getFileSize(URI uri) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        return response.headers().firstValueAsLong("Content-Length").orElse(-1L);
    }

    private void downloadChunk(int index, long start, long end, long totalBytes, URI uri, Path destination, AtomicLong totalDownloaded)
            throws IOException, InterruptedException {
        Path chunkFile = destination.resolveSibling(destination.getFileName() + ".part" + index);
        long existingBytes = Files.exists(chunkFile) ? Files.size(chunkFile) : 0L;
        long currentStart = start + existingBytes;

        if (currentStart > end) {
            totalDownloaded.addAndGet(existingBytes);
            return;
        }

        int attempt = 0;
        while (true) {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri).GET();
            headers.forEach(reqBuilder::header);
            reqBuilder.header("Range", "bytes=" + currentStart + "-" + end);

            try {
                HttpResponse<InputStream> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 206 && response.statusCode() != 200) {
                    throw new IOException("Unexpected status: " + response.statusCode());
                }

                try (InputStream in = response.body();
                     OutputStream out = Files.newOutputStream(chunkFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {

                    byte[] buffer = new byte[bufferSize];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        totalDownloaded.addAndGet(read);
                    }
                }
                return;
            } catch (IOException e) {
                if (maxRetries > 0 && ++attempt > maxRetries) throw e;
                Thread.sleep(initialRetryDelay.toMillis() * attempt);
                currentStart = Files.exists(chunkFile) ? Files.size(chunkFile) : start;
                if (currentStart > end) return;
            }
        }
    }

    private void mergeParts(Path destination, long totalBytes) throws IOException {
        try (java.nio.channels.FileChannel outChannel = java.nio.channels.FileChannel.open(destination,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            outChannel.truncate(totalBytes);
            for (int i = 0; i < threads; i++) {
                Path chunkFile = destination.resolveSibling(destination.getFileName() + ".part" + i);
                if (!Files.exists(chunkFile)) continue;

                long offset = (long) i * ((totalBytes + threads - 1) / threads);
                try (java.nio.channels.FileChannel inChannel = java.nio.channels.FileChannel.open(chunkFile, java.nio.file.StandardOpenOption.READ)) {
                    inChannel.transferTo(0, inChannel.size(), outChannel.position(offset));
                }
                Files.delete(chunkFile);
            }
        }
    }


    private void handleRetry(IOException error, int attempt, Path partFile)
            throws IOException, InterruptedException {
        if (attempt > maxRetries) {
            throw new IOException("Download failed after " + maxRetries + " retries", error);
        }
        long currentSize = Files.exists(partFile) ? Files.size(partFile) : 0L;
        progressListener.onRetry(attempt, maxRetries, currentSize, error);

        long delayMillis = Math.min(
                initialRetryDelay.toMillis() * attempt,
                maxRetryDelay.toMillis()
        );
        Thread.sleep(delayMillis);
    }

    private void copyWithProgress(InputStream in, OutputStream out,
                                  long startOffset, long totalBytes,
                                  AtomicLong lastActivityNanos) throws IOException {
        byte[] buffer = new byte[bufferSize];
        long downloadedTotal = startOffset;
        long sessionBytes = 0L;

        long startTimeNanos = System.nanoTime();
        long lastPrintNanos = startTimeNanos;
        long lastSampleNanos = startTimeNanos;
        long lastSampleBytes = 0L;
        double smoothedBytesPerSec = 0.0;

        int read;
        while ((read = in.read(buffer)) != -1) {
            lastActivityNanos.set(System.nanoTime());
            out.write(buffer, 0, read);
            downloadedTotal += read;
            sessionBytes += read;

            long now = System.nanoTime();
            if (now - lastPrintNanos >= 200_000_000L) {
                double intervalSec = (now - lastSampleNanos) / 1_000_000_000.0;
                double instantSpeed = (sessionBytes - lastSampleBytes) / intervalSec;

                smoothedBytesPerSec = (smoothedBytesPerSec == 0.0)
                        ? instantSpeed
                        : (0.3 * instantSpeed) + (0.7 * smoothedBytesPerSec);

                progressListener.onProgress(downloadedTotal, totalBytes, smoothedBytesPerSec);

                lastPrintNanos = now;
                lastSampleNanos = now;
                lastSampleBytes = sessionBytes;
            }
        }

        double totalElapsedSec = Math.max((System.nanoTime() - startTimeNanos) / 1_000_000_000.0, 0.001);
        progressListener.onProgress(downloadedTotal, totalBytes, sessionBytes / totalElapsedSec);
    }

    private void verifyChecksumIfConfigured(Path file) throws IOException {
        if (checksumAlgorithm == null || expectedChecksum == null) {
            return;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance(checksumAlgorithm);
            try (InputStream is = Files.newInputStream(file);
                 DigestInputStream dis = new DigestInputStream(is, digest)) {
                byte[] buf = new byte[bufferSize];
                while (dis.read(buf) != -1) {
                    // Hashing stream
                }
            }
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equalsIgnoreCase(expectedChecksum.trim())) {
                throw new IOException(String.format(
                        "%s checksum mismatch: expected %s but got %s",
                        checksumAlgorithm, expectedChecksum, actual));
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("Unsupported checksum algorithm: " + checksumAlgorithm, e);
        }
    }

    private static long resolveTotalBytes(HttpHeaders headers, int status, long startOffset) {
        if (status == 206) {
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

    public static final class Builder {
        private int threads = 1;
        private HttpClient client;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private Duration connectTimeout = Duration.ofSeconds(15);
        private Duration readStallTimeout = Duration.ofSeconds(20);
        private int maxRetries = 5;
        private Duration initialRetryDelay = Duration.ofSeconds(2);
        private Duration maxRetryDelay = Duration.ofSeconds(15);
        private int bufferSize = 64 * 1024;
        private String checksumAlgorithm;
        private String expectedChecksum;
        private ProgressListener progressListener = ProgressListener.noop();

        private Builder() {
        }

        public Builder threads(int threads) {
            if (threads < 1) throw new IllegalArgumentException("threads must be >= 1");
            this.threads = threads;
            return this;
        }

        public Builder httpClient(HttpClient client) {
            this.client = Objects.requireNonNull(client);
            return this;
        }

        public Builder header(String name, String value) {
            this.headers.put(Objects.requireNonNull(name), Objects.requireNonNull(value));
            return this;
        }

        public Builder bearerToken(String token) {
            return header("Authorization", "Bearer " + Objects.requireNonNull(token));
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = Objects.requireNonNull(connectTimeout);
            return this;
        }

        public Builder readStallTimeout(Duration readStallTimeout) {
            this.readStallTimeout = Objects.requireNonNull(readStallTimeout);
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder retryBackoff(Duration initialDelay, Duration maxDelay) {
            this.initialRetryDelay = Objects.requireNonNull(initialDelay);
            this.maxRetryDelay = Objects.requireNonNull(maxDelay);
            return this;
        }

        public Builder bufferSize(int bufferSize) {
            if (bufferSize <= 0) throw new IllegalArgumentException("bufferSize must be > 0");
            this.bufferSize = bufferSize;
            return this;
        }

        public Builder verifySha256(String expectedHex) {
            this.checksumAlgorithm = "SHA-256";
            this.expectedChecksum = Objects.requireNonNull(expectedHex);
            return this;
        }

        public Builder verifyChecksum(String algorithm, String expectedHex) {
            this.checksumAlgorithm = blankToNull(algorithm);
            this.expectedChecksum = blankToNull(expectedHex);
            return this;
        }

        public String blankToNull(String str) {
            return (str == null || str.isBlank()) ? null : str;
        }

        public Builder progressListener(ProgressListener listener) {
            this.progressListener = Objects.requireNonNull(listener);
            return this;
        }

        public ResumableDownloader build() {
            return new ResumableDownloader(this);
        }
    }

    private static final class ConsoleProgressListener implements ProgressListener {
        @Override
        public void onProgress(long current, long total, double bytesPerSec) {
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
                System.out.printf("\rDownloaded: %s | %s   ", formatBytes(current), speedStr);
            }
            System.out.flush();
        }

        @Override
        public void onRetry(int attempt, int maxRetries, long resumeOffset, Throwable cause) {
            System.err.printf("%n%s. Retrying (%d/%d) from byte %d...%n",
                    cause.getMessage(), attempt, maxRetries, resumeOffset);
        }

        @Override
        public void onComplete(Path destination) {
            System.out.println("\nSaved to " + destination);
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
    }

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(long bytesDownloaded, long totalBytes, double bytesPerSecond);

        default void onRetry(int attempt, int maxRetries, long resumeOffset, Throwable cause) {
        }

        default void onComplete(Path destination) {
        }

        static ProgressListener noop() {
            return (downloaded, total, speed) -> {
            };
        }

        static ProgressListener console() {
            return new ConsoleProgressListener();
        }
    }

    private final int threads;
    private final HttpClient client;
    private final Map<String, String> headers;
    private final int maxRetries;
    private final Duration initialRetryDelay;
    private final Duration maxRetryDelay;
    private final Duration readStallTimeout;
    private final int bufferSize;
    private final String checksumAlgorithm;
    private final String expectedChecksum;
    private final ProgressListener progressListener;

    private ResumableDownloader(Builder builder) {
        this.threads = builder.threads;
        this.client = builder.client != null
                ? builder.client
                : HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(builder.connectTimeout)
                .build();
        this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(builder.headers));
        this.maxRetries = builder.maxRetries;
        this.initialRetryDelay = builder.initialRetryDelay;
        this.maxRetryDelay = builder.maxRetryDelay;
        this.readStallTimeout = builder.readStallTimeout;
        this.bufferSize = builder.bufferSize;
        this.checksumAlgorithm = builder.checksumAlgorithm;
        this.expectedChecksum = builder.expectedChecksum;
        this.progressListener = builder.progressListener;
    }

    public static Builder newBuilder() {
        return new Builder();
    }

    private record PomMetadata(String group, String artifact, String version, byte[] content) {
    }
}
