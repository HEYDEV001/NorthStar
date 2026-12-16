package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.ai.AiService;
import com.northstar.ai.AiService.Business;
import com.northstar.ai.AiService.TurnData;
import com.northstar.ai.AiService.TurnRequest;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * NORTHSTAR_AI_PROVIDER (step 4.4b, integration-specs.md section 6): none is the default and the only value until step
 * 4.1b, and fails every turn for good as ai_not_configured; any other value stops the app at startup, naming the
 * setting and never the value.
 */
class AiConfigurationTests {

    private final ApplicationContextRunner app =
            new ApplicationContextRunner().withUserConfiguration(AiConfiguration.class);

    @Test
    void theDefaultIsNone() throws IOException {
        Properties properties = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/application.properties")) {
            properties.load(in);
        }
        assertThat(properties.getProperty("northstar.ai.provider")).isEqualTo("${NORTHSTAR_AI_PROVIDER:none}");
    }

    @Test
    void withNoneEveryTurnFailsForGoodAsNotConfigured() {
        for (String provider : List.of("none", "")) {
            app.withPropertyValues("northstar.ai.provider=" + provider).run(context -> {
                assertThat(context).hasNotFailed();
                AiService.Result result = context.getBean(AiService.class).turn(request());
                assertThat(result).isInstanceOfSatisfying(AiService.Failed.class, failed -> {
                    ActionOutcome.Failed failure = failed.failure();
                    assertThat(failure.failureClass()).isEqualTo(FailureClass.PERMANENT);
                    assertThat(failure.code()).isEqualTo("ai_not_configured");
                });
            });
        }
    }

    @Test
    void anUnknownProviderStopsStartupWithoutShowingTheValue() {
        for (String provider : List.of("openai", "None", "sk-test-value")) {
            app.withPropertyValues("northstar.ai.provider=" + provider).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessage("NORTHSTAR_AI_PROVIDER must be none");
            });
        }
    }

    private static TurnRequest request() {
        return new TurnRequest(
                "key", UUID.randomUUID(), "qualifying", "qualifying/1", "Instructions", data(), List.of());
    }

    private static TurnData data() {
        return new TurnData(
                LocalDate.of(2027, 1, 10),
                new Business("Test", null, "English", List.of()),
                List.of(),
                Map.of(),
                List.of(),
                List.of(),
                List.of());
    }
}
