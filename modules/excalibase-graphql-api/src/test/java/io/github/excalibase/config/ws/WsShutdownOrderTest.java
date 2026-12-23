package io.github.excalibase.config.ws;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.excalibase.support.EngineProperties;
import io.micronaut.context.ApplicationContext;
import io.micronaut.core.order.OrderUtil;
import io.micronaut.runtime.graceful.GracefulShutdownCapable;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WsShutdownOrderTest {

    @Test
    @DisplayName("the sockets stop before every other part of the graceful stop (EXC-1197)")
    void stopsBeforeEveryOtherPart() {
        Map<String, Object> properties = new HashMap<>(EngineProperties.unreachableDatabase("test-proj"));
        properties.put("app.nats.enabled", "false");
        try (ApplicationContext context = ApplicationContext.run(properties)) {
            WsShutdown sockets = context.getBean(WsShutdown.class);
            var others = context.getBeansOfType(GracefulShutdownCapable.class).stream()
                    .filter(part -> part != sockets)
                    .toList();

            assertThat(others).isNotEmpty().allSatisfy(part ->
                    assertThat(OrderUtil.getOrder(sockets)).isLessThan(OrderUtil.getOrder(part)));
        }
    }
}
