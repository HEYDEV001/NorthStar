package com.northstar.fakes;

import com.northstar.ai.MediaUnderstanding;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A deterministic fake of what reads voice notes and images behind {@link MediaUnderstanding} (step 4.5b,
 * integration-specs.md section 6). Tests script each message's text; failures are scripted per idempotency key
 * ({@link #keyFor}) through {@link #provider()} with the fake-provider kit. A file nobody scripted is answered as the
 * app's own {@code none} adapter answers every file: {@value #NOT_CONFIGURED}, for good.
 *
 * <p>Like a real adapter, it runs only in a tenant scope, as the system actor (the worker): anything else throws.
 */
public final class FakeMediaUnderstanding implements MediaUnderstanding {

    /** The model name every text reports. */
    public static final String MODEL = "fake-media-model";

    /** What an unscripted file is answered with, as the none adapter does. */
    public static final String NOT_CONFIGURED = "media_understanding_not_configured";

    /** One call as the fake saw it: whether it transcribed or described, the file, the tenant and the answer. */
    public record Call(String kind, UUID messageId, byte[] bytes, String mimeType, UUID tenantId, Result result) {}

    private final FakeProvider provider;
    private final Map<UUID, String> texts = new ConcurrentHashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    public FakeMediaUnderstanding(FakeClock clock) {
        this.provider = new FakeProvider(clock, false);
    }

    /** Scripts failures per idempotency key, and counts calls. */
    public FakeProvider provider() {
        return provider;
    }

    /** The key a message's file is read with. */
    public static String keyFor(UUID messageId) {
        return "ai.media:" + messageId;
    }

    /** The transcript of this message's voice note, or the description of its image, every time it is read. */
    public void script(UUID messageId, String text) {
        texts.put(Objects.requireNonNull(messageId, "messageId"), Objects.requireNonNull(text, "text"));
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public List<Call> callsFor(UUID messageId) {
        return calls.stream().filter(call -> call.messageId().equals(messageId)).toList();
    }

    @Override
    public Result transcribe(Audio audio) {
        return read("transcribe", audio.messageId(), audio.idempotencyKey(), audio.bytes(), audio.mimeType());
    }

    @Override
    public Result describe(Image image) {
        return read("describe", image.messageId(), image.idempotencyKey(), image.bytes(), image.mimeType());
    }

    private Result read(String kind, UUID messageId, String key, byte[] bytes, String mimeType) {
        TenantContext context = TenantScope.current()
                .orElseThrow(() -> new MissingTenantContextException("Media is read in the lead's tenant scope"));
        if (!context.isSystem()) throw new IllegalStateException("Media is read as the system actor, in the worker");
        AtomicReference<String> given = new AtomicReference<>();
        ActionOutcome outcome = provider.call(key, () -> given.set(texts.get(messageId)));
        Result result;
        if (outcome instanceof ActionOutcome.Failed failure) {
            result = new Failed(failure);
        } else if (given.get() == null) {
            result = new Failed((ActionOutcome.Failed) ActionOutcome.permanent(NOT_CONFIGURED));
        } else {
            result = new Understood(given.get(), MODEL);
        }
        calls.add(new Call(kind, messageId, bytes.clone(), mimeType, context.tenantId(), result));
        return result;
    }
}
