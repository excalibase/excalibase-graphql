package io.github.excalibase.compiler;

/** A JDBC template that says how many bytes of rows a write may read back before it is refused. */
public interface BoundedAnswers {

    long maxAnswerBytes();
}
