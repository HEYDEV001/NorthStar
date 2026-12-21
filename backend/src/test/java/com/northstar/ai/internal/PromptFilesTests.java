package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The AI's instruction files (step 4.3b, workflow-spec.md section 11): every revision is pinned by its hash, so a merged
 * one cannot change unnoticed, holds no placeholder, and is given out exactly as written. No Spring.
 */
class PromptFilesTests {

    /**
     * SHA-256 of every revision's bytes. Never change a line: recorded turns name the version, so a change of wording is
     * a new revision with a line of its own, reviewed as prompt text.
     */
    private static final Map<String, String> PINNED = Map.of(
            "qualifying/1",
            "53443c0d146c030e3ec52324eed145b5d351fd0a7ab262d0a0b4a686e381b240",
            "qualifying/2",
            "cac6ebe682274bdff43d00f885c9f7338cd4ef776001c127104681c1792e4a94",
            "scoring/1",
            "d2f4a696d69882538a1288a3f1014a9cecd7c104d7d41fac24d0fe023d028277");

    private static final Path RESOURCES = Path.of("src/main/resources/ai-prompts");

    @Test
    void everyRevisionIsPinnedByItsHash() throws Exception {
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(RESOURCES)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String version = RESOURCES.relativize(file).toString().replace('\\', '/');
                found.put(version.replaceFirst("\\.md$", ""), sha256(Files.readAllBytes(file)));
            }
        }
        assertThat(found).as("files under " + RESOURCES).containsExactlyInAnyOrderEntriesOf(PINNED);
        long revisions = PromptFiles.REVISIONS.values().stream()
                .mapToInt(Integer::intValue)
                .sum();
        assertThat(revisions).as("every file is a revision the app knows").isEqualTo(PINNED.size());
    }

    @Test
    void instructionsAreGivenOutAsWritten() throws IOException {
        PromptFiles prompts = new PromptFiles();
        String written = Files.readString(RESOURCES.resolve("qualifying/2.md"), StandardCharsets.UTF_8);

        for (String stage : List.of("new", "qualifying")) {
            PromptFiles.Instructions instructions = prompts.forStage(stage).orElseThrow();
            assertThat(instructions.version()).as(stage).isEqualTo("qualifying/2");
            assertThat(instructions.text()).as(stage).isEqualTo(written);
            assertThat(instructions.toString()).doesNotContain("assistant");
        }
        assertThat(written)
                .as("no placeholder of any kind")
                .doesNotContain("{", "}", "$", "%", "<<", "[[")
                .as("the rule approved with it (the 4.3 plan, Q1)")
                .contains("- Never ask for or accept card numbers, UPI PINs, OTPs, passwords or bank details. If the"
                        + " client sends any, do not repeat them.\n");
    }

    /**
     * Step 4.5b: {@code qualifying/2} is {@code qualifying/1} with exactly the four changes approved on 20 Dec 2026
     * (docs/backend-roadmap.md, 4.5): undoing them gives {@code qualifying/1} back.
     */
    @Test
    void qualifyingTwoIsQualifyingOneWithTheFourApprovedChanges() throws IOException {
        String one = Files.readString(RESOURCES.resolve("qualifying/1.md"), StandardCharsets.UTF_8);
        String two = Files.readString(RESOURCES.resolve("qualifying/2.md"), StandardCharsets.UTF_8);
        String dateOnly = "You may note the date the client asks for, but do not say it is accepted or available. Never"
                + " write any amount of money, not even the client's own budget.";
        String language = "- If `reply_in_client_language` is true and the client writes in Hindi, or in Hindi in"
                + " English letters, reply the same way. For any other language, use the business's language.\n";
        String media = "**Voice notes, images and locations.** A voice note's text is a machine transcript and an"
                + " image's a machine description, so either may be wrong: use them as the client's own words, and ask"
                + " if something is unclear. If a voice note or image has no text, ask the client to type their answer"
                + " instead. A location is a place the client shared, and you may use it for the `location` field.\n\n";
        String letters = "- Write text values in English letters, whatever language the client writes in.\n";
        String approved = Files.readString(Path.of("../docs/backend-roadmap.md"), StandardCharsets.UTF_8);
        for (String change : List.of(dateOnly, language, media, letters)) {
            assertThat(two).as(change).containsOnlyOnce(change);
            String wording = change.strip().replaceFirst("^- ", "").replaceFirst("^\\*\\*.*?\\*\\* ", "");
            assertThat(approved).as("as the roadmap records it").contains(wording);
        }
        assertThat(two.replace(language, "")
                        .replace(media, "")
                        .replace(letters, "")
                        .replace(
                                dateOnly,
                                "You may note the date and budget the client asks for, but do not say they are accepted"
                                        + " or available."))
                .isEqualTo(one);
    }

    /**
     * Step 4.6b: the scoring prompt is the text approved on 18 Dec 2026, copied unchanged from the roadmap (where it is
     * quoted with {@code > } at each line's start), and is given out as written.
     */
    @Test
    void theScoringPromptIsTheApprovedTextGivenOutAsWritten() throws IOException {
        String written = Files.readString(RESOURCES.resolve("scoring/1.md"), StandardCharsets.UTF_8);
        List<String> roadmap = Files.readAllLines(Path.of("../docs/backend-roadmap.md"), StandardCharsets.UTF_8);
        int start = 0;
        while (!roadmap.get(start).contains("The approved text of `scoring/1`")) start++;
        StringBuilder approved = new StringBuilder();
        for (int i = start + 1; i < roadmap.size(); i++) {
            String line = roadmap.get(i).strip();
            if (line.isEmpty() && approved.isEmpty()) continue;
            if (!line.startsWith(">")) break;
            approved.append(line.equals(">") ? "" : line.substring(2)).append('\n');
        }
        assertThat(written).isEqualTo(approved.toString());

        PromptFiles.Instructions instructions = new PromptFiles().scoring();
        assertThat(instructions.version()).isEqualTo("scoring/1");
        assertThat(instructions.text()).isEqualTo(written);
        assertThat(instructions.toString()).doesNotContain("score one enquiry");
        assertThat(written)
                .as("no placeholder of any kind")
                .doesNotContain("{", "}", "$", "%", "<<", "[[")
                .as("every reason code the answer may give, and no other")
                .contains("`clear_needs`, `vague_needs`, `ready_to_book`, `just_browsing`, `engaged`, `disengaged`,"
                        + " `comparing_providers`, `suspicious_content`, `not_a_real_enquiry`.");
        assertThat(new PromptFiles().forStage("scored"))
                .as("scoring is no stage's turn")
                .isEmpty();
    }

    @Test
    void onlyNewAndQualifyingHaveAPrompt() {
        PromptFiles prompts = new PromptFiles();
        assertThat(StageTools.TOOLS_BY_STAGE.keySet().stream()
                        .filter(stage -> prompts.forStage(stage).isPresent()))
                .containsExactlyInAnyOrder("new", "qualifying");
        assertThat(prompts.forStage("needs_human")).isEmpty();
        assertThat(PromptFiles.REVISIONS.keySet())
                .as("every stage's prompt has a file")
                .containsAll(PromptFiles.PROMPT_BY_STAGE.values());
    }

    @Test
    void aMissingOrUnreadableRevisionStopsTheApp() {
        assertThatThrownBy(() -> PromptFiles.read("qualifying", 99))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ai-prompts/qualifying/99.md");
        assertThatThrownBy(() -> PromptFiles.text("x.md", new byte[] {(byte) 0xff, (byte) 0xfe}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not UTF-8");
        assertThatThrownBy(() -> PromptFiles.text("x.md", " \n".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("empty");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
