-- Fixture for the cross-surface permission suite: two people's notes, with a
-- column nobody but the service role may read, and comments under them.

CREATE TABLE notes (
    id       INT PRIMARY KEY,
    owner_id TEXT NOT NULL,
    title    TEXT NOT NULL,
    secret   TEXT NOT NULL
);

INSERT INTO notes (id, owner_id, title, secret) VALUES
    (1, 'u-1', 'mine',   'my-secret'),
    (2, 'u-2', 'theirs', 'their-secret');

CREATE TABLE comments (
    id       INT PRIMARY KEY,
    note_id  INT NOT NULL REFERENCES notes (id),
    owner_id TEXT NOT NULL,
    body     TEXT NOT NULL
);

INSERT INTO comments (id, note_id, owner_id, body) VALUES
    (1, 1, 'u-1', 'my comment on my note'),
    (2, 1, 'u-2', 'their comment on my note'),
    (3, 2, 'u-2', 'their comment on their note');
