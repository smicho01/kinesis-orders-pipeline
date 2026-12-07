package com.severinu.kinesisorders;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class KinesisOrdersApiApplication {

	public static void main(String[] args) {
		SpringApplication.run(KinesisOrdersApiApplication.class, args);
	}

}
