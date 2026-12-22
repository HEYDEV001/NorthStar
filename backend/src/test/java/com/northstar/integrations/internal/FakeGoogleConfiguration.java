package com.northstar.integrations.internal;

import com.northstar.fakes.FakeClock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Test-only (step 6.2a): every test context reaches Google through the fake, never Google. Primary, so it wins over the
 * configured adapter; the real one is reached only against a loopback stand-in (HttpGoogleCalendarsTests).
 */
@Configuration(proxyBeanMethods = false)
class FakeGoogleConfiguration {

    @Bean
    @Primary
    FakeGoogleCalendars fakeGoogleCalendars(FakeClock fakeClock) {
        return new FakeGoogleCalendars(fakeClock);
    }
}
