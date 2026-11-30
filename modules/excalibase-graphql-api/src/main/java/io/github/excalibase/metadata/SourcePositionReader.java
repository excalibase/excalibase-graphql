package io.github.excalibase.metadata;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Maps a text that already parsed to {@link SourcePositions}. A text that cannot be mapped maps to nothing. */
final class SourcePositionReader {

    private SourcePositionReader() {
    }

    static SourcePositions of(String text, LoaderOptions yamlOptions) {
        SourcePositions positions = new SourcePositions();
        try {
            if (ConfigText.isJson(text)) {
                json(text, positions);
            } else {
                Node root = new Yaml(yamlOptions).compose(new StringReader(text));
                if (root != null) {
                    yaml(root, new ArrayList<>(), positions);
                }
            }
        } catch (IOException | RuntimeException _) {
            return SourcePositions.NONE;
        }
        return positions;
    }

    private static void yaml(Node node, List<String> path, SourcePositions positions) {
        positions.put(path, node.getStartMark().getLine() + 1, node.getStartMark().getColumn() + 1);
        if (node instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                if (entry.getKeyNode() instanceof ScalarNode key) {
                    List<String> child = append(path, key.getValue());
                    yaml(entry.getValueNode(), child, positions);
                    positions.put(child, key.getStartMark().getLine() + 1, key.getStartMark().getColumn() + 1);
                }
            }
        } else if (node instanceof SequenceNode sequence) {
            int index = 0;
            for (Node element : sequence.getValue()) {
                yaml(element, append(path, String.valueOf(index++)), positions);
            }
        }
    }

    /** One level of the JSON being walked: the path of the container, and where its next child goes. */
    private static final class Frame {
        final List<String> path;
        final boolean object;
        int nextIndex;
        String key;
        SourcePositions.Position keyPosition;

        Frame(List<String> path, boolean object) {
            this.path = path;
            this.object = object;
        }
    }

    private static void json(String text, SourcePositions positions) throws IOException {
        Deque<Frame> open = new ArrayDeque<>();
        try (JsonParser parser = new JsonFactory().createParser(text)) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                switch (token) {
                    case FIELD_NAME -> {
                        open.peek().key = parser.currentName();
                        open.peek().keyPosition = tokenPosition(parser);
                    }
                    case END_OBJECT, END_ARRAY -> open.pop();
                    default -> value(token, parser, open, positions);
                }
            }
        }
    }

    private static void value(JsonToken token, JsonParser parser, Deque<Frame> open, SourcePositions positions) {
        Frame parent = open.peek();
        List<String> path = childPath(parent);
        SourcePositions.Position at = parent != null && parent.object ? parent.keyPosition : tokenPosition(parser);
        positions.put(path, at.line(), at.column());
        if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
            open.push(new Frame(path, token == JsonToken.START_OBJECT));
        }
    }

    private static SourcePositions.Position tokenPosition(JsonParser parser) {
        return new SourcePositions.Position(parser.currentTokenLocation().getLineNr(),
                parser.currentTokenLocation().getColumnNr());
    }

    private static List<String> childPath(Frame parent) {
        if (parent == null) {
            return List.of();
        }
        return append(parent.path, parent.object ? parent.key : String.valueOf(parent.nextIndex++));
    }

    private static List<String> append(List<String> path, String name) {
        List<String> longer = new ArrayList<>(path);
        longer.add(name);
        return longer;
    }
}
