package net.slavus.spaas;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.containers.output.Slf4jLogConsumer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest
public class CaddyApiClientTest {
  private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(CaddyApiClientTest.class);

    @Container
    private static final GenericContainer<?> caddyContainer = new GenericContainer<>("caddy:2.10.0")
            .withExposedPorts(80,443,2019)
            .withFileSystemBind("./Caddyfile",  "/etc/caddy/Caddyfile")
            .withCommand("caddy run --config /etc/caddy/Caddyfile");

    static {
      caddyContainer.start();
      caddyContainer.followOutput(new Slf4jLogConsumer(LOGGER));
    }

    @Autowired
    private CaddyApiClient caddyApiClient;

    @DynamicPropertySource
    static void registerCaddyProperties(DynamicPropertyRegistry registry) {
        caddyContainer.start(); // Ensure the container is started
        String caddyUrl = "http://" + caddyContainer.getHost() + ":" + caddyContainer.getMappedPort(2019);
        registry.add("caddy.api.url", () -> caddyUrl);
    }

    @BeforeAll
    static void setup() {
        assertThat(caddyContainer).isNotNull();
        assertThat(caddyContainer.isRunning()).isTrue();
    }

    @Test
    void testGetConfig() {
        String config = caddyApiClient.getConfig("").getBody(); // Extracting body from ResponseEntity
        LOGGER.info("Caddy Config: {}", config);
        assertThat(config).isNotNull();
        String config1 = caddyApiClient.getConfig("/apps/http").getBody(); // Extracting body from ResponseEntity
        LOGGER.info("Caddy Config: {}", config1);
        assertThat(config1).isNotNull();
    }


}