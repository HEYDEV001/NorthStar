package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses the AI provider's adapter (step 4.4b, integration-specs.md section 6) by NORTHSTAR_AI_PROVIDER: {@code none},
 * the default (a blank value is unset), until step 4.1b adds one. Any other value stops the app at startup, in every
 * process; the message names the setting, never the value.
 */
@Configuration(proxyBeanMethods = false)
class AiConfiguration {

    @Bean
    AiService aiService(@Value("${northstar.ai.provider}") String provider) {
        return switch (provider) {
            case "none", "" -> new NoAiService();
            default -> throw new IllegalStateException("NORTHSTAR_AI_PROVIDER must be none");
        };
    }
}
