package org.example;

import java.net.URI;
import java.time.Duration;

public final class App {
    public static void main(String[] args) throws Exception {
        ResumableDownloader downloader = ResumableDownloader.newBuilder()
                .bufferSize(Integer.parseInt(System.getProperty("buffer_size", String.valueOf(64 * 1024))))
                .threads(Integer.parseInt(System.getProperty("threads", "1")))
                .maxRetries(Integer.parseInt(System.getProperty("max_retries", "10")))
                .retryBackoff(
                        Duration.parse(System.getProperty("initial_retry_delay", "1s")),
                        Duration.parse(System.getProperty("max_retry_delay", "2s"))
                )
                .readStallTimeout(Duration.parse(System.getProperty("read_stall_timeout", "10s")))
                .verifyChecksum(System.getProperty("checksum_algorithm", ""), System.getProperty("checksum_expected_hex", ""))
                .progressListener(ResumableDownloader.ProgressListener.console())
                .build();

        downloader.download(URI.create("https://cache-redirector.jetbrains.com/www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea/idea/2026.2.3/idea-2026.2.3-sources.jar"));
    }
}
