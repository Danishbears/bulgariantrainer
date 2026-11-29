package com.example.bulgariantrainer.service;

import com.example.bulgariantrainer.dto.AoristContextDataset;
import com.example.bulgariantrainer.dto.AoristContextDataset.Exercise;
import com.example.bulgariantrainer.entity.AoristContextCatalog;
import com.example.bulgariantrainer.entity.AoristDataset;
import com.example.bulgariantrainer.entity.AoristVerb;
import com.example.bulgariantrainer.exception.AoristException;
import com.example.bulgariantrainer.repository.AoristDatasetRepository;
import com.example.bulgariantrainer.repository.AoristContextCatalogRepository;
import com.example.bulgariantrainer.repository.AoristVerbRepository;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;

@Service
public class AoristContextService {
    private static final String FORMAT = "bulgariantrainer.aorist-context";
    private static final int FORMAT_VERSION = 1;
    static final String BLANK = "___";
    private static final Set<String> DOCUMENT_FIELDS = Set.of("format", "formatVersion", "datasetId",
            "datasetRevision", "verbDatasetId", "verbDatasetRevision", "language", "translationLanguage", "entries");
    private static final Set<String> ENTRY_FIELDS = Set.of("id", "verbId", "person", "templateBg", "translationRu",
            "feedbackRu");
    private static final Resource PILOT = new ClassPathResource(
            "learning-materials/aorist/bulgarian_aorist_context_pilot.json");

    private final AoristJson json;
    private final AoristValidation validation;
    private final AoristDatasetRepository datasets;
    private final AoristVerbRepository verbs;
    private final AoristContextCatalogRepository catalogs;
    private final boolean pilotEnabled;

    public AoristContextService(AoristJson json, AoristValidation validation, AoristDatasetRepository datasets,
                                AoristVerbRepository verbs, AoristContextCatalogRepository catalogs,
                                @Value("${training.aorist.context.bundled-pilot-enabled:true}") boolean pilotEnabled) {
        this.json = json;
        this.validation = validation;
        this.datasets = datasets;
        this.verbs = verbs;
        this.catalogs = catalogs;
        this.pilotEnabled = pilotEnabled;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AoristContextDataset loadPilot() {
        return load(PILOT);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AoristContextDataset load(Resource source) {
        AoristContextDataset context = parse(source);
        resolve(context, false);
        return context;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PracticeCatalog lockCatalogForPractice() {
        return effectiveCatalog(true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ResolvedExercise> catalogForAvailability() {
        return effectiveCatalog(false).exercises();
    }

    public record ResolvedExercise(String datasetId, Exercise exercise, AoristVerb verb) {}
    public record PracticeCatalog(List<ResolvedExercise> exercises, boolean bundledOnly) {}

    Optional<AoristContextDataset> bundledPilot() {
        return pilotEnabled ? Optional.of(parse(PILOT)) : Optional.empty();
    }

    AoristContextDataset stored(AoristContextCatalog catalog) {
        return json.read(catalog.getDocumentJson(), AoristContextDataset.class);
    }

    private PracticeCatalog effectiveCatalog(boolean lockDatasets) {
        var documents = new LinkedHashMap<String, AoristContextDataset>();
        bundledPilot().ifPresent(pilot -> documents.put(pilot.datasetId(), pilot));
        var persisted = catalogs.findAll(Sort.by("datasetId"));
        persisted.stream().map(this::stored).forEach(doc -> documents.put(doc.datasetId(), doc));

        var exercises = new ArrayList<ResolvedExercise>();
        AoristException unavailable = null;
        for (var document : documents.values()) {
            try {
                exercises.addAll(resolve(document, lockDatasets));
            } catch (AoristException error) {
                if (error.getStatus() != 409) throw error;
                if (unavailable == null) unavailable = error;
            }
        }
        if (exercises.isEmpty() && unavailable != null) throw unavailable;
        return new PracticeCatalog(List.copyOf(exercises), persisted.isEmpty());
    }

    private List<ResolvedExercise> resolve(AoristContextDataset context, boolean lockDataset) {
        var dataset = requiredVerbDataset(context, lockDataset);
        var resolved = new ArrayList<ResolvedExercise>();
        for (int i = 0; i < context.entries().size(); i++) {
            Exercise exercise = context.entries().get(i);
            resolved.add(new ResolvedExercise(context.datasetId(), exercise, resolveVerb(dataset, exercise, i)));
        }
        return List.copyOf(resolved);
    }

    AoristDataset requiredVerbDataset(AoristContextDataset context, boolean lockDataset) {
        String reference = context.verbDatasetId() + " revision " + context.verbDatasetRevision();
        // Verb edits and imports take this same dataset lock before changing the answers.
        var matchingDataset = lockDataset ? datasets.findForUpdate(context.verbDatasetId())
                : datasets.findByNamespace(context.verbDatasetId());
        var dataset = matchingDataset.orElseThrow(() ->
                unavailable("$.verbDatasetId", "Import verb dataset " + reference + " before loading this context"));
        if (dataset.getDatasetRevision() != context.verbDatasetRevision()) {
            throw unavailable("$.verbDatasetRevision",
                    "Expected " + reference + " but found revision " + dataset.getDatasetRevision());
        }
        return dataset;
    }

    AoristVerb resolveVerb(AoristDataset dataset, Exercise exercise, int index) {
        String path = "$.entries[" + index + "]";
        String reference = dataset.getNamespace() + " revision " + dataset.getDatasetRevision();
        var verb = verbs.findByDatasetIdAndExternalId(dataset.getId(), exercise.verbId()).orElseThrow(() ->
                unavailable(path + ".verbId", "Verb " + exercise.verbId() + " is missing from " + reference));
        if (verb.forms(exercise.person()).isEmpty()) {
            throw unavailable(path + ".person", "No accepted forms for " + exercise.verbId()
                    + " / " + exercise.person() + " in " + reference);
        }
        return verb;
    }

    private AoristContextDataset parse(Resource source) {
        JsonNode root = readDocument(readBytes(source));
        var metadata = parseMetadata(root);
        var exercises = new ArrayList<Exercise>();
        var ids = new HashSet<String>();
        JsonNode entries = root.path("entries");
        for (int i = 0; i < entries.size(); i++) {
            Exercise exercise = parseExercise(entries.get(i), i);
            if (!ids.add(exercise.id())) {
                throw invalid("$.entries[" + i + "].id", "Repeated exercise ID: " + exercise.id());
            }
            exercises.add(exercise);
        }
        return metadata.withEntries(metadata.datasetRevision(), exercises);
    }

    byte[] readBytes(Resource source) {
        try (var input = source.getInputStream()) {
            byte[] bytes = input.readNBytes(AoristImportParser.MAX_BYTES + 1);
            if (bytes.length > AoristImportParser.MAX_BYTES) {
                throw invalid("$", "Maximum file size is 1 MiB");
            }
            return bytes;
        } catch (IOException e) {
            throw new AoristException(500, "AORIST_CONTEXT_READ_FAILED", "Cannot read " + source.getDescription());
        }
    }

    JsonNode readDocument(byte[] bytes) {
        JsonNode root;
        try {
            root = json.tree(AoristJson.utf8(bytes));
        } catch (CharacterCodingException e) {
            throw invalid("$", "Expected valid UTF-8");
        } catch (JacksonException e) {
            throw invalid("$", "Malformed JSON, duplicate object keys or trailing content");
        }
        if (root == null || !root.isObject()) {
            throw invalid("$", "Expected a JSON object");
        }
        return root;
    }

    AoristContextDataset parseMetadata(JsonNode root) {
        if (!FORMAT.equals(AoristValidation.string(root, "format"))) {
            throw invalid("$.format", "Expected " + FORMAT);
        }
        if (positiveInteger(root, "formatVersion") != FORMAT_VERSION) {
            throw invalid("$.formatVersion", "Only integer formatVersion 1 is supported");
        }
        requireFields(root, DOCUMENT_FIELDS, "$");
        String datasetId = datasetId(root, "datasetId");
        int revision = positiveInteger(root, "datasetRevision");
        String verbDatasetId = datasetId(root, "verbDatasetId");
        int verbRevision = positiveInteger(root, "verbDatasetRevision");
        if (!"bg".equals(AoristValidation.string(root, "language"))) {
            throw invalid("$.language", "Expected bg");
        }
        if (!"ru".equals(AoristValidation.string(root, "translationLanguage"))) {
            throw invalid("$.translationLanguage", "Expected ru");
        }
        JsonNode entries = root.path("entries");
        if (!entries.isArray() || entries.isEmpty()) {
            throw invalid("$.entries", "Expected a nonempty array");
        }
        return new AoristContextDataset(FORMAT, FORMAT_VERSION, datasetId, revision, verbDatasetId, verbRevision,
                "bg", "ru", List.of());
    }

    Exercise parseExercise(JsonNode entry, int index) {
        String path = "$.entries[" + index + "]";
        requireFields(entry, ENTRY_FIELDS, path);
        String id = requiredText(entry, "id", path);
        if (id.length() > 100 || !id.equals(id.strip())) {
            throw invalid(path + ".id", "Expected at most 100 characters without surrounding whitespace");
        }
        String verbId = requiredText(entry, "verbId", path);
        String person = requiredText(entry, "person", path);
        if (!AoristValidation.PERSONS.contains(person)) {
            throw invalid(path + ".person", "Expected one of " + AoristValidation.PERSONS);
        }
        String template = requiredText(entry, "templateBg", path);
        int blank = template.indexOf(BLANK);
        if (blank < 0 || template.indexOf(BLANK, blank + 1) >= 0) {
            throw invalid(path + ".templateBg", "Expected exactly one literal " + BLANK);
        }
        String translation = requiredText(entry, "translationRu", path);
        String feedback = entry.has("feedbackRu") ? requiredText(entry, "feedbackRu", path) : null;
        return new Exercise(id, verbId, person, template, translation, feedback);
    }

    private String datasetId(JsonNode root, String field) {
        try {
            return validation.datasetId(AoristValidation.string(root, field));
        } catch (AoristException e) {
            throw invalid("$." + field, e.getMessage());
        }
    }

    private static int positiveInteger(JsonNode root, String field) {
        JsonNode value = root.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) {
            throw invalid("$." + field, "Expected a positive integer");
        }
        return value.intValue();
    }

    private static void requireFields(JsonNode node, Set<String> allowed, String path) {
        if (!node.isObject()) {
            throw invalid(path, "Expected a JSON object");
        }
        for (String field : node.propertyNames()) {
            if (!allowed.contains(field)) {
                throw invalid(path + "." + field, "Unknown field");
            }
        }
    }

    private static String requiredText(JsonNode node, String field, String path) {
        String value = AoristValidation.string(node, field);
        if (value == null || value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw invalid(path + "." + field, "Expected nonblank text");
        }
        return value;
    }

    private static AoristException invalid(String path, String message) {
        return new AoristException(400, "INVALID_AORIST_CONTEXT", path + ": " + message);
    }

    private static AoristException unavailable(String path, String message) {
        return new AoristException(409, "AORIST_CONTEXT_VERBS_UNAVAILABLE", path + ": " + message);
    }
}
