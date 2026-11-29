package com.example.bulgariantrainer.dto;

import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

public final class AoristContextImportDtos {
    private AoristContextImportDtos() {}

    public enum Classification { NEW, UNCHANGED, CONFLICT, INVALID }
    public record Issue(String code, String path, String message) {}
    public record Row(int index, String id, String templateBg, Classification classification, Issue issue) {}
    public record Preview(UUID importId, String datasetId, Integer datasetRevision, String verbDatasetId,
                          Integer verbDatasetRevision, long newExercises, long unchanged, long conflicts,
                          long invalid, Issue issue, List<Row> rows) {}
    public record ConfirmRequest(@NotNull UUID importId) {}
    public record Summary(String datasetId, int datasetRevision, long added, long unchanged, int total) {}
}
