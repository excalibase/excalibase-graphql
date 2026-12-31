-- A plain table, a foreign table that reads it back through postgres_fdw, a partitioned table and a view.
-- The foreign table is never queried: the server definition only has to exist.

CREATE EXTENSION postgres_fdw;
CREATE SERVER loopback FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host 'localhost', dbname 'test');

CREATE SCHEMA fdw_demo;

CREATE TABLE fdw_demo.notes (
    id    BIGINT PRIMARY KEY,
    title TEXT NOT NULL
);

CREATE FOREIGN TABLE fdw_demo.remote_notes (
    id    BIGINT,
    title TEXT
) SERVER loopback OPTIONS (schema_name 'fdw_demo', table_name 'notes');

CREATE TABLE fdw_demo.parts (
    id    BIGINT NOT NULL,
    title TEXT NOT NULL
) PARTITION BY RANGE (id);
CREATE TABLE fdw_demo.parts_low PARTITION OF fdw_demo.parts FOR VALUES FROM (0) TO (1000);

CREATE VIEW fdw_demo.note_titles AS SELECT id, title FROM fdw_demo.notes;
