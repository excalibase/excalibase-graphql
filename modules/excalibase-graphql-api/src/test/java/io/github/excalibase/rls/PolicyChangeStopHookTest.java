package io.github.excalibase.rls;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyChangeStopHookTest {

    @Test
    @DisplayName("stop runs what was registered to stop with the subscriber, once per stop")
    void stop_runsTheRegisteredHook() {
        PolicyChangeSubscriber subscriber = new PolicyChangeSubscriber(List.of(), false, "nats://localhost:4222");
        AtomicInteger stopped = new AtomicInteger();
        subscriber.onStop(stopped::incrementAndGet);

        subscriber.stop();

        assertThat(stopped).hasValue(1);
    }
}
