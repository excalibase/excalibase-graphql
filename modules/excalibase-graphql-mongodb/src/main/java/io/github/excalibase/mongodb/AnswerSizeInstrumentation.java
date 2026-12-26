package io.github.excalibase.mongodb;

import graphql.execution.AbortExecutionException;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters;
import graphql.language.OperationDefinition;
import graphql.schema.DataFetcher;
import graphql.schema.DataFetchingEnvironment;
import graphql.schema.GraphQLTypeUtil;
import java.util.Map;
import org.bson.types.Binary;

/**
 * Counts the bytes of the answer while it is built: every field each time it is answered, so aliases, and one related
 * document shared by many rows, count as often as the client receives them. Over the limit a query stops; a mutation
 * still runs its remaining writes, as it would have, but nothing more is put into its answer.
 */
final class AnswerSizeInstrumentation extends SimplePerformantInstrumentation {

    /** Quotes, colon and comma around one key and its value. */
    private static final int PUNCTUATION = 6;
    /** Stands for a null. */
    private static final int SHORT_VALUE = 8;

    @Override
    public DataFetcher<?> instrumentDataFetcher(DataFetcher<?> fetcher, InstrumentationFieldFetchParameters parameters,
                                                InstrumentationState state) {
        DataFetchingEnvironment environment = parameters.getEnvironment();
        if (AnswerBudget.answeredOver()) {
            if (environment.getOperationDefinition().getOperation() != OperationDefinition.Operation.MUTATION) {
                throw new AbortExecutionException();
            }
            if (environment.getExecutionStepInfo().getPath().getLevel() > 1) {
                return env -> null;
            }
        }
        return env -> {
            Object value = fetcher.get(env);
            boolean leaf = GraphQLTypeUtil.isLeaf(GraphQLTypeUtil.unwrapAll(env.getFieldType()));
            AnswerBudget.answer(env.getField().getResultKey().length() + PUNCTUATION + (leaf ? jsonBytes(value) : 0L));
            return value;
        };
    }

    /** About the bytes {@code value} takes as JSON, without building it. */
    private static long jsonBytes(Object value) {
        return switch (value) {
            case null -> SHORT_VALUE;
            case CharSequence text -> textBytes(text);
            case Map<?, ?> map -> map.entrySet().stream()
                    .mapToLong(entry -> textBytes(String.valueOf(entry.getKey())) + jsonBytes(entry.getValue()) + 2).sum();
            case Iterable<?> items -> {
                long bytes = 2;
                for (Object item : items) {
                    bytes += jsonBytes(item) + 1;
                }
                yield bytes;
            }
            case Binary binary -> binary.length() * 4L / 3;
            default -> textBytes(String.valueOf(value));
        };
    }

    /** The UTF-8 length of the text as a JSON string, escapes included. */
    private static long textBytes(CharSequence text) {
        long bytes = 2;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20) {
                bytes += 6;
            } else if (c == '"' || c == '\\') {
                bytes += 2;
            } else if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800 || Character.isSurrogate(c)) {
                bytes += 2;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }
}
