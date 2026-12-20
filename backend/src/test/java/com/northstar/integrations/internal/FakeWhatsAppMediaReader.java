package com.northstar.integrations.internal;

import com.northstar.fakes.FakeClock;
import com.northstar.fakes.FakeProvider;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test-only (step 4.5a): Meta's media as the download reads it. Each media ID answers what the test set with
 * {@link #media} (its type, its {@code sha256}, its {@code file_size} and its bytes); one never set answers a small
 * JPEG. The URL it gives is {@code https://lookaside.fbsbx.com/fake/<media ID>}, which {@link #download} looks up.
 *
 * <p>Scripted calls go through {@link #provider()} from the 1.11 kit, keyed by {@link #detailsKey} and
 * {@link #downloadKey}: 5xx, 429s, timeouts, rejections and auth failures. Every read lands in {@link #reads()} with the
 * tenant scope and token it ran with (P9).
 */
final class FakeWhatsAppMediaReader implements WhatsAppMediaReader {

    /** A tiny JPEG's first bytes: enough for the type check. */
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0};

    /** An Ogg page's first bytes. */
    static final byte[] OGG = {'O', 'g', 'g', 'S', 0, 2, 0, 0, 0, 0, 0, 0, 0, 0};

    /** What Meta holds for one media ID. sha256 and fileSize null: absent from Meta's answer. */
    record Media(String mimeType, String sha256, Long fileSize, byte[] bytes) {}

    /** One read: details or download, the media ID, the number asked for (details only), the tenant and token. */
    record Read(String kind, String mediaId, String phoneNumberId, UUID tenantId, String token) {}

    static final String URL_PREFIX = "https://lookaside.fbsbx.com/fake/";

    private final FakeProvider provider;
    private final Map<String, Media> media = new ConcurrentHashMap<>();
    private final List<Read> reads = new CopyOnWriteArrayList<>();

    FakeWhatsAppMediaReader(FakeClock clock) {
        this.provider = new FakeProvider(clock, true);
    }

    static String detailsKey(String mediaId) {
        return "whatsapp-media-details:" + mediaId;
    }

    static String downloadKey(String mediaId) {
        return "whatsapp-media-download:" + mediaId;
    }

    FakeProvider provider() {
        return provider;
    }

    void media(String mediaId, Media answer) {
        media.put(mediaId, answer);
    }

    List<Read> reads() {
        return List.copyOf(reads);
    }

    List<Read> reads(String mediaId) {
        return reads.stream().filter(read -> read.mediaId().equals(mediaId)).toList();
    }

    @Override
    public Details details(String mediaId, String phoneNumberId, Secret businessToken) {
        reads.add(new Read("details", mediaId, phoneNumberId, tenant(), businessToken.utf8()));
        ActionOutcome outcome = provider.call(detailsKey(mediaId), () -> {});
        if (outcome instanceof ActionOutcome.Failed failed) return new Failed(failed);
        Media answer = answer(mediaId);
        return new Described(URL_PREFIX + mediaId, answer.mimeType(), answer.sha256(), answer.fileSize());
    }

    @Override
    public Download download(String url, int cap, Secret businessToken) {
        String mediaId = url.substring(URL_PREFIX.length());
        reads.add(new Read("download", mediaId, null, tenant(), businessToken.utf8()));
        ActionOutcome outcome = provider.call(downloadKey(mediaId), () -> {});
        if (outcome instanceof ActionOutcome.Failed failed) return new Failed(failed);
        return new Downloaded(answer(mediaId).bytes().clone());
    }

    private Media answer(String mediaId) {
        return media.getOrDefault(mediaId, new Media("image/jpeg", null, (long) JPEG.length, JPEG));
    }

    private static UUID tenant() {
        return TenantScope.current().map(TenantContext::tenantId).orElse(null);
    }
}
