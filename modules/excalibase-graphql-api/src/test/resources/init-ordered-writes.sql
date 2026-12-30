-- Fixture for several writes in one mutation and for Collection writes under concurrency.

CREATE TABLE hats (id INT PRIMARY KEY, title TEXT NOT NULL DEFAULT 'hat', stock INT NOT NULL DEFAULT 1);
CREATE TABLE seats (id INT PRIMARY KEY, status TEXT NOT NULL DEFAULT 'free', holder TEXT);
CREATE TABLE desks (floor INT, num INT, status TEXT NOT NULL DEFAULT 'free', holder TEXT, PRIMARY KEY (floor, num));
CREATE TABLE tickets (id INT, region INT, status TEXT NOT NULL DEFAULT 'free', holder TEXT,
    PRIMARY KEY (region, id)) PARTITION BY LIST (region);
CREATE TABLE tickets_1 PARTITION OF tickets FOR VALUES IN (1);
CREATE TABLE tickets_2 PARTITION OF tickets FOR VALUES IN (2);
-- No primary key, plain and partitioned: two partitions hold rows at the same ctid.
CREATE TABLE stools (num INT, status TEXT NOT NULL DEFAULT 'free', holder TEXT);
CREATE TABLE benches (num INT, region INT, status TEXT NOT NULL DEFAULT 'free', holder TEXT) PARTITION BY LIST (region);
CREATE TABLE benches_1 PARTITION OF benches FOR VALUES IN (1);
CREATE TABLE benches_2 PARTITION OF benches FOR VALUES IN (2);
CREATE VIEW seat_view AS SELECT id, status, holder FROM seats;

CREATE TABLE parents (id INT PRIMARY KEY);
CREATE TABLE children (id INT PRIMARY KEY, parent_id INT NOT NULL REFERENCES parents (id));

-- Writing a row whose note names a failure makes the database raise it.
CREATE TABLE faults (id INT PRIMARY KEY, note TEXT);
CREATE SEQUENCE fault_once;
CREATE FUNCTION raise_fault() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.note = 'disk-full' THEN RAISE EXCEPTION 'no space left' USING ERRCODE = '53100'; END IF;
    IF NEW.note = 'read-only' THEN RAISE EXCEPTION 'read-only transaction' USING ERRCODE = '25006'; END IF;
    IF NEW.note = 'conflict' THEN RAISE EXCEPTION 'conflict' USING ERRCODE = '40001'; END IF;
    IF NEW.note = 'conflict-once' AND nextval('fault_once') = 1 THEN
        RAISE EXCEPTION 'conflict' USING ERRCODE = '40001';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER faults_raise BEFORE INSERT OR UPDATE ON faults FOR EACH ROW EXECUTE FUNCTION raise_fault();

-- The login may delete from ledger but not update it.
CREATE TABLE ledger (id INT PRIMARY KEY, note TEXT);
-- The database's own row security, with no policy for UPDATE.
CREATE TABLE guarded (id INT PRIMARY KEY, note TEXT);
ALTER TABLE guarded ENABLE ROW LEVEL SECURITY;
CREATE POLICY guarded_read ON guarded FOR SELECT USING (true);
CREATE POLICY guarded_delete ON guarded FOR DELETE USING (true);

CREATE ROLE engine LOGIN PASSWORD 'engine';
ALTER ROLE engine SET lock_timeout = '4s';
GRANT USAGE ON SCHEMA public TO engine;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO engine;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO engine;
REVOKE UPDATE ON ledger FROM engine;
