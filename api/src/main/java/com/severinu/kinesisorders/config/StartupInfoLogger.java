package com.severinu.kinesisorders.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Logs the target environment and Kinesis stream once the application has started.
 *
 * <p>The environment is selected with the APP_ENVIRONMENT variable rather than
 * Spring profiles, so the same jar runs anywhere and the runtime decides where data goes.
 * Stating the target in the startup log is the quickest check when data lands
 * in the wrong place.
 */
@Component
public class StartupInfoLogger {

    private static final Logger log = LoggerFactory.getLogger(StartupInfoLogger.class);

    private final String environment;
    private final KinesisProperties kinesisProperties;

    public StartupInfoLogger(@Value("${app.environment}") String environment,
                             KinesisProperties kinesisProperties) {
        this.environment = environment;
        this.kinesisProperties = kinesisProperties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void logPublishingTarget() {
        log.info("Environment: {} | Kinesis stream: {} | region: {}",
                environment, kinesisProperties.streamName(), kinesisProperties.region());
    }
}