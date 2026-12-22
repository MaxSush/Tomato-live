package com.tomato.live.common.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI tomatoLiveOpenApi()
    {
        return new OpenAPI()
                .info(new Info()
                        .title("Tomato Live API")
                        .version("0.1.0")
                        .description("Order dispatch and live tracking backend for Tomato Live"));
    }

}
