package io.github.excalibase.schema.introspection;

import org.junit.jupiter.api.Test;

import static graphql.Scalars.GraphQLInt;
import static graphql.Scalars.GraphQLString;
import static org.assertj.core.api.Assertions.assertThat;

class IntervalTypeMappingTest {

    @Test
    void intervalIsTextThoughItsNameHoldsInt() {
        assertThat(TypeMapping.mapInputType("interval")).isSameAs(GraphQLString);
        assertThat(TypeMapping.mapInputType("INTERVAL")).isSameAs(GraphQLString);
        assertThat(TypeMapping.mapInputType("integer")).isSameAs(GraphQLInt);
    }
}
