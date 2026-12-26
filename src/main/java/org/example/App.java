package org.example;

import java.net.URI;
import java.time.Duration;

public final class App {
    public static void main(String[] args) throws Exception {
        ResumableDownloader downloader = ResumableDownloader.newBuilder()
//                .threads(4)
                .maxRetries(10)
                .retryBackoff(Duration.ofSeconds(1), Duration.ofSeconds(2))
                .readStallTimeout(Duration.ofSeconds(10))
//                .verifySha256("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
                .progressListener(ResumableDownloader.ProgressListener.console())
                .build();

        downloader.download(
                "com.jetbrains.intellij.idea",
                "idea",
                "2026.2.3",
                "jar",
                URI.create("https://cache-redirector.jetbrains.com/www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea/idea/2026.2.3/idea-2026.2.3-sources.jar"));
    }
}
