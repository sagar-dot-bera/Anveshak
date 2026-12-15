package com.anveshak;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@org.springframework.boot.context.properties.EnableConfigurationProperties(com.anveshak.config.RagProperties.class)
@SpringBootApplication
@ConfigurationPropertiesScan
public class AnveshakApplication {
    public static void main(String[] args) {
        SpringApplication.run(AnveshakApplication.class, args);
    }
}
