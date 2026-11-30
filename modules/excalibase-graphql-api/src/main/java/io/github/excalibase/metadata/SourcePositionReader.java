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
        positions.record(path, node.getStartMark().getLine() + 1, node.getStartMark().getColumn() + 1);
        if (node instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                if (entry.getKeyNode() instanceof ScalarNode key) {
                    List<String> child = append(path, key.getValue());
                    yaml(entry.getValueNode(), child, positions);
                    positions.record(child, key.getStartMark().getLine() + 1, key.getStartMark().getColumn() + 1);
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
                if (token == JsonToken.FIELD_NAME) {
                    open.peek().key = parser.currentName();
                    open.peek().keyPosition = new SourcePositions.Position(
                            parser.currentTokenLocation().getLineNr(), parser.currentTokenLocation().getColumnNr());
                } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                    open.pop();
                } else {
                    List<String> path = childPath(open.peek());
                    SourcePositions.Position at = open.peek() != null && open.peek().object
                            ? open.peek().keyPosition
                            : new SourcePositions.Position(parser.currentTokenLocation().getLineNr(),
                                    parser.currentTokenLocation().getColumnNr());
                    positions.record(path, at.line(), at.column());
                    if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                        open.push(new Frame(path, token == JsonToken.START_OBJECT));
                    }
                }
            }
        }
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
