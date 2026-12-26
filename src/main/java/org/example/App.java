import org.example.ResumableDownloader;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

public final class App {
    public static void main(String[] args) throws Exception {
        ResumableDownloader downloader = ResumableDownloader.newBuilder()
                .bearerToken("your-api-token")
                .header("User-Agent", "MyDownloader/1.0")
                .maxRetries(8)
                .retryBackoff(Duration.ofSeconds(2), Duration.ofSeconds(30))
                .readStallTimeout(Duration.ofSeconds(15))
                .verifySha256("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
                .progressListener(ResumableDownloader.ProgressListener.console())
                .build();

        downloader.download(
                URI.create("https://example.com"),
                Path.of("downloads/sdk-25.tar.gz")
        );
    }
}
