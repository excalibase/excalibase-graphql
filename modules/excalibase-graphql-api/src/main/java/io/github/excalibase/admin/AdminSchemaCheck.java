package io.github.excalibase.admin;

import io.github.excalibase.access.RuleProblem;
import io.github.excalibase.access.RuleProblems;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.metadata.SchemaCheck;
import io.github.excalibase.schema.GraphqlSchemaManager;

import java.util.List;


/**
 * Judges a document against the schema this replica has loaded, with the engine's own resolver. Until a schema is
 * loaded there is nothing to judge against and the answer is no warnings: a save never waits for it.
 */
final class AdminSchemaCheck {

    private final GraphqlSchemaManager schemas;

    AdminSchemaCheck(GraphqlSchemaManager schemas) {
        this.schemas = schemas;
    }

    /** The check for the schema as it is now, or null when none is loaded. */
    SchemaCheck current() {
        GraphqlSchemaManager.EngineState state = schemas.getEngineState();
        if (state == null) {
            return null;
        }
        return new SchemaCheck() {
            @Override
            public List<RuleProblem> problems(PermissionSet document) {
                return RuleProblems.find(state.compiler().dialect().permissionDialect(),
                        state.compiler().schemaInfo(), document);
            }

            @Override
            public boolean hasTables() {
                return !state.compiler().schemaInfo().getTableNames().isEmpty();
            }
        };
    }
}
