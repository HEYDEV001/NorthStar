package com.northstar.storage.internal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Test-only (step 4.5a): every test context's bucket is the in-memory fake, never Storage. Primary, so it wins over the
 * adapter NORTHSTAR_MEDIA_STORE chooses; the real {@link TenantMediaStore} still sits in front of it.
 */
@Configuration(proxyBeanMethods = false)
class FakeMediaStoreConfiguration {

    @Bean
    @Primary
    FakeObjectStore fakeObjectStore() {
        return new FakeObjectStore();
    }
}
