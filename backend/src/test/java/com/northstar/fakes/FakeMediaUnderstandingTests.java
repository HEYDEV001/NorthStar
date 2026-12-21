package com.northstar.fakes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.ai.MediaUnderstanding.Audio;
import com.northstar.ai.MediaUnderstanding.Failed;
import com.northstar.ai.MediaUnderstanding.Image;
import com.northstar.ai.MediaUnderstanding.Result;
import com.northstar.ai.MediaUnderstanding.Understood;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.FailureClass;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The fake reader of voice notes and images on its own (step 4.5b): scripted per message, deterministic. No Spring. */
class FakeMediaUnderstandingTests {

    private static final byte[] BYTES = {1, 2, 3};

    private final FakeMediaUnderstanding media =
            new FakeMediaUnderstanding(new FakeClock(Instant.parse("2026-12-21T09:00:00Z")));
    private final UUID tenant = UUID.randomUUID();
    private final UUID message = UUID.randomUUID();

    @Test
    void aScriptedMessageAnswersItsTextEveryTime() {
        UUID image = UUID.randomUUID();
        media.script(message, "I want a shoot in Pune");
        media.script(image, "A red sofa");

        for (int time = 1; time <= 2; time++) {
            assertThat(transcribe(message))
                    .isEqualTo(new Understood("I want a shoot in Pune", FakeMediaUnderstanding.MODEL));
        }
        assertThat(SystemScope.call(
                        tenant,
                        () -> media.describe(
                                new Image(image, FakeMediaUnderstanding.keyFor(image), BYTES, "image/jpeg"))))
                .isEqualTo(new Understood("A red sofa", FakeMediaUnderstanding.MODEL));

        assertThat(media.callsFor(message)).hasSize(2);
        assertThat(media.calls())
                .extracting(call -> call.kind() + "|" + call.mimeType() + "|" + call.tenantId())
                .containsExactly(
                        "transcribe|audio/ogg|" + tenant,
                        "transcribe|audio/ogg|" + tenant,
                        "describe|image/jpeg|" + tenant);
    }

    @Test
    void anUnscriptedMessageIsAnsweredAsTheNoneAdapterDoes() {
        assertThat(transcribe(message)).isInstanceOfSatisfying(Failed.class, failed -> {
            assertThat(failed.failure().failureClass()).isEqualTo(FailureClass.PERMANENT);
            assertThat(failed.failure().code()).isEqualTo("media_understanding_not_configured");
        });
    }

    @Test
    void failuresAreScriptedPerKeyThenTheTextComes() {
        media.script(message, "Hello");
        media.provider().script(FakeMediaUnderstanding.keyFor(message), FakeCall.serverError(503));
        assertThat(transcribe(message))
                .isInstanceOfSatisfying(
                        Failed.class,
                        failed -> assertThat(failed.failure().failureClass()).isEqualTo(FailureClass.RETRYABLE));
        assertThat(transcribe(message)).isInstanceOf(Understood.class);
    }

    @Test
    void P10_itRunsOnlyAsTheSystemActorInATenantScope() {
        Audio audio = new Audio(message, FakeMediaUnderstanding.keyFor(message), BYTES, "audio/ogg");
        assertThatThrownBy(() -> media.transcribe(audio)).isInstanceOf(MissingTenantContextException.class);
        TenantContext member = new TenantContext(tenant, UUID.randomUUID(), Role.ADMIN);
        assertThatThrownBy(() -> TenantScope.call(member, () -> media.transcribe(audio)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(media.calls()).isEmpty();
    }

    @Test
    void noRecordShowsBytesOrText() {
        assertThat(new Audio(message, "k", BYTES, "audio/ogg").toString())
                .isEqualTo("MediaUnderstanding.Audio[messageId=" + message + ", bytes=3]");
        assertThat(new Image(message, "k", BYTES, "image/png").toString())
                .isEqualTo("MediaUnderstanding.Image[messageId=" + message + ", bytes=3]");
        assertThat(new Understood("Secret words", "m").toString()).doesNotContain("Secret");
    }

    private Result transcribe(UUID id) {
        return SystemScope.call(
                tenant, () -> media.transcribe(new Audio(id, FakeMediaUnderstanding.keyFor(id), BYTES, "audio/ogg")));
    }
}
