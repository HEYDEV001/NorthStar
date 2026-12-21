package com.northstar.ai;

import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeClock;
import com.northstar.fakes.FakeMediaUnderstanding;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Test-only (step 4.1a): every test context's {@link AiService} is the fake, never a provider. Primary, so it wins over
 * the app's own bean, which NORTHSTAR_AI_PROVIDER chooses (step 4.4b).
 */
@Configuration(proxyBeanMethods = false)
class FakeAiConfiguration {

    @Bean
    @Primary
    FakeAiService fakeAiService(FakeClock fakeClock) {
        return new FakeAiService(fakeClock);
    }

    /** What reads voice notes and images (step 4.5b), the same way. */
    @Bean
    @Primary
    FakeMediaUnderstanding fakeMediaUnderstanding(FakeClock fakeClock) {
        return new FakeMediaUnderstanding(fakeClock);
    }
}
