package com.northstar.ai;

import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeClock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Test-only (step 4.1a): every test context's {@link AiService} is the fake, never a provider. Main code has no
 * AiService bean until a caller exists (step 4.1b or 4.4); primary so the fake still wins once it has one.
 */
@Configuration(proxyBeanMethods = false)
class FakeAiConfiguration {

    @Bean
    @Primary
    FakeAiService fakeAiService(FakeClock fakeClock) {
        return new FakeAiService(fakeClock);
    }
}
