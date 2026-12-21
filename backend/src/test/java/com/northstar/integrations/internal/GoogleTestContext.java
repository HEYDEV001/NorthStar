package com.northstar.integrations.internal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Test-only (step 6.2a): the context the Google connect tests share, so Spring builds it once. Google is configured
 * (a test client ID and redirect URL; the client secret is the worker's, and these contexts run with the worker off),
 * and the worker's credential store is built as the worker builds it, so the connect action runs exactly as there,
 * through ExecuteActionHandler. Use all three properties and import this with TestcontainersConfiguration.
 */
@TestConfiguration(proxyBeanMethods = false)
class GoogleTestContext {

    static final String PROVIDER = "northstar.google.provider=google";
    static final String CLIENT_ID = "northstar.google.client-id=1234567890-northstar-test.apps.googleusercontent.com";
    static final String REDIRECT_URI = "https://app.northstar.test/settings/calendar/google";
    static final String REDIRECT = "northstar.google.redirect-uri=" + REDIRECT_URI;

    @Bean
    CredentialStore credentialStore(
            @Value("${northstar.credentials.keys}") String keys,
            @Value("${northstar.credentials.active-key}") String activeKey,
            @Value("${northstar.credentials.database.url}") String url,
            @Value("${northstar.credentials.database.username}") String username,
            @Value("${northstar.credentials.database.password}") String password) {
        return new CredentialsConfiguration().credentialStore(keys, activeKey, url, username, password, 2);
    }
}
