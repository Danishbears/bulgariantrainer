package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.SQLException;

public class V11__aorist_context_practice extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return 2026112901;
    }

    @Override
    public void migrate(Context context) throws SQLException {
        Connection db = context.getConnection();
        // V10 used unnamed inline constraints for both of these checks.
        String exerciseTypeCheck = constraint(db, """
                SELECT t.CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS t
                JOIN INFORMATION_SCHEMA.CONSTRAINT_COLUMN_USAGE c ON c.CONSTRAINT_SCHEMA=t.CONSTRAINT_SCHEMA
                    AND c.CONSTRAINT_NAME=t.CONSTRAINT_NAME
                WHERE t.TABLE_SCHEMA=? AND t.TABLE_NAME='AORIST_SESSIONS'
                    AND t.CONSTRAINT_TYPE='CHECK' AND c.COLUMN_NAME='EXERCISE_TYPE'
                """);
        String uniqueVerbPerson = constraint(db, """
                SELECT t.CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS t
                JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE k ON k.CONSTRAINT_SCHEMA=t.CONSTRAINT_SCHEMA
                    AND k.CONSTRAINT_NAME=t.CONSTRAINT_NAME
                WHERE t.TABLE_SCHEMA=? AND t.TABLE_NAME='AORIST_QUESTIONS' AND t.CONSTRAINT_TYPE='UNIQUE'
                GROUP BY t.CONSTRAINT_NAME HAVING COUNT(*)=3
                    AND SUM(CASE WHEN k.COLUMN_NAME IN ('SESSION_ID','VERB_ID','PERSON') THEN 1 ELSE 0 END)=3
                """);
        try (var statement = db.createStatement()) {
            statement.execute("""
                    ALTER TABLE aorist_sessions ADD CONSTRAINT ck_aorist_session_exercise
                    CHECK (exercise_type IN ('TYPED','MULTIPLE_CHOICE','CONTEXT_TYPED'))
                    """);
            statement.execute("ALTER TABLE aorist_sessions DROP CONSTRAINT " + exerciseTypeCheck);
            statement.execute("ALTER TABLE aorist_questions ADD COLUMN context_exercise_id VARCHAR(100)");
            statement.execute("""
                    ALTER TABLE aorist_questions ADD CONSTRAINT uk_aorist_question_verb_person
                    UNIQUE NULLS NOT DISTINCT (session_id,verb_id,person,context_exercise_id)
                    """);
            statement.execute("""
                    ALTER TABLE aorist_questions ADD CONSTRAINT uk_aorist_question_context
                    UNIQUE NULLS DISTINCT (session_id,context_exercise_id)
                    """);
            statement.execute("ALTER TABLE aorist_questions DROP CONSTRAINT " + uniqueVerbPerson);
        }
    }

    private String constraint(Connection db, String sql) throws SQLException {
        try (var query = db.prepareStatement(sql)) {
            query.setString(1, db.getSchema());
            try (var result = query.executeQuery()) {
                if (!result.next()) throw new SQLException("Expected a matching V10 aorist constraint");
                String name = result.getString(1);
                if (result.next()) throw new SQLException("Found more than one matching V10 aorist constraint");
                return "\"" + name.replace("\"", "\"\"") + "\"";
            }
        }
    }
}
