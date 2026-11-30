package io.github.excalibase.mongodb;

import io.github.excalibase.rls.Policy;

import java.util.List;

/**
 * The write side of a permission document: who may insert, update and delete what, and the checks a written
 * document must pass. A check is kept apart from the row filters so the two can never stand in for each other:
 * filters choose the documents a request may touch, checks judge the document it leaves behind.
 */
record WriteRules(List<WriteGrant> grants, List<Policy> insertChecks, List<Policy> updateChecks) {

    static final WriteRules NONE = new WriteRules(List.of(), List.of(), List.of());

    WriteRules {
        grants = List.copyOf(grants);
        insertChecks = List.copyOf(insertChecks);
        updateChecks = List.copyOf(updateChecks);
    }
}
