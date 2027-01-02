-- far: the tables of "the other server" (this database again, through postgres_fdw); near: what the engine serves of them.
CREATE EXTENSION postgres_fdw;
CREATE SCHEMA far;
CREATE SCHEMA near;
CREATE TYPE near.kind AS ENUM ('open', 'shut');
CREATE TABLE far.ev (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') PARTITION BY LIST (region);
CREATE TABLE far.ev_a PARTITION OF far.ev FOR VALUES IN ('a');
CREATE TABLE far.ev_b PARTITION OF far.ev FOR VALUES IN ('b');
CREATE TABLE far.ev_c PARTITION OF far.ev FOR VALUES IN ('c');
CREATE TABLE far.plain (id INT PRIMARY KEY, region TEXT, note TEXT, kind near.kind DEFAULT 'open');
CREATE SERVER far_server FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host 'localhost', dbname 'test');
CREATE SERVER gone FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host '127.0.0.1', port '1', dbname 'test', connect_timeout '2');
CREATE USER MAPPING FOR CURRENT_USER SERVER far_server OPTIONS (user 'test', password 'test');
CREATE USER MAPPING FOR CURRENT_USER SERVER gone OPTIONS (user 'test', password 'test');
CREATE FOREIGN TABLE near.ev (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') SERVER far_server OPTIONS (schema_name 'far', table_name 'ev');
CREATE FOREIGN TABLE near.plain (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') SERVER far_server OPTIONS (schema_name 'far', table_name 'plain');
CREATE FOREIGN TABLE near.away (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') SERVER gone OPTIONS (schema_name 'far', table_name 'plain');
CREATE VIEW near.seen AS SELECT id, region, note, kind FROM near.ev;
CREATE VIEW near.seen_plain AS SELECT id, region, note, kind FROM near.plain;
CREATE VIEW near.seen_twice AS SELECT id, region, note, kind FROM near.seen_plain;
CREATE TABLE near.parent (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') PARTITION BY LIST (region);
CREATE FOREIGN TABLE near.parent_far PARTITION OF near.parent FOR VALUES IN ('a', 'b', 'c')
    SERVER far_server OPTIONS (schema_name 'far', table_name 'ev');
CREATE TABLE near.parent_here PARTITION OF near.parent FOR VALUES IN ('x');
CREATE TABLE near.kept (id INT PRIMARY KEY, region TEXT, note TEXT, kind near.kind DEFAULT 'open');
-- A view over a table kept here, until a test points it at a foreign one.
CREATE VIEW near.turns AS SELECT id, region, note, kind FROM near.kept;
CREATE TABLE near.keyed (id INT PRIMARY KEY, region TEXT, note TEXT, kind near.kind DEFAULT 'open');
CREATE FOREIGN TABLE near.keyed_far () INHERITS (near.keyed) SERVER far_server OPTIONS (schema_name 'far', table_name 'ev');
-- The foreign table of "later" stands alone until a test attaches it to the parent that is already served.
CREATE TABLE near.later (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') PARTITION BY LIST (region);
CREATE TABLE near.later_here PARTITION OF near.later FOR VALUES IN ('x');
CREATE FOREIGN TABLE near.later_far (id INT, region TEXT, note TEXT, kind near.kind DEFAULT 'open') SERVER far_server OPTIONS (schema_name 'far', table_name 'ev');
CREATE FOREIGN TABLE near.kept_far (id INT NOT NULL, region TEXT, note TEXT, kind near.kind DEFAULT 'open') SERVER far_server OPTIONS (schema_name 'far', table_name 'ev');
-- A server may prefer one plan for all values; a write must still run the plan that was judged.
ALTER DATABASE test SET plan_cache_mode = 'force_generic_plan';
