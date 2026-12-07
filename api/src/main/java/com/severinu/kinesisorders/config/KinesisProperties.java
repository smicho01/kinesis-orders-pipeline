package com.severinu.kinesisorders.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Kinesis settings bound from the {@code app.kinesis} section of application.yml.
 *
 * <p>Validated at startup, so a missing stream name stops the application
 * immediately instead of failing later on the first request.
 *
 * @param streamName     name of the Kinesis Data Stream the API writes to
 * @param region         AWS region of the stream, for example {@code eu-west-2}
 * @param maxRetries     how many times records rejected by PutRecords are retried
 * @param retryBaseDelay base delay of the exponential backoff between retries
 */
@Validated
@ConfigurationProperties(prefix = "app.kinesis")
public record KinesisProperties(
        @NotBlank String streamName,
        @NotBlank String region,
        @DefaultValue("5") @Min(0) int maxRetries,
        @DefaultValue("100ms") @NotNull Duration retryBaseDelay
) {
}