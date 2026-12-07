package io.github.excalibase.cdc;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CDCEventKindTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("a change the document watcher marks as a document reads as one")
    void documentKindIsRead() throws Exception {
        CDCEvent event = mapper.readValue("""
                {"type":"INSERT","schema":"app","table":"orders","data":"{}","timestamp":1,"kind":"document"}""", CDCEvent.class);

        assertThat(event.document()).isTrue();
    }

    @Test
    @DisplayName("a change with no kind, or any other kind, is a row")
    void anyOtherKindIsARow() throws Exception {
        CDCEvent plain = mapper.readValue("""
                {"type":"INSERT","schema":"app","table":"orders","data":"{}","timestamp":1}""", CDCEvent.class);
        CDCEvent other = mapper.readValue("""
                {"type":"INSERT","schema":"app","table":"orders","data":"{}","timestamp":1,"kind":"Document"}""", CDCEvent.class);

        assertThat(plain.document()).isFalse();
        assertThat(other.document()).isFalse();
    }
}
