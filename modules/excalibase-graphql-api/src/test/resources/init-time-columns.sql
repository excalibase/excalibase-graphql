-- Fixture for time and timetz columns over GraphQL and REST.

CREATE TABLE slots (
    id     SERIAL PRIMARY KEY,
    label  TEXT NOT NULL UNIQUE,
    opens  TIME,
    closes TIMETZ,
    precise TIME(3),
    cost   MONEY
);

CREATE TABLE slot_events (
    id      SERIAL PRIMARY KEY,
    slot_id INT NOT NULL REFERENCES slots (id),
    at      TIMETZ
);

INSERT INTO slots (label, opens, closes) VALUES
    ('seed-a', '08:00:00', '08:00:00+00'),
    ('seed-b', '09:30:00', '09:30:00+00'),
    ('seed-c', '12:00:00', '12:00:00+00'),
    ('seed-d', '15:45:30', '15:45:30+00'),
    ('seed-e', '18:00:00', '18:00:00+00'),
    ('seed-n', NULL, NULL);
