package net.slavus.spaas;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@FeignClient(name = "caddyApiClient", url = "${caddy.api.url:http://localhost:2019}")
public interface CaddyApiClient {

    // --- Core Admin API ---

    @PostMapping(value = "/load", consumes = "application/json")
    ResponseEntity<Void> loadConfig(@RequestBody String config);

    @PostMapping("/stop")
    ResponseEntity<Void> stopServer();

    // --- Config Manipulation ---

    @GetMapping("/config/{path}")
    ResponseEntity<String> getConfig(@PathVariable("path") String path);


}