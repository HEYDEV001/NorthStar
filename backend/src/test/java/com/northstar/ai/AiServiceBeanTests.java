package com.northstar.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeAiService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * Step 4.1a: main code defines no AiService until a caller exists (step 4.1b or 4.4), and every test context gets the
 * fake, so no test can reach a provider.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AiServiceBeanTests {

    @Autowired
    private ApplicationContext context;

    @Test
    void theOnlyAiServiceIsTheFake() {
        assertThat(context.getBeansOfType(AiService.class).values())
                .singleElement()
                .isInstanceOf(FakeAiService.class);
    }
}
