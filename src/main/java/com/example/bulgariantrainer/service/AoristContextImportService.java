package com.example.bulgariantrainer.service;

import com.example.bulgariantrainer.dto.AoristContextDataset;
import com.example.bulgariantrainer.dto.AoristContextDataset.Exercise;
import com.example.bulgariantrainer.dto.AoristContextImportDtos.*;
import com.example.bulgariantrainer.entity.AoristContextCatalog;
import com.example.bulgariantrainer.entity.AoristContextImportReceipt;
import com.example.bulgariantrainer.entity.AoristDataset;
import com.example.bulgariantrainer.exception.AoristException;
import com.example.bulgariantrainer.repository.AoristContextCatalogRepository;
import com.example.bulgariantrainer.repository.AoristContextImportReceiptRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import static com.example.bulgariantrainer.dto.AoristContextImportDtos.Classification.*;

@Service
public class AoristContextImportService {
    private record Pending(byte[] bytes, Preview preview, Instant expiresAt) {}
    private record Inspection(Preview preview, AoristContextDataset incoming, AoristContextDataset existing) {}

    private final AoristContextService context;
    private final AoristContextCatalogRepository catalogs;
    private final AoristContextImportReceiptRepository receipts;
    private final AoristJson json;
    private final TransactionTemplate read;
    private final TransactionTemplate write;
    private final LinkedHashMap<UUID, Pending> pending = new LinkedHashMap<>();

    public AoristContextImportService(AoristContextService context, AoristContextCatalogRepository catalogs,
                                      AoristContextImportReceiptRepository receipts, AoristJson json,
                                      PlatformTransactionManager transactions) {
        this.context = context;
        this.catalogs = catalogs;
        this.receipts = receipts;
        this.json = json;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        write = new TransactionTemplate(transactions);
    }

    public Preview preview(MultipartFile file) {
        String name = Objects.toString(file.getOriginalFilename(), "");
        if (!name.toLowerCase(Locale.ROOT).endsWith(".json")) {
            throw new AoristException(415, "UNSUPPORTED_FILE", "Use a JSON file");
        }
        byte[] bytes = context.readBytes(file.getResource());
        UUID id = UUID.randomUUID();
        Preview preview = read.execute(status -> inspect(bytes, id, false).preview());
        if (preview.importId() != null) remember(id, bytes, preview);
        return preview;
    }

    private synchronized void remember(UUID id, byte[] bytes, Preview preview) {
        Instant now = Instant.now();
        pending.values().removeIf(item -> !item.expiresAt().isAfter(now));
        while (pending.size() >= 5) pending.remove(pending.sequencedKeySet().getFirst());
        pending.put(id, new Pending(bytes, preview, now.plus(Duration.ofMinutes(30))));
    }

    // The local application serializes context confirmations through commit, including new namespaces.
    public synchronized Summary confirm(UUID id) {
        Summary summary = write.execute(status -> {
            var previous = receipts.findById(id);
            if (previous.isPresent()) return json.read(previous.get().getSummaryJson(), Summary.class);
            var item = pending.get(id);
            if (item == null || !item.expiresAt().isAfter(Instant.now())) {
                throw new AoristException(410, "PREVIEW_EXPIRED", "Preview expired or application restarted; upload again");
            }
            var checked = inspect(item.bytes(), id, true);
            if (!checked.preview().equals(item.preview())) {
                throw new AoristException(409, "STALE_CONTEXT_PREVIEW", "Context or its verb dataset changed; preview again");
            }
            return save(id, checked);
        });
        pending.remove(id);
        return summary;
    }

    private Summary save(UUID id, Inspection checked) {
        var stored = new LinkedHashMap<String, Exercise>();
        var existing = checked.existing();
        if (existing != null) existing.entries().forEach(entry -> stored.put(entry.id(), entry));
        var incoming = checked.incoming();
        incoming.entries().forEach(entry -> stored.putIfAbsent(entry.id(), entry));
        int revision = existing == null ? incoming.datasetRevision()
                : Math.max(existing.datasetRevision(), incoming.datasetRevision());
        var document = incoming.withEntries(revision, new ArrayList<>(stored.values()));
        var catalog = catalogs.findById(incoming.datasetId());
        if (catalog.isEmpty()) {
            catalogs.save(new AoristContextCatalog(incoming.datasetId(), json.write(document)));
        } else if (!document.equals(existing)) {
            catalog.get().update(json.write(document));
        }
        var summary = new Summary(incoming.datasetId(), revision, checked.preview().newExercises(),
                checked.preview().unchanged(), stored.size());
        receipts.save(new AoristContextImportReceipt(id, json.write(summary)));
        return summary;
    }

    private Inspection inspect(byte[] bytes, UUID id, boolean lock) {
        JsonNode root;
        try {
            root = context.readDocument(bytes);
        } catch (AoristException error) {
            return new Inspection(preview(id, null, List.of(), issue(error)), null, null);
        }
        JsonNode entries = root.path("entries");
        AoristContextDataset metadata;
        try {
            metadata = context.parseMetadata(root);
        } catch (AoristException error) {
            return new Inspection(preview(id, null, blockedRows(entries, INVALID), issue(error)), null, null);
        }
        AoristDataset verbDataset;
        try {
            verbDataset = context.requiredVerbDataset(metadata, lock);
        } catch (AoristException error) {
            return new Inspection(preview(id, metadata, blockedRows(entries, INVALID), issue(error)), null, null);
        }
        var existing = catalogs.findById(metadata.datasetId()).map(context::stored)
                .or(() -> context.bundledPilot().filter(pilot -> pilot.datasetId().equals(metadata.datasetId())))
                .orElse(null);
        if (existing != null && (!existing.verbDatasetId().equals(metadata.verbDatasetId())
                || existing.verbDatasetRevision() != metadata.verbDatasetRevision())) {
            var issue = new Issue("CONTEXT_VERB_DATASET_CONFLICT", "$.verbDatasetId",
                    "This context dataset already references " + existing.verbDatasetId()
                            + " revision " + existing.verbDatasetRevision());
            return new Inspection(preview(id, metadata, blockedRows(entries, CONFLICT), issue), null, existing);
        }
        var stored = new HashMap<String, Exercise>();
        if (existing != null) existing.entries().forEach(entry -> stored.put(entry.id(), entry));
        var ids = new HashMap<String, Integer>();
        entries.forEach(entry -> ids.merge(AoristValidation.string(entry, "id"), 1, Integer::sum));
        var incoming = new ArrayList<Exercise>();
        var rows = new ArrayList<Row>();
        for (int i = 0; i < entries.size(); i++) {
            var node = entries.get(i);
            String exerciseId = AoristValidation.string(node, "id");
            try {
                var exercise = context.parseExercise(node, i);
                if (ids.get(exercise.id()) > 1) {
                    rows.add(row(i, node, INVALID, new Issue("DUPLICATE_CONTEXT_ID", "$.entries[" + i + "].id",
                            "Repeated exercise ID: " + exercise.id())));
                    continue;
                }
                var verb = context.resolveVerb(verbDataset, exercise, i);
                if (verb.getReflexiveParticle() != null) {
                    rows.add(row(i, node, INVALID, new Issue("AORIST_CONTEXT_REFLEXIVE_VERB",
                            "$.entries[" + i + "].verbId", "Context sentences require a non-reflexive verb")));
                    continue;
                }
                var prior = stored.get(exerciseId);
                if (prior != null && !prior.equals(exercise)) {
                    rows.add(row(i, node, CONFLICT, new Issue("CONTEXT_ID_CONFLICT", "$.entries[" + i + "].id",
                            "This exercise ID already has different content in the context dataset")));
                    continue;
                }
                incoming.add(exercise);
                rows.add(row(i, node, prior == null ? NEW : UNCHANGED, null));
            } catch (AoristException error) {
                rows.add(row(i, node, INVALID, issue(error)));
            }
        }
        return new Inspection(preview(id, metadata, rows, null),
                metadata.withEntries(metadata.datasetRevision(), incoming), existing);
    }

    private static Preview preview(UUID id, AoristContextDataset metadata, List<Row> rows, Issue issue) {
        long added = count(rows, NEW), unchanged = count(rows, UNCHANGED);
        long conflicts = count(rows, CONFLICT), invalid = count(rows, INVALID);
        return new Preview(issue == null && conflicts == 0 && invalid == 0 ? id : null,
                metadata == null ? null : metadata.datasetId(), metadata == null ? null : metadata.datasetRevision(),
                metadata == null ? null : metadata.verbDatasetId(), metadata == null ? null : metadata.verbDatasetRevision(),
                added, unchanged, conflicts, invalid, issue, List.copyOf(rows));
    }

    private static long count(List<Row> rows, Classification classification) {
        return rows.stream().filter(row -> row.classification() == classification).count();
    }

    private static List<Row> blockedRows(JsonNode entries, Classification classification) {
        var rows = new ArrayList<Row>();
        if (entries.isArray()) {
            for (int i = 0; i < entries.size(); i++) rows.add(row(i, entries.get(i), classification, null));
        }
        return rows;
    }

    private static Row row(int index, JsonNode node, Classification classification, Issue issue) {
        return new Row(index + 1, AoristValidation.string(node, "id"),
                AoristValidation.string(node, "templateBg"), classification, issue);
    }

    private static Issue issue(AoristException error) {
        String message = error.getMessage();
        int separator = message.indexOf(": ");
        return new Issue(error.getCode(), separator < 0 ? "$" : message.substring(0, separator),
                separator < 0 ? message : message.substring(separator + 2));
    }
}
