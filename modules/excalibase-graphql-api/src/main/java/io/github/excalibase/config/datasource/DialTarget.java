package io.github.excalibase.config.datasource;

/** Where a project's database is dialled, as its vault record names it. */
public record DialTarget(String host, int port) { }
