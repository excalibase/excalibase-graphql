-- Rows that share a place (ctid) or a key across the tables one name stands for.

-- Partitioned, with a partition of a partition. The login may delete from bills but not update it.
CREATE TABLE bills (id INT, region INT, st TEXT, PRIMARY KEY (region, id)) PARTITION BY LIST (region);
CREATE TABLE bills_1 PARTITION OF bills FOR VALUES IN (1);
CREATE TABLE bills_2 PARTITION OF bills FOR VALUES IN (2) PARTITION BY RANGE (id);
CREATE TABLE bills_2_low PARTITION OF bills_2 FOR VALUES FROM (0) TO (100);
-- The same under the database's own row security, with no policy for UPDATE and no primary key.
CREATE TABLE vaults (id INT, region INT, st TEXT) PARTITION BY LIST (region);
CREATE TABLE vaults_1 PARTITION OF vaults FOR VALUES IN (1);
CREATE TABLE vaults_2 PARTITION OF vaults FOR VALUES IN (2);
ALTER TABLE vaults ENABLE ROW LEVEL SECURITY;
CREATE POLICY vaults_read ON vaults FOR SELECT USING (true);
CREATE POLICY vaults_delete ON vaults FOR DELETE USING (true);

-- Inherited: a primary key holds in each table alone, so both can hold id 1.
CREATE TABLE animals (id INT PRIMARY KEY, region INT, st TEXT);
CREATE TABLE dogs (PRIMARY KEY (id)) INHERITS (animals);
CREATE TABLE strays (id INT PRIMARY KEY, region INT, st TEXT);
CREATE TABLE pups (PRIMARY KEY (id)) INHERITS (strays);
CREATE TABLE crates (id INT, region INT, st TEXT);
CREATE TABLE boxes () INHERITS (crates);

-- A view that shows ctid over a partitioned table.
CREATE TABLE lots (id INT, region INT, st TEXT) PARTITION BY LIST (region);
CREATE TABLE lots_1 PARTITION OF lots FOR VALUES IN (1);
CREATE TABLE lots_2 PARTITION OF lots FOR VALUES IN (2);
CREATE VIEW glimpses AS SELECT ctid, id, region, st FROM lots;

CREATE ROLE engine LOGIN PASSWORD 'engine';
GRANT USAGE ON SCHEMA public TO engine;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO engine;
REVOKE UPDATE ON bills, strays FROM engine;
