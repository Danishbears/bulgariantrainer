package com.example.bulgariantrainer;

import com.example.bulgariantrainer.dto.AoristDtos.ConfirmRequest;
import com.example.bulgariantrainer.dto.AoristDtos.Selection;
import com.example.bulgariantrainer.exception.AoristException;
import com.example.bulgariantrainer.service.AoristContextService;
import com.example.bulgariantrainer.service.AoristImportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:aorist-context;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AoristContextIntegrationTests {
    private static final String PILOT = "/api/aorist-context/pilot";
    private static final String PRACTICE = "/api/aorist-practice";
    private static final String CORE = "bg-aorist-core-40";
    private static final String CONTEXT_FILE = "learning-materials/aorist/bulgarian_aorist_context_pilot.json";
    private static final Path IMPORT_FILE = Path.of("learning-materials/aorist/bulgarian_aorist_context.json");
    private static final String CONTEXT_IMPORT = "/api/aorist-context/imports";
    private static final String CONTEXT_AVAILABILITY = PRACTICE + "/availability?exerciseType=CONTEXT_TYPED";
    private static final Path VERB_FILE = Path.of("learning-materials/aorist/bulgarian_aorist_40.json");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AoristContextService context;
    @Autowired AoristImportService imports;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clearVerbData() {
        jdbc.update("DELETE FROM aorist_context_import_receipts");
        jdbc.update("DELETE FROM aorist_context_catalogs");
        jdbc.update("DELETE FROM aorist_attempts");
        jdbc.update("DELETE FROM aorist_questions");
        jdbc.update("DELETE FROM aorist_sessions");
        jdbc.update("DELETE FROM aorist_progress");
        jdbc.update("DELETE FROM aorist_import_receipts");
        jdbc.update("DELETE FROM aorist_forms");
        jdbc.update("DELETE FROM aorist_verbs");
        jdbc.update("DELETE FROM aorist_datasets");
    }

    @Test
    void suppliedImportExtendsPilotWithoutChangingAnExistingSession() throws Exception {
        importVerbs(CORE, 1);
        var originalSession = start("CONTEXT_TYPED", Map.of());
        byte[] bytes = Files.readAllBytes(IMPORT_FILE);
        var preview = contextPreview(bytes);

        assertThat(preview.path("newExercises").asInt()).isEqualTo(33);
        assertThat(preview.path("unchanged").asInt()).isEqualTo(7);
        assertThat(preview.path("invalid").asInt()).isZero();
        assertThat(preview.path("conflicts").asInt()).isZero();
        assertThat(preview.toString()).doesNotContain("translationRu", "feedbackRu", "acceptedAnswers");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM aorist_context_catalogs", Long.class)).isZero();
        assertThat(read(CONTEXT_AVAILABILITY).path("eligibleQuestions").asInt()).isEqualTo(7);

        var summary = confirmContext(preview, 200);
        assertThat(summary.path("added").asInt()).isEqualTo(33);
        assertThat(summary.path("unchanged").asInt()).isEqualTo(7);
        assertThat(summary.path("total").asInt()).isEqualTo(40);
        assertThat(confirmContext(preview, 200)).isEqualTo(summary);
        assertThat(read(CONTEXT_AVAILABILITY).path("eligibleQuestions").asInt()).isEqualTo(40);
        var original = sessionPath(originalSession);
        assertThat(read(original + "/question")).isEqualTo(originalSession);
        var saved = send(original + "/answers", Map.of("questionId", questionId(originalSession), "answer", "пих"), 200);
        assertThat(saved.at("/currentQuestion/feedback/outcome").asText()).isEqualTo("CORRECT");
        assertThat(saved.path("totalQuestions").asInt()).isEqualTo(7);
        var next = send(original + "/next", Map.of("questionId", questionId(originalSession)), 200);
        assertThat(next.at("/currentQuestion/prompt/templateBg").asText()).startsWith("Вчера на обяд");

        var newSession = start("CONTEXT_TYPED", Map.of());
        var ids = jdbc.queryForList("SELECT context_exercise_id FROM aorist_questions WHERE session_id = ?",
                String.class, newSession.path("id").asLong());
        assertThat(ids).hasSize(10).doesNotHaveDuplicates().anyMatch(id -> id.compareTo("bgctx-007") > 0);

        var repeat = contextPreview(bytes);
        assertThat(repeat.path("newExercises").asInt()).isZero();
        assertThat(repeat.path("unchanged").asInt()).isEqualTo(40);
        assertThat(confirmContext(repeat, 200).path("added").asInt()).isZero();
    }

    @Test
    void missingReferencesMalformedRowsAndConflictsBlockTheEntireImport() throws Exception {
        var original = (ObjectNode) json.readTree(Files.readAllBytes(IMPORT_FILE));
        var missing = contextPreview(json.writeValueAsBytes(original));
        assertThat(missing.path("verbDatasetId").asText()).isEqualTo(CORE);
        assertThat(missing.path("verbDatasetRevision").asInt()).isEqualTo(1);
        assertThat(missing.at("/issue/code").asText()).isEqualTo("AORIST_CONTEXT_VERBS_UNAVAILABLE");
        assertThat(missing.path("invalid").asInt()).isEqualTo(40);

        importVerbs(CORE, 1);
        var invalid = original.deepCopy();
        ((ObjectNode) invalid.path("entries").get(7)).put("templateBg", "Липсва пропуск.");
        ((ObjectNode) invalid.path("entries").get(8)).put("verbId", "missing");
        ((ObjectNode) invalid.path("entries").get(9)).put("id", "bgctx-011");
        var rejected = contextPreview(json.writeValueAsBytes(invalid));
        assertThat(rejected.path("importId").isNull()).isTrue();
        assertThat(rejected.path("invalid").asInt()).isEqualTo(4);
        assertThat(rejected.at("/rows/7/id").asText()).isEqualTo("bgctx-008");
        assertThat(rejected.at("/rows/8/issue/path").asText()).isEqualTo("$.entries[8].verbId");
        assertThat(rejected.at("/rows/9/issue/code").asText()).isEqualTo("DUPLICATE_CONTEXT_ID");

        var conflict = original.deepCopy();
        ((ObjectNode) conflict.path("entries").get(0)).put("translationRu", "Изменённый перевод.");
        var blocked = contextPreview(json.writeValueAsBytes(conflict));
        assertThat(blocked.path("conflicts").asInt()).isEqualTo(1);
        assertThat(blocked.path("newExercises").asInt()).isEqualTo(33);
        assertThat(blocked.at("/rows/0/id").asText()).isEqualTo("bgctx-001");
        assertThat(blocked.path("importId").isNull()).isTrue();
        send(CONTEXT_IMPORT + "/confirm", Map.of("importId", UUID.randomUUID()), 410);
        assertThat(read(CONTEXT_AVAILABILITY).path("eligibleQuestions").asInt()).isEqualTo(7);
    }

    @Test
    void confirmationRejectsAStalePreviewAndSameIdsInAnotherDatasetRemainDistinct() throws Exception {
        importVerbs(CORE, 1);
        byte[] original = Files.readAllBytes(IMPORT_FILE);
        var first = contextPreview(original);
        var stale = contextPreview(original);
        confirmContext(first, 200);
        assertThat(confirmContext(stale, 409).path("code").asText()).isEqualTo("STALE_CONTEXT_PREVIEW");

        var other = pilotDocument();
        other.put("datasetId", "bg-aorist-context-other");
        ((tools.jackson.databind.node.ArrayNode) other.path("entries")).removeAll().add(pilotDocument().path("entries").get(0));
        assertThat(confirmContext(contextPreview(json.writeValueAsBytes(other)), 200).path("added").asInt()).isEqualTo(1);
        assertThat(read(CONTEXT_AVAILABILITY).path("eligibleQuestions").asInt()).isEqualTo(41);
    }

    @Test
    void pilotLoadsAfterExplicitImportAndStopsLoadingAfterRevisionChanges() throws Exception {
        mvc.perform(get(PILOT)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(CORE + " revision 1")));

        importVerbs(CORE, 1);
        byte[] response = mvc.perform(get(PILOT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(7))
                .andExpect(jsonPath("$.entries[0].translationRu").doesNotExist())
                .andExpect(jsonPath("$.entries[0].feedbackRu").doesNotExist())
                .andExpect(jsonPath("$.entries[0].forms").doesNotExist())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readTree(response).path("entries").get(0).path("templateBg").asText())
                .isEqualTo("Тази сутрин аз ___ билков чай преди работа.");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM aorist_sessions", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM aorist_progress", Long.class)).isZero();

        importVerbs(CORE, 2);
        mvc.perform(get(PILOT)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("$.verbDatasetRevision")))
                .andExpect(jsonPath("$.entries").doesNotExist());
    }

    @Test
    void contextGradesInOrderAndHidesFeedbackUntilAnAnswerIsSaved() throws Exception {
        importVerbs(CORE, 1);
        mvc.perform(get(PRACTICE + "/availability").param("exerciseType", "CONTEXT_TYPED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.requestedSize").value(10))
                .andExpect(jsonPath("$.offeredSize").value(7));
        send(PRACTICE + "/sessions", Map.of("requestId", UUID.randomUUID(), "exerciseType", "CONTEXT_TYPED",
                "size", 11), 400);
        var first = start("CONTEXT_TYPED", Map.of());
        String session = sessionPath(first);
        long firstId = questionId(first);
        assertThat(first.path("totalQuestions").asInt()).isEqualTo(7);
        assertThat(first.at("/currentQuestion/prompt/templateBg").asText())
                .isEqualTo("Тази сутрин аз ___ билков чай преди работа.");
        assertThat(first.at("/currentQuestion/prompt/lemma").asText()).isEqualTo("пия");
        assertThat(first.at("/currentQuestion/prompt/personLabel").asText()).isEqualTo("аз");
        assertThat(first.at("/currentQuestion/prompt/russianMeaning").isMissingNode()).isTrue();
        assertThat(first.toString()).doesNotContain("translationRu", "completedSentenceBg", "acceptedAnswers", "feedbackRu");
        assertThat(read(session + "/question")).isEqualTo(first);
        send(session + "/reveal", Map.of("questionId", firstId), 409);
        mvc.perform(get(session + "/questions/" + firstId + "/explanation")).andExpect(status().isConflict());
        send(session + "/answers", Map.of("questionId", firstId, "optionId", UUID.randomUUID()), 400);

        var answer = Map.of("questionId", firstId, "answer", "  ПИ́Х  ");
        var graded = send(session + "/answers", answer, 200);
        var feedback = graded.at("/currentQuestion/feedback");
        assertThat(feedback.path("outcome").asText()).isEqualTo("CORRECT");
        assertThat(feedback.path("completedSentenceBg").asText()).isEqualTo("Тази сутрин аз пих билков чай преди работа.");
        assertThat(feedback.path("translationRu").asText()).isEqualTo("Сегодня утром я выпил травяной чай перед работой.");
        assertThat(feedback.path("feedbackRu").asText()).isEqualTo("Пих — аорист от пия; пиях — имперфект.");
        assertThat(read(session + "/question")).isEqualTo(graded);
        assertThat(send(session + "/answers", answer, 200)).isEqualTo(graded);
        send(session + "/answers", Map.of("questionId", firstId, "answer", "друг отговор"), 409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM aorist_attempts", Long.class)).isEqualTo(1);

        var second = send(session + "/next", Map.of("questionId", firstId), 200);
        assertThat(second.path("currentPosition").asInt()).isEqualTo(2);
        assertThat(read(session + "/question")).isEqualTo(second);
        assertThat(send(session + "/answers", answer, 200)).isEqualTo(second);
        var incorrect = send(session + "/answers", Map.of("questionId", questionId(second), "answer", "ядеше"), 200)
                .at("/currentQuestion/feedback");
        assertThat(incorrect.path("outcome").asText()).isEqualTo("INCORRECT");
        assertThat(incorrect.path("completedSentenceBg").asText()).isEqualTo("Вчера на обяд аз ядох супа с хляб.");
        assertThat(incorrect.path("translationRu").asText()).isEqualTo("Вчера на обед я ел суп с хлебом.");
        assertThat(incorrect.path("feedbackRu").isMissingNode()).isTrue();

        send(session + "/complete", Map.of(), 200);
        var items = read(session + "/results").path("items");
        var templates = pilotDocument().path("entries").valueStream().map(row -> row.path("templateBg").asText()).toList();
        assertThat(items.valueStream().map(item -> item.at("/prompt/templateBg").asText()).toList())
                .containsExactlyElementsOf(templates).doesNotHaveDuplicates();
        assertThat(items.get(2).path("feedback").isNull()).isTrue();
        assertThat(items.get(2).toString()).doesNotContain("translationRu", "acceptedAnswers", "completedSentenceBg");
    }

    @Test
    void teaSentenceAcceptsAoristAndRejectsImperfect() throws Exception {
        importVerbs(CORE, 1);
        for (var example : Map.of("пих", "CORRECT", "пиях", "INCORRECT").entrySet()) {
            var state = start("CONTEXT_TYPED", Map.of("size", 1));
            assertThat(state.at("/currentQuestion/prompt/templateBg").asText())
                    .isEqualTo("Тази сутрин аз ___ билков чай преди работа.");
            var feedback = send(sessionPath(state) + "/answers",
                    Map.of("questionId", questionId(state), "answer", example.getKey()), 200)
                    .at("/currentQuestion/feedback");
            assertThat(feedback.path("outcome").asText()).isEqualTo(example.getValue());
            assertThat(feedback.path("completedSentenceBg").asText())
                    .isEqualTo("Тази сутрин аз пих билков чай преди работа.");
        }
    }

    @Test
    void contextAttemptsAreCountedSeparatelyFromExistingModesAndSchedules() throws Exception {
        importVerbs(CORE, 1);
        var typed = start("TYPED", Map.of("size", 1));
        send(sessionPath(typed) + "/answers", Map.of("questionId", questionId(typed), "answer", "несъществуваща форма"), 200);
        var choice = start("MULTIPLE_CHOICE", Map.of("size", 1));
        send(sessionPath(choice) + "/answers", Map.of("questionId", questionId(choice),
                "optionId", choice.at("/currentQuestion/options/0/optionId").asText()), 200);
        var statistics = PRACTICE + "/statistics?datasetId=" + CORE;
        var before = read(statistics).path("exercises");
        var legacy = read("/api/statistics");
        var schedules = read(PRACTICE + "/progress");
        assertThat(before.get(0).path("answered").asInt()).isEqualTo(1);
        assertThat(before.get(1).path("answered").asInt()).isEqualTo(1);
        var first = start("CONTEXT_TYPED", Map.of("size", 2));
        var session = sessionPath(first);
        send(session + "/answers", Map.of("questionId", questionId(first), "answer", "пих"), 200);
        var second = send(session + "/next", Map.of("questionId", questionId(first)), 200);
        send(session + "/answers", Map.of("questionId", questionId(second), "answer", "ядеше"), 200);

        var after = read(statistics).path("exercises");
        assertThat(after.get(0)).isEqualTo(before.get(0));
        assertThat(after.get(1)).isEqualTo(before.get(1));
        assertThat(after.get(2).path("exerciseType").asText()).isEqualTo("CONTEXT_TYPED");
        assertThat(after.get(2).path("answered").asInt()).isEqualTo(2);
        assertThat(after.get(2).path("correct").asInt()).isEqualTo(1);
        assertThat(after.get(2).path("incorrect").asInt()).isEqualTo(1);
        assertThat(read(PRACTICE + "/progress")).isEqualTo(schedules);
        assertThat(read("/api/statistics")).isEqualTo(legacy);
    }

    @Test
    void rejectsMatchingVerbIdsInAnotherDatasetAndMissingVerbsAfterPartialImport() throws Exception {
        importVerbs("unrelated-aorist", 1);
        mvc.perform(get(PILOT)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("$.verbDatasetId")));

        importVerbs(CORE, 1, "bgaor-034");
        mvc.perform(get(PILOT)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("$.entries[1].verbId: Verb bgaor-036")))
                .andExpect(jsonPath("$.entries").doesNotExist());
    }

    @Test
    void rejectsPersonWithoutAnyStoredForms() throws Exception {
        importVerbs(CORE, 1);
        jdbc.update("DELETE FROM aorist_forms WHERE person = '1sg' AND verb_id IN "
                + "(SELECT id FROM aorist_verbs WHERE external_id = 'bgaor-034')");
        mvc.perform(get(PILOT)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("$.entries[0].person")))
                .andExpect(jsonPath("$.entries").doesNotExist());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /format                         | "different-format"       | $.format
            /formatVersion                  | 2                        | $.formatVersion
            /formatVersion                  | "1"                      | $.formatVersion
            /verbDatasetRevision            | 0                        | $.verbDatasetRevision
            /entries/1/id                   | "bgctx-001"              | $.entries[1].id
            /entries/1/templateBg           | "Няма празно място."     | $.entries[1].templateBg
            /entries/1/templateBg           | "Две ___ места ___."     | $.entries[1].templateBg
            /entries/1/templateBg           | "Четири ____."           | $.entries[1].templateBg
            /entries/1/translationRu        | "  "                     | $.entries[1].translationRu
            /entries/1/translationRu        | null                     | $.entries[1].translationRu
            /entries/1/person               | "4sg"                    | $.entries[1].person
            /entries/1/answers              | ["ядох"]                 | $.entries[1].answers
            """)
    void rejectsMalformedDocumentsWithTheFieldPath(String pointer, String replacement, String path) throws IOException {
        ObjectNode document = pilotDocument();
        int fieldStart = pointer.lastIndexOf('/');
        ObjectNode parent = (ObjectNode) document.at(pointer.substring(0, fieldStart));
        parent.set(pointer.substring(fieldStart + 1), json.readTree(replacement));

        assertInvalid(json.writeValueAsBytes(document), path);
    }

    @Test
    void rejectsInvalidEncodingDuplicateObjectKeysAndTrailingJson() {
        assertInvalid(new byte[] {(byte) 0xc3, 0x28}, "valid UTF-8");
        assertInvalid("{\"format\":1,\"format\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8), "Malformed JSON");
        assertInvalid("{} {}".getBytes(java.nio.charset.StandardCharsets.UTF_8), "Malformed JSON");
    }

    private void assertInvalid(byte[] bytes, String message) {
        assertThatThrownBy(() -> context.load(new ByteArrayResource(bytes)))
                .isInstanceOfSatisfying(AoristException.class, error -> {
                    assertThat(error.getCode()).isEqualTo("INVALID_AORIST_CONTEXT");
                    assertThat(error).hasMessageContaining(message);
                });
    }

    private ObjectNode pilotDocument() throws IOException {
        return (ObjectNode) json.readTree(new ClassPathResource(CONTEXT_FILE).getContentAsByteArray());
    }

    private JsonNode contextPreview(byte[] bytes) throws Exception {
        var file = new MockMultipartFile("file", "context.json", "application/json", bytes);
        return json.readTree(mvc.perform(multipart(CONTEXT_IMPORT + "/preview").file(file)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode confirmContext(JsonNode preview, int expectedStatus) throws Exception {
        return send(CONTEXT_IMPORT + "/confirm", Map.of("importId", preview.path("importId").asText()), expectedStatus);
    }

    private JsonNode start(String type, Map<String, ?> settings) throws Exception {
        var body = new java.util.HashMap<String, Object>(settings);
        body.put("requestId", UUID.randomUUID());
        body.put("exerciseType", type);
        return send(PRACTICE + "/sessions", body, 201);
    }

    private static String sessionPath(JsonNode state) {
        return PRACTICE + "/sessions/" + state.path("id").asLong();
    }

    private static long questionId(JsonNode state) {
        return state.at("/currentQuestion/id").asLong();
    }

    private JsonNode send(String path, Map<String, ?> body, int expectedStatus) throws Exception {
        return json.readTree(mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode read(String path) throws Exception {
        return json.readTree(mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private void importVerbs(String datasetId, int revision, String... selectedIds) throws IOException {
        ObjectNode document = (ObjectNode) json.readTree(Files.readAllBytes(VERB_FILE));
        document.put("datasetId", datasetId);
        document.put("datasetRevision", revision);
        var preview = imports.preview(new MockMultipartFile("file", "verbs.json", "application/json",
                json.writeValueAsBytes(document)));
        assertThat(preview.errors()).isEmpty();
        var ids = java.util.Set.of(selectedIds);
        var selection = preview.entries().stream()
                .filter(entry -> ids.isEmpty() || ids.contains(entry.externalId()))
                .map(entry -> new Selection(entry.externalId(), entry.expectedVersion()))
                .toList();
        imports.confirm(new ConfirmRequest(preview.importId(), UUID.randomUUID(), selection, false));
    }
}
