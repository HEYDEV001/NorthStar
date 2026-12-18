package com.northstar.ai.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * The instructions the AI is given (step 4.3b, workflow-spec.md section 11, How step 4.3b builds the prompt): reviewed
 * files on the classpath, {@code ai-prompts/<prompt>/<n>.md}, the highest number being current. They are sent exactly as
 * written: no placeholders, and nothing is added in code. The prompt version is {@code <prompt>/<n>}.
 *
 * <p>A merged revision is never edited, as answers already recorded name it ({@code ai_tool_calls.prompt_version}): a
 * change is a new file and a higher number in {@link #REVISIONS}, and {@code PromptFilesTests} pins each file's
 * SHA-256. Every revision is read when the application starts (classpath files only), so it does not start without one.
 */
@Component
class PromptFiles {

    /** The prompt a lead's score is given (step 4.6b): one for every stage, as only the score step scores. */
    static final String SCORING = "scoring";

    /** The current revision of each prompt; every revision from 1 up to it exists. */
    static final Map<String, Integer> REVISIONS = Map.of("qualifying", 1, SCORING, 1);

    /** The prompt of each stage that has one. A stage the AI acts in without one has no turn ({@code no_prompt}). */
    static final Map<String, String> PROMPT_BY_STAGE = Map.of("new", "qualifying", "qualifying", "qualifying");

    /** A prompt's current instructions and their version. */
    record Instructions(String version, String text) {

        Instructions {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return "PromptFiles.Instructions[version=" + version + "]";
        }
    }

    private final Map<String, Instructions> current;

    PromptFiles() {
        Map<String, Instructions> loaded = new HashMap<>();
        REVISIONS.forEach((prompt, latest) -> {
            for (int revision = 1; revision <= latest; revision++) {
                String text = read(prompt, revision);
                if (revision == latest) loaded.put(prompt, new Instructions(prompt + "/" + revision, text));
            }
        });
        this.current = Map.copyOf(loaded);
    }

    /** The instructions for a turn in this stage, or empty for a stage with no prompt. */
    Optional<Instructions> forStage(String stage) {
        String prompt = PROMPT_BY_STAGE.get(stage);
        return prompt == null ? Optional.empty() : Optional.of(current.get(prompt));
    }

    /** The scoring prompt's current instructions (step 4.6b). */
    Instructions scoring() {
        return current.get(SCORING);
    }

    /** A revision's text as written. Fails with IllegalStateException naming the file when it is missing or not text. */
    static String read(String prompt, int revision) {
        String path = path(prompt, revision);
        byte[] bytes;
        try (InputStream in = PromptFiles.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing prompt revision " + path);
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read prompt revision " + path, e);
        }
        return text(path, bytes);
    }

    static String text(String path, byte[] bytes) {
        String text;
        try {
            text = StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalStateException("Prompt revision " + path + " is not UTF-8", e);
        }
        if (text.isBlank()) throw new IllegalStateException("Prompt revision " + path + " is empty");
        return text;
    }

    static String path(String prompt, int revision) {
        return "ai-prompts/" + prompt + "/" + revision + ".md";
    }
}
