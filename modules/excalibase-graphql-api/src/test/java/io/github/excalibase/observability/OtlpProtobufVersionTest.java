package io.github.excalibase.observability;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OtlpProtobufVersionTest {

  @Test
  @DisplayName("the OTLP metric classes load with the protobuf we ship, or the engine does not start with an OTLP endpoint")
  void otlpMetricClassesLoad() {
    assertDoesNotThrow(() -> Class.forName("io.opentelemetry.proto.metrics.v1.Metric"));
  }
}
