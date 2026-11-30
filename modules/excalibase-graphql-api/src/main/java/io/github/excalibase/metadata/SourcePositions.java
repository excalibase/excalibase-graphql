package io.github.excalibase.metadata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Where each key and list item of a YAML or JSON text starts, so an error can say "line 4, column 5". */
final class SourcePositions {

    /** One-based, as editors show them. */
    record Position(int line, int column) {
        String describe() {
            return "line " + line + ", column " + column;
        }
    }

    static final SourcePositions NONE = new SourcePositions();

    private final Map<List<String>, Position> byPath = new HashMap<>();

    void record(List<String> path, int line, int column) {
        byPath.put(List.copyOf(path), new Position(line, column));
    }

    /** The position of the path, or of the closest ancestor that has one; null when the text is unmapped. */
    Position nearest(List<String> path) {
        List<String> walk = new ArrayList<>(path);
        while (true) {
            Position found = byPath.get(walk);
            if (found != null || walk.isEmpty()) {
                return found;
            }
            walk.removeLast();
        }
    }
}
