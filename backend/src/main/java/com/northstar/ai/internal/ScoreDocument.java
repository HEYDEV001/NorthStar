package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A score's data as the one JSON object the model is sent (step 4.6b, workflow-spec.md section 11, How step 4.6b scores
 * a lead; integration-specs.md section 6): {@code today}, {@code business} with its {@code name} only,
 * {@code known_fields} and {@code conversation}, each written as a turn's ({@link TurnDocument}), always all there and in
 * this order. An adapter sends this text as the one user message and adds nothing, so a client's message is always an
 * escaped string inside {@code conversation} (W7). The text is the client's and the business's: never logged.
 */
final class ScoreDocument {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ScoreDocument() {}

    static String write(AiService.ScoreData data) {
        ObjectNode document = JSON.createObjectNode();
        document.put("today", data.today().toString());
        document.putObject("business").put("name", data.businessName());
        ObjectNode known = document.putObject("known_fields");
        data.leadFields().forEach(known::set);
        TurnDocument.conversation(document.putArray("conversation"), data.messages());
        return JSON.writeValueAsString(document);
    }
}
