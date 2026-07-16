package com.insightfin.coreapi.adapter.in.web;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Unauthenticated wake-up target for the scheduled GitHub Actions warmup
 * workflow. Container Apps only scale up from zero on incoming HTTP traffic,
 * not on a timer, so this endpoint exists purely to be pinged shortly before
 * an in-process cron (RecurringTransactionScheduler, ai-service's monthly
 * batch) is due to fire, ensuring the relevant container is already awake.
 *
 * Just receiving this request wakes core-api itself; the fire-and-forget
 * call below additionally wakes ai-service, whose ingress is internal-only
 * and therefore unreachable directly from outside the Container Apps
 * environment.
 */
@Path("/api/ops")
public class WarmupController {

    private static final Logger log = Logger.getLogger(WarmupController.class);

    @ConfigProperty(name = "ai.service.url", defaultValue = "http://ai:8081")
    String aiServiceUrl;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @GET
    @Path("/warmup")
    public Response warmup() {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiServiceUrl + "/health"))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        HTTP.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .exceptionally(err -> {
                    log.warnf("Failed to warm up AI service: %s", err.getMessage());
                    return null;
                });

        return Response.noContent().build();
    }
}
