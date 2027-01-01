-- Fixture for writing every column type the engine offers on Postgres.
CREATE TYPE mood AS ENUM ('happy', 'sad');
CREATE TABLE sw (
    id SERIAL PRIMARY KEY, label TEXT UNIQUE,
    c_time TIME, c_timetz TIMETZ, c_date DATE, c_ts TIMESTAMP, c_tstz TIMESTAMPTZ, c_interval INTERVAL,
    c_uuid UUID, c_inet INET, c_cidr CIDR, c_macaddr MACADDR, c_bytea BYTEA, c_bit BIT(8), c_money MONEY,
    c_numeric NUMERIC(10, 2), c_json JSON, c_jsonb JSONB, c_xml XML, c_int4range INT4RANGE, c_tsrange TSRANGE,
    c_daterange DATERANGE, c_tsvector TSVECTOR, c_int_arr INT[], c_text_arr TEXT[], c_uuid_arr UUID[],
    c_ts_arr TIMESTAMP[], c_mood mood
);
