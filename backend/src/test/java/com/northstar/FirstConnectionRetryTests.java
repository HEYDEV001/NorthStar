package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * The test database bootstrap's first connection is retried a few times, with a log line per retry
 * ({@link TestcontainersConfiguration#firstConnection}), so one failed handshake against a fresh container no longer
 * fails the run. Needs no Docker.
 */
class FirstConnectionRetryTests {

    private static final String SSL_FAILURE = "08006";

    private final Logger logger = (Logger) LoggerFactory.getLogger(TestcontainersConfiguration.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void aFirstConnectionThatWorksIsNotRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        String connection = TestcontainersConfiguration.firstConnection(
                () -> "connection " + calls.incrementAndGet(), 5, Duration.ZERO);

        assertThat(connection).isEqualTo("connection 1");
        assertThat(retryLines()).isEmpty();
    }

    @Test
    void failedFirstConnectionsAreRetriedAndEachRetryIsLogged() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        String connection = TestcontainersConfiguration.firstConnection(
                () -> {
                    int call = calls.incrementAndGet();
                    if (call < 3) {
                        throw new SQLException("SSL error: secret-looking detail", SSL_FAILURE);
                    }
                    return "connection " + call;
                },
                5,
                Duration.ZERO);

        assertThat(connection).isEqualTo("connection 3");
        assertThat(retryLines())
                .containsExactly(
                        "First connection to the test database failed (attempt 1 of 5, SQLException, SQLSTATE 08006);"
                                + " retrying in 0 ms",
                        "First connection to the test database failed (attempt 2 of 5, SQLException, SQLSTATE 08006);"
                                + " retrying in 0 ms");
        assertThat(appender.list)
                .allSatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
        assertThat(retryLines()).noneMatch(line -> line.contains("secret-looking detail"));
    }

    @Test
    void theLastFailureIsThrownWithTheEarlierOnesSuppressed() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> TestcontainersConfiguration.firstConnection(
                        () -> {
                            throw new SQLException("failure " + calls.incrementAndGet(), SSL_FAILURE);
                        },
                        3,
                        Duration.ZERO))
                .isInstanceOf(SQLException.class)
                .hasMessage("failure 3")
                .satisfies(thrown -> assertThat(thrown.getSuppressed())
                        .extracting(Throwable::getMessage)
                        .containsExactly("failure 1", "failure 2"));
        assertThat(calls).hasValue(3);
        assertThat(retryLines()).hasSize(2);
    }

    @Test
    void theRetriesWaitBetweenTries() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        long started = System.nanoTime();

        TestcontainersConfiguration.firstConnection(
                () -> {
                    if (calls.incrementAndGet() < 3) {
                        throw new SQLException("refused", SSL_FAILURE);
                    }
                    return "connection";
                },
                3,
                Duration.ofMillis(50));

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(100));
    }

    @Test
    void theRetriesStayWellInsideTheTestTimeout() {
        Duration worstCase = TestcontainersConfiguration.FIRST_CONNECTION_WAIT.multipliedBy(
                TestcontainersConfiguration.FIRST_CONNECTION_ATTEMPTS - 1);

        assertThat(TestcontainersConfiguration.FIRST_CONNECTION_ATTEMPTS).isBetween(2, 10);
        assertThat(worstCase).isLessThanOrEqualTo(Duration.ofSeconds(30));
    }

    private List<String> retryLines() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
