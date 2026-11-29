CREATE TABLE aorist_context_catalogs (
    dataset_id VARCHAR(100) PRIMARY KEY,
    document_json CLOB NOT NULL,
    version BIGINT NOT NULL
);

CREATE TABLE aorist_context_import_receipts (
    import_id UUID PRIMARY KEY,
    summary_json CLOB NOT NULL
);

ALTER TABLE aorist_questions ADD COLUMN context_dataset_id VARCHAR(100);
ALTER TABLE aorist_questions ADD CONSTRAINT uk_aorist_question_context_dataset
    UNIQUE NULLS DISTINCT (session_id, context_dataset_id, context_exercise_id);
ALTER TABLE aorist_questions ADD CONSTRAINT uk_aorist_question_slot_dataset
    UNIQUE NULLS NOT DISTINCT (session_id, verb_id, person, context_dataset_id, context_exercise_id);
ALTER TABLE aorist_questions DROP CONSTRAINT uk_aorist_question_context;
ALTER TABLE aorist_questions DROP CONSTRAINT uk_aorist_question_verb_person;
