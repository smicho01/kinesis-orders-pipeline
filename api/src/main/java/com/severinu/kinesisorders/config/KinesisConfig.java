package com.severinu.kinesisorders.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;

/**
 * Creates the AWS SDK v2 Kinesis client used by the whole application.
 *
 * <p>Credentials are resolved by the SDK's default provider chain: environment
 * variables or the local AWS profile during development, and the instance profile
 * role on EC2. No access keys are stored in the application.
 */
@Configuration
public class KinesisConfig {

    @Bean
    public KinesisClient kinesisClient(KinesisProperties properties) {
        return KinesisClient.builder()
                .region(Region.of(properties.region()))
                .build();
    }
}