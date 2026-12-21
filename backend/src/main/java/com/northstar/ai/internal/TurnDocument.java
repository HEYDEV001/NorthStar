package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A turn's data as the one JSON object the model is sent (step 4.3b, workflow-spec.md section 11, How step 4.3b builds
 * the prompt; integration-specs.md section 6). The only place that writes it: an adapter sends this text as the one user
 * message and adds nothing, so a client's message is always an escaped string inside {@code conversation}, never a chat
 * message of its own, and no text can end its own value or start another (W7). A transcript, a description or a pin's
 * place is a client's message like any other.
 *
 * <p>The members are always all there and in this order, but {@code tone}, left out when the business has none. The text
 * is the client's and the business's: never logged.
 */
final class TurnDocument {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private TurnDocument() {}

    static String write(AiService.TurnData data) {
        ObjectNode document = JSON.createObjectNode();
        document.put("today", data.today().toString());

        ObjectNode business = document.putObject("business");
        business.put("name", data.business().name());
        if (data.business().tone() != null) business.put("tone", data.business().tone());
        business.put("language", data.business().language());
        business.put("reply_in_client_language", data.business().replyInClientLanguage());
        ArrayNode questions = business.putArray("questions");
        data.business().questions().forEach(questions::add);

        ArrayNode faq = document.putArray("faq");
        for (AiService.FaqEntry entry : data.faq()) {
            faq.addObject().put("question", entry.question()).put("answer", entry.answer());
        }

        ObjectNode known = document.putObject("known_fields");
        data.leadFields().forEach(known::set);
        ArrayNode required = document.putArray("required_fields");
        data.requiredFields().forEach(required::add);
        ArrayNode allowed = document.putArray("allowed_fields");
        for (AiService.AllowedField field : data.allowedFields()) {
            allowed.addObject().put("name", field.name()).set("format", field.format());
        }

        conversation(document.putArray("conversation"), data.messages());
        return JSON.writeValueAsString(document);
    }

    /** The messages as a turn's and a score's {@code conversation}: each its ID, who wrote it, when, its kind and its text. */
    static void conversation(ArrayNode conversation, List<AiService.ConversationMessage> messages) {
        for (AiService.ConversationMessage message : messages) {
            conversation
                    .addObject()
                    .put("id", message.messageId().toString())
                    .put(
                            "from",
                            switch (message.author()) {
                                case CLIENT -> "client";
                                case BUSINESS -> "business";
                            })
                    .put(
                            "at",
                            DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                                    message.at().truncatedTo(ChronoUnit.SECONDS)))
                    .put("kind", message.kind().code())
                    .put("text", message.text());
        }
    }
}
