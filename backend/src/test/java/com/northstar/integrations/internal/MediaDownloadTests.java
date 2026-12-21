package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.ai.AiService;
import com.northstar.contacts.InboundMessageType;
import com.northstar.contacts.MessageMedia;
import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.FakeMediaUnderstanding;
import com.northstar.fakes.WhatsAppPayloads;
import com.northstar.jobs.SystemScope;
import com.northstar.storage.MediaPathRefusedException;
import com.northstar.storage.MediaStore;
import com.northstar.storage.internal.FakeObjectStore;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Downloading a client's voice note or image (step 4.5a, W4; integration-specs.md section 2, How step 4.5a downloads and
 * stores media) against real Postgres with RLS, the worker's real credential store, the real tenant-checked media store
 * over the in-memory bucket, and a fake Meta media reader built on the 1.11 kit. Messages arrive through the real intake
 * and inbound job; downloads run through {@link ExecuteActionHandler}, as the worker runs them.
 *
 * <p>Covers what is queued and stored, the type, size, checksum and content checks, a slice that is gone, retries, auth
 * pauses, store failures, P1 (a re-run, a replay, an attempt that stopped after its upload), P9, P10, and logs.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
@ExtendWith(OutputCaptureExtension.class)
class MediaDownloadTests {

    /** A workflow whose AI asks for the service. */
    private static final String QUALIFIES = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying", "step": "qualify",
                "params": {"required_fields": ["service"]},
                "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]},
               {"key": "scored", "name": "Scored"},
               {"key": "needs_human"}
             ]}""";

    private final WhatsAppWebhookIntake intake;
    private final ProcessWhatsAppWebhookHandler inbound;
    private final ExecuteActionHandler executeAction;
    private final ProcessEngineEventHandler engine;
    private final FakeAiService ai;
    private final FakeMediaUnderstanding understanding;
    private final FakeWhatsAppMediaReader meta;
    private final FakeObjectStore bucket;
    private final CredentialStore credentials;
    private final MessageMedia messageMedia;
    private final WhatsAppMediaDownloads downloads;
    private final WhatsAppMediaSlices slices;
    private final MediaStore store;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    MediaDownloadTests(
            @Autowired WhatsAppWebhookIntake intake,
            @Autowired ProcessWhatsAppWebhookHandler inbound,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FakeAiService ai,
            @Autowired FakeMediaUnderstanding understanding,
            @Autowired FakeWhatsAppMediaReader meta,
            @Autowired FakeObjectStore bucket,
            @Autowired CredentialStore credentials,
            @Autowired MessageMedia messageMedia,
            @Autowired WhatsAppMediaDownloads downloads,
            @Autowired WhatsAppMediaSlices slices,
            @Autowired MediaStore store,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.intake = intake;
        this.inbound = inbound;
        this.executeAction = executeAction;
        this.engine = engine;
        this.ai = ai;
        this.understanding = understanding;
        this.meta = meta;
        this.bucket = bucket;
        this.credentials = credentials;
        this.messageMedia = messageMedia;
        this.downloads = downloads;
        this.slices = slices;
        this.store = store;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // What is queued and stored.

    @Test
    void W4_aVoiceNoteIsDownloadedWithTheBusinessTokenAndStoredInTheTenantsFolder() {
        Business business = business();
        String mediaId = mediaId();
        meta.media(
                mediaId,
                new FakeWhatsAppMediaReader.Media(
                        "audio/ogg; codecs=opus",
                        hex(FakeWhatsAppMediaReader.OGG),
                        (long) FakeWhatsAppMediaReader.OGG.length,
                        FakeWhatsAppMediaReader.OGG));

        Received received = receive(business, "audio", voiceNote(mediaId));

        assertThat(action(received.action())).isEqualTo("pending|0|||");
        assertThat(actionShape(received.action()))
                .as("type|recipient|mode|payload")
                .isEqualTo("whatsapp.media_download||automatic|{\"messageId\": \"" + received.message() + "\"}");

        run(business, received.action());

        String path = business.tenant() + "/media/" + received.message() + ".ogg";
        assertThat(action(received.action())).isEqualTo("succeeded|1|||");
        assertThat(result(received.action()))
                .as("as jsonb orders its keys")
                .isEqualTo("{\"kind\": \"audio\", \"bytes\": " + FakeWhatsAppMediaReader.OGG.length
                        + ", \"outcome\": \"stored\"}");
        assertThat(media(received.message())).isEqualTo(path + "|audio/ogg|" + FakeWhatsAppMediaReader.OGG.length);
        assertThat(bucket.object(path)).hasValueSatisfying(object -> {
            assertThat(object.bytes()).isEqualTo(FakeWhatsAppMediaReader.OGG);
            assertThat(object.contentType()).isEqualTo("audio/ogg");
        });
        assertThat(bucket.calls(path)).containsExactly(new FakeObjectStore.Call("put", path, business.tenant()));
        assertThat(meta.reads(mediaId))
                .extracting(
                        read -> read.kind() + "|" + read.phoneNumberId() + "|" + read.tenantId() + "|" + read.token())
                .containsExactly(
                        "details|" + business.number() + "|" + business.tenant() + "|" + business.token(),
                        "download|null|" + business.tenant() + "|" + business.token());
        assertThat(integration(business.tenant())).isEqualTo("connected||true");
        assertThat(mediaEnded(received))
                .as("the engine hears of it (step 4.5b)")
                .containsExactly("audio|stored|true");
    }

    /** Step 4.5b, W4: the whole way, from the webhook to the AI's answer, on the voice note's transcript. */
    @Test
    void W4_aVoiceNoteIsDownloadedReadAndAnsweredByTheAi() {
        Business business = business(true, QUALIFIES);
        String mediaId = mediaId();
        meta.media(mediaId, new FakeWhatsAppMediaReader.Media("audio/ogg", null, null, FakeWhatsAppMediaReader.OGG));
        Received received = receive(business, "audio", voiceNote(mediaId));
        settle(business);
        assertThat(turns(business)).as("no turn while it downloads").isEmpty();

        run(business, received.action());
        settle(business);
        UUID turn = turns(business).getFirst();
        UUID lead = admin.sql("select id from northstar.leads where tenant_id = :t")
                .param("t", business.tenant())
                .query(UUID.class)
                .single();
        understanding.script(received.message(), "I need a wedding shoot");
        ai.script(
                lead,
                new AiService.Turn(
                        "Lovely! Which date?",
                        List.of(new AiService.ExtractedField(
                                "service",
                                JsonMapper.shared().getNodeFactory().stringNode("Wedding shoot"),
                                new BigDecimal("0.95"),
                                received.message())),
                        List.of(),
                        null));
        makeDue(turn);
        run(business, turn);
        settle(business);

        assertThat(action(turn)).isEqualTo("succeeded|1|||");
        assertThat(understanding.callsFor(received.message()))
                .singleElement()
                .satisfies(call -> assertThat(call.bytes()).isEqualTo(FakeWhatsAppMediaReader.OGG));
        assertThat(ai.callsFor(lead))
                .singleElement()
                .satisfies(call -> assertThat(call.request().data().messages())
                        .extracting(message -> message.kind() + "|" + message.text())
                        .containsExactly("VOICE_NOTE|I need a wedding shoot"));
        assertThat(admin.sql("select stage || '|' || service from northstar.leads where id = :id")
                        .param("id", lead)
                        .query(String.class)
                        .single())
                .isEqualTo("scored|Wedding shoot");
    }

    @Test
    void W4_anImageIsStoredAsAJpegCheckedAgainstTheWebhooksChecksumWhenMetaGivesNone() {
        Business business = business();
        String mediaId = mediaId();
        meta.media(
                mediaId,
                new FakeWhatsAppMediaReader.Media(
                        "image/jpeg", null, (long) FakeWhatsAppMediaReader.JPEG.length, FakeWhatsAppMediaReader.JPEG));

        Received received = receive(
                business,
                "image",
                "{\"id\":\"" + mediaId + "\",\"mime_type\":\"image/jpeg\",\"caption\":\"The venue\",\"sha256\":\""
                        + base64(FakeWhatsAppMediaReader.JPEG) + "\"}");
        run(business, received.action());

        String path = business.tenant() + "/media/" + received.message() + ".jpg";
        assertThat(action(received.action())).isEqualTo("succeeded|1|||");
        assertThat(media(received.message())).isEqualTo(path + "|image/jpeg|" + FakeWhatsAppMediaReader.JPEG.length);
        assertThat(body(received.message())).as("the caption stays the body").isEqualTo("The venue");
        assertThat(bucket.object(path)).isPresent();
        assertThat(mediaEnded(received)).containsExactly("image|stored|true");
    }

    @Test
    void W4_textsLocationsDocumentsAndButtonRepliesQueueNoDownload() {
        Business business = business();
        String[][] messages = {
            {"text", "{\"body\":\"Hello\"}"},
            {"location", "{\"latitude\":19.07,\"longitude\":72.87,\"name\":\"Studio\"}"},
            {"document", "{\"id\":\"" + mediaId() + "\",\"mime_type\":\"application/pdf\"}"},
            {"interactive", "{\"type\":\"button_reply\",\"button_reply\":{\"id\":\"quote:1\",\"title\":\"Accept\"}}"}
        };
        for (String[] message : messages) {
            WhatsAppPayloads.Inbound delivery =
                    WhatsAppPayloads.inbound(business.number()).typed(message[0], message[1]);
            runInbound(business, delivery);
            UUID messageId = messageId(business, delivery.wamid());
            assertThat(downloadActions(business, messageId)).as(message[0]).isZero();
        }
        assertThat(admin.sql("select count(*) from northstar.actions where tenant_id = :t and type = :type")
                        .param("t", business.tenant())
                        .param("type", WhatsAppMediaDownloadHandler.TYPE)
                        .query(Long.class)
                        .single())
                .isZero();
    }

    // The checks before and after the download.

    @Test
    void aTypeTheKindDoesNotAllowFailsPermanentlyBeforeAnythingIsDownloaded() {
        Business business = business();
        String mediaId = mediaId();
        meta.media(mediaId, new FakeWhatsAppMediaReader.Media("image/webp", null, 100L, new byte[] {1}));
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("failed|1|permanent|media_type_not_allowed|");
        assertThat(meta.reads(mediaId))
                .extracting(FakeWhatsAppMediaReader.Read::kind)
                .containsExactly("details");
        assertNothingStored(business, received);
        assertThat(integration(business.tenant()))
                .as("a refused file says nothing about the connection")
                .isEqualTo("connected||false");
    }

    @Test
    void aFileMetaSaysIsOverTheCapFailsPermanentlyBeforeAnythingIsDownloaded() {
        Business business = business();
        String mediaId = mediaId();
        meta.media(
                mediaId,
                new FakeWhatsAppMediaReader.Media(
                        "image/jpeg", null, (long) WhatsAppMediaRules.IMAGE_CAP + 1, FakeWhatsAppMediaReader.JPEG));
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("failed|1|permanent|media_too_large|");
        assertThat(meta.reads(mediaId))
                .extracting(FakeWhatsAppMediaReader.Read::kind)
                .containsExactly("details");
        assertNothingStored(business, received);
    }

    @Test
    void aFileOverTheCapIsRefusedEvenIfTheReaderReturnsIt() {
        Business business = business();
        String mediaId = mediaId();
        byte[] large = new byte[WhatsAppMediaRules.IMAGE_CAP + 1];
        System.arraycopy(FakeWhatsAppMediaReader.JPEG, 0, large, 0, FakeWhatsAppMediaReader.JPEG.length);
        meta.media(mediaId, new FakeWhatsAppMediaReader.Media("image/jpeg", null, null, large));
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("failed|1|permanent|media_too_large|");
        assertNothingStored(business, received);
    }

    @Test
    void aChecksumMismatchIsRetriedAndTheNextGoodCopyIsStored() {
        Business business = business();
        String mediaId = mediaId();
        meta.media(
                mediaId,
                new FakeWhatsAppMediaReader.Media(
                        "image/jpeg", hex(FakeWhatsAppMediaReader.OGG), null, FakeWhatsAppMediaReader.JPEG));
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());
        assertThat(action(received.action())).isEqualTo("pending|1|retryable|media_checksum_mismatch|");
        assertThat(secondsUntilNextAttempt(received.action())).isBetween(5L, 10L);
        assertNothingStored(business, received);

        meta.media(
                mediaId,
                new FakeWhatsAppMediaReader.Media(
                        "image/jpeg", hex(FakeWhatsAppMediaReader.JPEG), null, FakeWhatsAppMediaReader.JPEG));
        makeDue(received.action());
        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("succeeded|2|||");
        assertThat(media(received.message())).startsWith(business.tenant() + "/media/");
    }

    @Test
    void bytesThatAreNotTheirTypeFailPermanently() {
        Business business = business();
        String mediaId = mediaId();
        meta.media(mediaId, new FakeWhatsAppMediaReader.Media("image/jpeg", null, null, FakeWhatsAppMediaReader.OGG));
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("failed|1|permanent|media_content_mismatch|");
        assertNothingStored(business, received);
    }

    @Test
    void aMediaIdThatIsNotMetasFailsPermanentlyWithoutCallingMeta() {
        Business business = business();
        Received received = receive(business, "image", "{\"id\":\"media-123\",\"mime_type\":\"image/jpeg\"}");

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("failed|1|permanent|payload_invalid|");
        assertThat(meta.reads("media-123")).isEmpty();
    }

    @Test
    void aFileMetaNoLongerKeepsOrASliceRetentionEmptiedHasExpired() {
        Business business = business();
        String gone = mediaId();
        meta.provider().script(FakeWhatsAppMediaReader.detailsKey(gone), FakeCall.rejected("media_expired"));
        Received atMeta = receive(business, "image", image(gone));

        run(business, atMeta.action());
        assertThat(action(atMeta.action())).isEqualTo("failed|1|permanent|media_expired|");

        String emptied = mediaId();
        Received sliceGone = receive(business, "audio", voiceNote(emptied));
        admin.sql("update northstar.webhook_events set payload = '{}'::jsonb where id = :id")
                .param("id", sliceGone.webhookRow())
                .update();

        run(business, sliceGone.action());
        assertThat(action(sliceGone.action())).isEqualTo("failed|1|permanent|media_expired|");
        assertThat(meta.reads(emptied)).isEmpty();
    }

    // Retries and pauses.

    @Test
    void retryableFailuresAreRetriedAfterTenAndSixtySecondsAndThenFailVisibly() {
        Business business = business();
        String mediaId = mediaId();
        meta.provider()
                .script(
                        FakeWhatsAppMediaReader.detailsKey(mediaId),
                        FakeCall.serverError(503),
                        FakeCall.clientTimeout(),
                        FakeCall.serverError(502));
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());
        assertThat(action(received.action())).isEqualTo("pending|1|retryable|http_503|");
        assertThat(secondsUntilNextAttempt(received.action())).isBetween(5L, 10L);

        makeDue(received.action());
        run(business, received.action());
        assertThat(action(received.action())).isEqualTo("pending|2|retryable|timeout|");
        assertThat(secondsUntilNextAttempt(received.action())).isBetween(55L, 60L);
        assertThat(mediaEnded(received)).as("not while it may still come").isEmpty();

        makeDue(received.action());
        run(business, received.action());
        assertThat(action(received.action())).isEqualTo("failed|3|retryable|http_502|");
        assertThat(integration(business.tenant()))
                .as("the last error is recorded; the connection stays up")
                .isEqualTo("connected|http_502|false");
        assertNothingStored(business, received);
        assertThat(mediaEnded(received)).as("only once it failed for good").containsExactly("image|failed|true");
    }

    @Test
    void anAuthFailurePausesTheDownloadAndSetsTheIntegrationToError() {
        Business business = business();
        String mediaId = mediaId();
        meta.provider().script(FakeWhatsAppMediaReader.downloadKey(mediaId), FakeCall.authExpired());
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("paused|0|auth|token_expired|");
        assertThat(integration(business.tenant())).isEqualTo("error|token_expired|false");
        assertNothingStored(business, received);
        assertThat(mediaEnded(received)).as("a paused download has not ended").isEmpty();
    }

    @Test
    void aBusinessWithoutWhatsAppConnectedPausesWithoutCallingMeta() {
        Business business = business(false);
        String mediaId = mediaId();
        Received received = receive(business, "image", image(mediaId));

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("paused|0|auth|integration_not_connected|");
        assertThat(meta.reads(mediaId)).isEmpty();
    }

    @Test
    void storeFailuresAreRetriedOrFailAsTheStoreClassesThem() {
        Business business = business();
        Received retried = receive(business, "image", image(mediaId()));
        String path = business.tenant() + "/media/" + retried.message() + ".jpg";
        bucket.fail(path, new MediaStore.Failed(true, "media_store_http_503"));

        run(business, retried.action());
        assertThat(action(retried.action())).isEqualTo("pending|1|retryable|media_store_http_503|");
        assertThat(media(retried.message())).isEqualTo("||");

        makeDue(retried.action());
        run(business, retried.action());
        assertThat(action(retried.action())).isEqualTo("succeeded|2|||");
        assertThat(media(retried.message())).startsWith(path + "|image/jpeg|");

        Received rejected = receive(business, "image", image(mediaId()));
        bucket.fail(
                business.tenant() + "/media/" + rejected.message() + ".jpg",
                new MediaStore.Failed(false, "media_store_rejected"));
        run(business, rejected.action());
        assertThat(action(rejected.action())).isEqualTo("failed|1|permanent|media_store_rejected|");
        assertThat(media(rejected.message())).isEqualTo("||");
    }

    // P1.

    @Test
    void P1_aReplayQueuesNothingNewAndASucceededDownloadIsNeverRunAgain() {
        Business business = business();
        String mediaId = mediaId();
        WhatsAppPayloads.Inbound delivery =
                WhatsAppPayloads.inbound(business.number()).typed("image", image(mediaId));
        runInbound(business, delivery);
        runInbound(business, delivery); // the same webhook again
        UUID message = messageId(business, delivery.wamid());
        assertThat(downloadActions(business, message)).isOne();
        UUID action = downloadAction(business, message);

        run(business, action);
        run(business, action);

        assertThat(action(action)).isEqualTo("succeeded|1|||");
        assertThat(meta.reads(mediaId)).hasSize(2); // one details read and one download
        assertThat(mediaEnded(new Received(null, message, action, delivery.wamid())))
                .hasSize(1);
        assertThat(bucket.calls(business.tenant() + "/media/" + message + ".jpg"))
                .hasSize(1);
    }

    @Test
    void P1_anAttemptThatStoppedAfterItsUploadStoresTheSameObjectAgainAndRecordsItOnce() {
        Business business = business();
        Received received = receive(business, "image", image(mediaId()));
        String path = business.tenant() + "/media/" + received.message() + ".jpg";
        bucket.preload(path, FakeWhatsAppMediaReader.JPEG, "image/jpeg");

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("succeeded|1|||");
        assertThat(bucket.calls(path)).extracting(FakeObjectStore.Call::method).containsExactly("put");
        assertThat(bucket.object(path))
                .hasValueSatisfying(object -> assertThat(object.bytes()).isEqualTo(FakeWhatsAppMediaReader.JPEG));
        assertThat(media(received.message())).startsWith(path + "|image/jpeg|");
    }

    @Test
    void P1_anAttemptThatStoppedAfterRecordingTheFileSucceedsWithoutCallingMeta() {
        Business business = business();
        String mediaId = mediaId();
        Received received = receive(business, "image", image(mediaId));
        String path = business.tenant() + "/media/" + received.message() + ".jpg";
        admin.sql("""
                        update northstar.messages set media_path = :p, media_mime_type = 'image/jpeg', media_bytes = 11
                        where id = :id""").param("p", path).param("id", received.message()).update();

        run(business, received.action());

        assertThat(action(received.action())).isEqualTo("succeeded|1|||");
        assertThat(result(received.action())).isEqualTo("{\"kind\": \"image\", \"outcome\": \"already_stored\"}");
        assertThat(meta.reads(mediaId)).isEmpty();
        assertThat(bucket.calls(path)).isEmpty();
        assertThat(mediaEnded(received)).containsExactly("image|stored|true");
    }

    @Test
    void P1_aFileIsRecordedOnceAndNeverReplaced() {
        Business business = business();
        Received received = receive(business, "image", image(mediaId()));
        String path = business.tenant() + "/media/" + received.message() + ".jpg";

        MessageMedia.Recorded first = SystemScope.call(
                business.tenant(),
                () -> inTransaction(() -> messageMedia.record(received.message(), path, "image/jpeg", 11)));
        MessageMedia.Recorded second = SystemScope.call(
                business.tenant(),
                () -> inTransaction(() -> messageMedia.record(received.message(), path + "x", "image/png", 12)));

        assertThat(first).isEqualTo(MessageMedia.Recorded.RECORDED);
        assertThat(second).isEqualTo(MessageMedia.Recorded.ALREADY_RECORDED);
        assertThat(media(received.message())).isEqualTo(path + "|image/jpeg|11");
    }

    // P9 and P10.

    @Test
    void P9_eachTenantsDownloadReadsItsOwnMessageWithItsOwnTokenIntoItsOwnFolder() {
        Business a = business();
        Business b = business();
        String mediaA = mediaId();
        Received inA = receive(a, "image", image(mediaA));

        // A job naming A's download in B's tenant finds nothing there and calls nothing.
        executeAction.run(new ExecuteAction(b.tenant(), inA.action()));
        assertThat(action(inA.action())).isEqualTo("pending|0|||");
        assertThat(meta.reads(mediaA)).isEmpty();

        // A download queued in B for A's message finds no such message in B.
        SystemScope.call(
                b.tenant(), () -> inTransaction(() -> downloads.queue(inA.message(), InboundMessageType.IMAGE)));
        UUID crossAction = downloadAction(b, inA.message());
        run(b, crossAction);
        assertThat(action(crossAction)).isEqualTo("failed|1|permanent|media_not_downloadable|");
        assertThat(meta.reads(mediaA)).isEmpty();

        run(a, inA.action());
        assertThat(meta.reads(mediaA)).allSatisfy(read -> {
            assertThat(read.tenantId()).isEqualTo(a.tenant());
            assertThat(read.token()).isEqualTo(a.token());
        });
        assertThat(media(inA.message())).startsWith(a.tenant() + "/media/");
        assertThat(bucket.calls())
                .filteredOn(call -> call.key().contains(inA.message().toString()))
                .allSatisfy(call -> {
                    assertThat(call.tenantId()).isEqualTo(a.tenant());
                    assertThat(call.key()).startsWith(a.tenant() + "/");
                });

        // B's own store refuses A's file, even by its exact path.
        String pathA = a.tenant() + "/media/" + inA.message() + ".jpg";
        assertThatThrownBy(() -> SystemScope.call(b.tenant(), () -> store.read(pathA)))
                .isInstanceOf(MediaPathRefusedException.class);
    }

    @Test
    void P10_mediaIsReadQueuedAndRecordedOnlyByTheSystemActorInsideItsScope() {
        Business business = business();
        Received received = receive(business, "image", image(mediaId()));
        TenantContext member = new TenantContext(business.tenant(), data.user(), Role.ADMIN);

        assertThatThrownBy(() -> inTransaction(() -> messageMedia.inbound(received.message())))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() ->
                        TenantScope.call(member, () -> inTransaction(() -> messageMedia.inbound(received.message()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Only the system actor stores a message's file");
        assertThatThrownBy(() -> TenantScope.call(
                        member,
                        () -> inTransaction(() -> downloads.queue(received.message(), InboundMessageType.IMAGE))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Media downloads are queued by the system actor");
        assertThatThrownBy(() -> SystemScope.call(business.tenant(), () -> messageMedia.inbound(received.message())))
                .as("joins the caller's transaction, never opens its own")
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() ->
                        SystemScope.call(business.tenant(), () -> slices.find("wamid.x", InboundMessageType.IMAGE)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // Logs.

    @Test
    void logsCarryIdsAndCodesButNeverTheTokenMediaIdUrlPathOrWamid(CapturedOutput output) {
        Business business = business();
        String stored = mediaId();
        Received ok = receive(business, "image", image(stored));
        String refused = mediaId();
        meta.media(refused, new FakeWhatsAppMediaReader.Media("image/webp", null, null, new byte[] {1}));
        Received failed = receive(business, "image", image(refused));
        int from = output.getAll().length();

        run(business, ok.action());
        run(business, failed.action());

        String logs = output.getAll().substring(from);
        assertThat(logs)
                .contains("whatsapp.media.stored action_id=" + ok.action() + " message_id=" + ok.message()
                        + " kind=image bytes=" + FakeWhatsAppMediaReader.JPEG.length + " attempt=1 recorded=recorded")
                .contains("whatsapp.media.failed action_id=" + failed.action() + " message_id=" + failed.message()
                        + " kind=image attempt=1 class=permanent code=media_type_not_allowed")
                .doesNotContain(
                        business.token(),
                        stored,
                        refused,
                        FakeWhatsAppMediaReader.URL_PREFIX,
                        business.tenant() + "/media/",
                        ok.wamid(),
                        failed.wamid(),
                        "image/webp");
    }

    // Helpers.

    /** A business with a Meta-shaped number (digits) and a published workflow, connected with a stored token or not. */
    private record Business(UUID tenant, String number, String token) {}

    private Business business() {
        return business(true);
    }

    private Business business(boolean connected) {
        return business(connected, null);
    }

    /** With this published workflow, or the plain one for null. */
    private Business business(boolean connected, String config) {
        UUID tenant = data.tenant();
        if (config == null) data.workflowVersion(tenant);
        else data.workflow(tenant, config);
        String number = digits();
        admin.sql("""
                        insert into northstar.whatsapp_accounts (tenant_id, waba_id, phone_number_id)
                        values (:t, :waba, :number)""")
                .param("t", tenant)
                .param("waba", digits())
                .param("number", number)
                .update();
        return new Business(tenant, number, connected ? connect(tenant) : null);
    }

    /** Stores a business token through the worker's store and connects WhatsApp with it; returns the token. */
    private String connect(UUID tenant) {
        String token = "EAAG-test-token-" + UUID.randomUUID();
        UUID credential = UUID.randomUUID();
        SystemScope.call(tenant, () -> {
            try (Secret secret = Secret.ofUtf8(token)) {
                return credentials.insertIfAbsent(credential, "whatsapp", secret, null);
            }
        });
        admin.sql("""
                        insert into northstar.integrations (tenant_id, provider, status, credential_id)
                        values (:t, 'whatsapp', 'connected', :c)""").param("t", tenant).param("c", credential).update();
        return token;
    }

    private static String digits() {
        return Long.toString(100_000_000_000_000L + ThreadLocalRandom.current().nextLong(899_999_999_999_999L));
    }

    private static String mediaId() {
        return digits();
    }

    private static String image(String mediaId) {
        return "{\"id\":\"" + mediaId + "\",\"mime_type\":\"image/jpeg\"}";
    }

    private static String voiceNote(String mediaId) {
        return "{\"id\":\"" + mediaId + "\",\"mime_type\":\"audio/ogg; codecs=opus\",\"voice\":true}";
    }

    /** One received message: its webhook row, its message, its download action and its wamid. */
    private record Received(UUID webhookRow, UUID message, UUID action, String wamid) {}

    /** Receives the message through the real intake and inbound job, and finds its download action. */
    private Received receive(Business business, String type, String contentJson) {
        WhatsAppPayloads.Inbound delivery =
                WhatsAppPayloads.inbound(business.number()).typed(type, contentJson);
        UUID row = runInbound(business, delivery);
        UUID message = messageId(business, delivery.wamid());
        return new Received(row, message, downloadAction(business, message), delivery.wamid());
    }

    private UUID runInbound(Business business, WhatsAppPayloads.Inbound delivery) {
        intake.receive(delivery.json().getBytes(StandardCharsets.UTF_8));
        UUID row = admin.sql(
                        "select id from northstar.webhook_events where provider = 'whatsapp' and provider_event_id = :e")
                .param("e", "message:" + delivery.wamid())
                .query(UUID.class)
                .single();
        inbound.run(new ProcessWhatsAppWebhook(business.tenant(), row));
        return row;
    }

    private UUID messageId(Business business, String wamid) {
        return admin.sql("select id from northstar.messages where tenant_id = :t and provider_message_id = :w")
                .param("t", business.tenant())
                .param("w", wamid)
                .query(UUID.class)
                .single();
    }

    private UUID downloadAction(Business business, UUID message) {
        return admin.sql("select id from northstar.actions where tenant_id = :t and idempotency_key = :k")
                .param("t", business.tenant())
                .param("k", WhatsAppMediaDownloads.KEY_PREFIX + message)
                .query(UUID.class)
                .single();
    }

    private long downloadActions(Business business, UUID message) {
        return admin.sql("select count(*) from northstar.actions where tenant_id = :t and idempotency_key = :k")
                .param("t", business.tenant())
                .param("k", WhatsAppMediaDownloads.KEY_PREFIX + message)
                .query(Long.class)
                .single();
    }

    /** The message's message.media events: type|outcome|on the lead of its message.received. */
    private List<String> mediaEnded(Received received) {
        return admin.sql("""
                        select (m.payload ->> 'message_type') || '|' || (m.payload ->> 'outcome') || '|'
                               || (m.lead_id is not null and m.lead_id = r.lead_id)
                        from northstar.events m
                        left join northstar.events r
                          on r.tenant_id = m.tenant_id and r.dedupe_key = 'message.received:' || :wamid
                        where m.dedupe_key = 'message.media:' || :message""")
                .param("wamid", received.wamid())
                .param("message", received.message().toString())
                .query(String.class)
                .list();
    }

    private List<UUID> turns(Business business) {
        return admin.sql("select id from northstar.actions where tenant_id = :t and type = 'ai.turn'")
                .param("t", business.tenant())
                .query(UUID.class)
                .list();
    }

    /** Processes the business's engine events in order, as the engine's jobs would. */
    private void settle(Business business) {
        for (int round = 0; round < 20; round++) {
            List<UUID> waiting = admin.sql("""
                            select id from northstar.events
                            where tenant_id = :t and lead_id is not null and processed_at is null
                            order by received_at, id""")
                    .param("t", business.tenant())
                    .query(UUID.class)
                    .list();
            if (waiting.isEmpty()) return;
            waiting.forEach(event -> engine.run(new ProcessEngineEvent(business.tenant(), event)));
        }
    }

    private void run(Business business, UUID action) {
        executeAction.run(new ExecuteAction(business.tenant(), action));
    }

    private <T> T inTransaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    private void makeDue(UUID action) {
        admin.sql("update northstar.actions set next_attempt_at = now() - interval '1 second' where id = :id")
                .param("id", action)
                .update();
    }

    /** status|attempts|last_error_class|last_error_code|cancel_reason */
    private String action(UUID id) {
        return admin.sql("""
                        select status || '|' || attempts || '|' || coalesce(last_error_class, '') || '|'
                               || coalesce(last_error_code, '') || '|' || coalesce(cancel_reason, '')
                        from northstar.actions where id = :id""").param("id", id).query(String.class).single();
    }

    /** type|recipient_contact_id|mode|payload */
    private String actionShape(UUID id) {
        return admin.sql("""
                        select type || '|' || coalesce(recipient_contact_id::text, '') || '|' || mode || '|'
                               || payload::text
                        from northstar.actions where id = :id""").param("id", id).query(String.class).single();
    }

    private String result(UUID action) {
        return admin.sql("select result::text from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    private long secondsUntilNextAttempt(UUID action) {
        return admin.sql("""
                        select floor(extract(epoch from (next_attempt_at - now())))::bigint
                        from northstar.actions where id = :id""").param("id", action).query(Long.class).single();
    }

    /** media_path|media_mime_type|media_bytes */
    private String media(UUID message) {
        return admin.sql("""
                        select coalesce(media_path, '') || '|' || coalesce(media_mime_type, '') || '|'
                               || coalesce(media_bytes::text, '')
                        from northstar.messages where id = :id""").param("id", message).query(String.class).single();
    }

    private String body(UUID message) {
        return admin.sql("select body from northstar.messages where id = :id")
                .param("id", message)
                .query(String.class)
                .single();
    }

    /** status|last_error_code|last_success_at set */
    private String integration(UUID tenant) {
        return admin.sql("""
                        select status || '|' || coalesce(last_error_code, '') || '|' || (last_success_at is not null)
                        from northstar.integrations where tenant_id = :t and provider = 'whatsapp'""").param("t", tenant).query(String.class).single();
    }

    private void assertNothingStored(Business business, Received received) {
        assertThat(media(received.message())).isEqualTo("||");
        assertThat(bucket.calls())
                .noneMatch(call -> call.key().contains(received.message().toString()));
        assertThat(bucket.object(business.tenant() + "/media/" + received.message() + ".jpg"))
                .isEmpty();
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(sha256(bytes));
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(sha256(bytes));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
