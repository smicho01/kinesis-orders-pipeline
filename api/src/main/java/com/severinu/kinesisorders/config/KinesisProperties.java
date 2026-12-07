package com.severinu.kinesisorders.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Kinesis settings bound from the {@code app.kinesis} section of application.yml.
 *
 * <p>Validated at startup, so a missing stream name stops the application
 * immediately instead of failing later on the first request.
 *
 * @param streamName name of the Kinesis Data Stream the API writes to
 * @param region     AWS region of the stream, for example {@code eu-west-2}
 */
@Validated
@ConfigurationProperties(prefix = "app.kinesis")
public record KinesisProperties(
        @NotBlank String streamName,
        @NotBlank String region
) {
}