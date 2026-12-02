-- Fixture for the cross-surface permission suite: notes of two people, with a
-- column the role is never offered. The test resets the rows before each case.

CREATE TABLE notes (
    id       INT PRIMARY KEY,
    owner_id TEXT NOT NULL,
    title    TEXT NOT NULL,
    secret   TEXT NOT NULL DEFAULT 'none'
);
