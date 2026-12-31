package io.github.excalibase.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;

/** Each round takes every place of a small engine, and the next one needs them again at once. */
class EngineClientClosesIntegrationTest extends EngineIntegrationTest {

    private static final int PER_CPU = 8;
    private static final int PLACES = PER_CPU * Runtime.getRuntime().availableProcessors();

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> settings = new HashMap<>(EngineProperties.unreachableDatabase("test-proj"));
        settings.put("app.overload.max-connections-per-cpu", Integer.toString(PER_CPU));
        settings.put("app.overload.max-client-share-percent", "100");
        settings.put("test.slow-endpoint", "true");
        return settings;
    }

    @RepeatedTest(4)
    @DisplayName("a test closes its connections, so the next one finds every place free")
    void theNextTestFindsEveryPlaceFree() throws Exception {
        List<Integer> answers = new ArrayList<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> running = new ArrayList<>();
            for (int i = 0; i < PLACES; i++) {
                running.add(callers.submit(() -> http.get("/test-proj/slow").status()));
            }
            for (Future<Integer> answer : running) {
                answers.add(answer.get());
            }
        }

        assertThat(answers).hasSize(PLACES).containsOnly(200);
    }
}
