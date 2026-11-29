package com.example.bulgariantrainer.dto;

import java.util.List;

public record AoristContextDataset(String format, int formatVersion, String datasetId, int datasetRevision,
                                   String verbDatasetId, int verbDatasetRevision, String language,
                                   String translationLanguage, List<Exercise> entries) {
    public AoristContextDataset {
        entries = List.copyOf(entries);
    }

    public AoristContextDataset withEntries(int revision, List<Exercise> exercises) {
        return new AoristContextDataset(format, formatVersion, datasetId, revision, verbDatasetId,
                verbDatasetRevision, language, translationLanguage, exercises);
    }

    public record Exercise(String id, String verbId, String person, String templateBg, String translationRu,
                           String feedbackRu) {}

    public record Preview(String format, int formatVersion, String datasetId, int datasetRevision,
                          String verbDatasetId, int verbDatasetRevision, String language,
                          String translationLanguage, List<Prompt> entries) {
        public Preview(AoristContextDataset dataset) {
            this(dataset.format(), dataset.formatVersion(), dataset.datasetId(), dataset.datasetRevision(),
                    dataset.verbDatasetId(), dataset.verbDatasetRevision(), dataset.language(),
                    dataset.translationLanguage(), dataset.entries().stream()
                            .map(e -> new Prompt(e.id(), e.verbId(), e.person(), e.templateBg())).toList());
        }
    }

    public record Prompt(String id, String verbId, String person, String templateBg) {}
}
