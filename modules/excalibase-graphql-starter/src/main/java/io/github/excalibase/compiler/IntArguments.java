package io.github.excalibase.compiler;

import graphql.language.IntValue;
import java.math.BigDecimal;

/** An integer argument, read exactly: a value that is not a 32-bit integer is refused, never cut to fit. */
public final class IntArguments {

    private IntArguments() {
    }

    /**
     * @param given the argument's literal or its variable's value
     * @return the integer it holds, or null when none was given
     * @throws IllegalArgumentException naming {@code name} when the value is no 32-bit integer
     */
    public static Integer read(String name, Object given) {
        Object value = given instanceof IntValue literal ? literal.getValue() : given;
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException _) {
                // refused below
            }
        }
        throw new IllegalArgumentException("Argument '" + name + "' must be a whole number between "
                + Integer.MIN_VALUE + " and " + Integer.MAX_VALUE);
    }
}
