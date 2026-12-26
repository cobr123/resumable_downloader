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
                    return;
                }

                if (status != 200 && status != 206) {
                    throw new IOException("Unexpected HTTP status: " + status);
                }

                // Update stored ETag / Last-Modified (especially important on 200 full restarts)
                extractValidator(response.headers()).ifPresent(token -> writeValidator(metaFile, token));

                StandardOpenOption writeMode;
                if (status == 206) {
                    writeMode = StandardOpenOption.APPEND;
                } else {
                    if (existingBytes > 0) {
                        System.out.println("Remote file changed or Range ignored; restarting from byte 0.");
                    }
                    writeMode = StandardOpenOption.TRUNCATE_EXISTING;
                }

                try (InputStream in = response.body();
                     OutputStream out = Files.newOutputStream(
                             partFile, StandardOpenOption.CREATE, writeMode)) {
                    in.transferTo(out);
                }

                finalizeDownload(partFile, metaFile, destination);
                System.out.println("Download finished successfully.");
                return;

            } catch (IOException e) {
                attempt++;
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

    private static Optional<String> extractValidator(HttpHeaders headers) {
        // Strong ETag is preferred; ignore weak ETags ("W/...") as RFC 9110 forbids them in If-Range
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
