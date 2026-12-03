package com.sharewithus.gateway;

import com.sharewithus.saved.SavedItem;
import com.sharewithus.saved.SavedItemService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M5-06 acceptance: real loopback socket tests for GET/HEAD /download?token=...
 * covering 200 OK, HEAD, 403, 400, 404, and 405 responses.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:http_gateway_test;DB_CLOSE_DELAY=-1"
})
class HttpGatewayServerIntegrationTest {

    @Autowired
    private HttpGatewayServer gatewayServer;

    @Autowired
    private SavedItemService savedItemService;

    @Autowired
    private DownloadTokenService tokenService;

    @Autowired
    private DownloadTokenRepository tokenRepository;

    @Autowired
    private com.sharewithus.config.AppProperties appProperties;

    private Path tempDir;
    private String savedItemId;
    private String validToken;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("http-gateway-test");
        appProperties.getSaved().setDir(tempDir.resolve("saved").toString());

        Path source = tempDir.resolve("report.pdf");
        Files.write(source, "PDF-BYTES-12345".getBytes(StandardCharsets.UTF_8));

        SavedItem item = savedItemService.saveFile(
                "user-1", "src-file-1", source, "report.pdf", "application/pdf",
                "sha256-x", "Study Group", "Alice", Instant.now()).item();
        savedItemId = item.getId();

        validToken = tokenService.createTokenForSavedItem(savedItemId, "user-1").getToken();
        gatewayServer.start(0);
    }

    @AfterEach
    void tearDown() {
        gatewayServer.stop();
    }

    @Test
    void getWithValidTokenReturns200AndExactBytes() throws IOException {
        String response = sendRequest("GET", "/download?token=" + validToken);

        assertThat(response).startsWith("HTTP/1.1 200 OK");
        assertThat(response).contains("Content-Type: application/pdf");
        assertThat(response).contains("Content-Disposition: attachment; filename=\"report.pdf\"");
        assertThat(response).contains("Cache-Control: no-store");
        assertThat(response).contains("Connection: close");
        assertThat(response).endsWith("PDF-BYTES-12345");
    }

    @Test
    void headWithValidTokenReturnsHeadersOnly() throws IOException {
        String response = sendRequest("HEAD", "/download?token=" + validToken);

        assertThat(response).startsWith("HTTP/1.1 200 OK");
        assertThat(response).contains("Content-Length: 15");
        assertThat(response).doesNotContain("PDF-BYTES-12345");
    }

    @Test
    void tokenIsMultiUseUntilExpiry() throws IOException {
        assertThat(sendRequest("GET", "/download?token=" + validToken)).startsWith("HTTP/1.1 200 OK");
        assertThat(sendRequest("GET", "/download?token=" + validToken)).startsWith("HTTP/1.1 200 OK");
    }

    @Test
    void missingTokenParamReturns400() throws IOException {
        String response = sendRequest("GET", "/download");
        assertThat(response).startsWith("HTTP/1.1 400 Bad Request");
    }

    @Test
    void unknownTokenReturns403() throws IOException {
        String response = sendRequest("GET", "/download?token=does-not-exist");
        assertThat(response).startsWith("HTTP/1.1 403 Forbidden");
    }

    @Test
    void expiredTokenReturns403() throws IOException {
        DownloadToken expired = new DownloadToken(
                DownloadToken.TargetType.SAVED_ITEM,
                savedItemId,
                "user-1",
                Instant.now().minusSeconds(60));
        tokenRepository.save(expired);

        String response = sendRequest("GET", "/download?token=" + expired.getToken());
        assertThat(response).startsWith("HTTP/1.1 403 Forbidden");
    }

    @Test
    void unknownPathReturns404() throws IOException {
        String response = sendRequest("GET", "/nope?token=" + validToken);
        assertThat(response).startsWith("HTTP/1.1 404 Not Found");
    }

    @Test
    void missingDiskFileReturns404() throws IOException {
        Path ghostSource = tempDir.resolve("ghost.bin");
        Files.write(ghostSource, "GHOST".getBytes(StandardCharsets.UTF_8));
        SavedItem ghost = savedItemService.saveFile(
                "user-1", "src-ghost", ghostSource, "ghost.bin",
                "application/octet-stream", null, "ctx", "Bob", Instant.now()).item();
        // Overwrite snapshot path to a non-existent file via a fresh save then delete snapshot.
        Optional<com.sharewithus.common.DownloadFileDescriptor> desc =
                savedItemService.resolveSavedFile(ghost.getId());
        assertThat(desc).isPresent();
        Files.delete(Path.of(desc.get().storedPath()));

        String token = tokenService.createTokenForSavedItem(ghost.getId(), "user-1").getToken();
        String response = sendRequest("GET", "/download?token=" + token);
        assertThat(response).startsWith("HTTP/1.1 404 Not Found");
    }

    @Test
    void postToDownloadReturns405WithAllowHeader() throws IOException {
        String response = sendRequest("POST", "/download?token=" + validToken);

        assertThat(response).startsWith("HTTP/1.1 405 Method Not Allowed");
        assertThat(response).contains("Allow: ");
        assertThat(response).contains("GET");
        assertThat(response).contains("HEAD");
    }

    @Test
    void malformedRequestReturns400() throws IOException {
        for (int i = 0; i < 20; i++) {
            String response = sendRaw("GARBAGE REQUEST LINE\r\nHost: 127.0.0.1\r\n\r\n");
            assertThat(response).startsWith("HTTP/1.1 400 Bad Request");
        }
        String badHeaderResponse = sendRaw("GET /download HTTP/1.1\r\nInvalidHeaderWithoutColon\r\nHost: 127.0.0.1\r\n\r\n");
        assertThat(badHeaderResponse).startsWith("HTTP/1.1 400 Bad Request");
    }

    private String sendRequest(String method, String target) throws IOException {
        String request = method + " " + target + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1\r\n"
                + "User-Agent: stage3-test\r\n"
                + "\r\n";
        return sendRaw(request);
    }

    private String sendRaw(String rawRequest) throws IOException {
        int port = gatewayServer.getBoundPort();
        assertThat(port).isGreaterThan(0);

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }
}
