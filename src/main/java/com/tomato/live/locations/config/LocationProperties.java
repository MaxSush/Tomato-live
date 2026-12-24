package com.tomato.live.locations.config;


import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.locations")
public record LocationProperties(long offlineTtlSeconds) {
}
