package com.insightfin.coreapi.adapter.out.ai;

import com.insightfin.coreapi.domain.event.GoalContributedEvent;
import com.insightfin.coreapi.domain.event.TransactionCreatedEvent;
import com.insightfin.coreapi.domain.port.out.EventPublisher;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Notifies the AI service of transaction/goal events via a fire-and-forget HTTP
 * call to its existing {@code POST /analyze} endpoint (which itself schedules the
 * LLM analysis as a background task), instead of publishing to a message broker.
 *
 * Replaces the former Kafka-based publisher: at this app's volume, a dedicated
 * broker (Azure Event Hubs) cost more than the rest of the infra combined for a
 * handful of events per day. Errors are logged, never thrown — the transaction or
 * goal contribution is already durable in the DB by the time this fires, so a
 * failed notification should not fail the user's request.
 */
@ApplicationScoped
public class HttpEventPublisher implements EventPublisher {

    private static final Logger log = Logger.getLogger(HttpEventPublisher.class);

    @ConfigProperty(name = "ai.service.url", defaultValue = "http://ai:8081")
    String aiServiceUrl;

    @ConfigProperty(name = "app.internal.shared-secret")
    Optional<String> internalSharedSecret;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @Override
    public void publishTransactionCreated(TransactionCreatedEvent event) {
        analyze(event.userId(), "ALERT");
    }

    @Override
    public void publishGoalContributed(GoalContributedEvent event) {
        analyze(event.userId(), "GOAL_PROJECTION");
    }

    private void analyze(UUID userId, String type) {
        String body = "{\"userId\":\"" + userId + "\",\"type\":\"" + type + "\"}";

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(aiServiceUrl + "/analyze"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));

        String secret = internalSharedSecret.orElse("");
        if (!secret.isBlank()) {
            builder.header("X-Internal-Auth", secret);
        }

        HTTP.sendAsync(builder.build(), HttpResponse.BodyHandlers.discarding())
                .thenAccept(response -> {
                    if (response.statusCode() >= 400) {
                        log.errorf("AI service /analyze rejected %s event for user %s: HTTP %d",
                                type, userId, response.statusCode());
                    }
                })
                .exceptionally(err -> {
                    log.errorf("Failed to notify AI service of %s event for user %s: %s",
                            type, userId, err.getMessage());
                    return null;
                });
    }
}
