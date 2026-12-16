package com.northstar.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeAiService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * Every test context gets the fake AiService (step 4.1a), so no test can reach a provider: it wins over the app's own
 * bean, which NORTHSTAR_AI_PROVIDER chooses (step 4.4b) and whose default calls nothing.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AiServiceBeanTests {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private AiService injected;

    @Test
    void theAiServiceATestGetsIsTheFake() {
        assertThat(injected).isInstanceOf(FakeAiService.class);
        assertThat(context.getBean(AiService.class)).isSameAs(injected);
        assertThat(context.getBeansOfType(AiService.class).keySet())
                .as("the fake and the app's own, nothing else")
                .containsExactlyInAnyOrderElementsOf(List.of("fakeAiService", "aiService"));
    }
}
