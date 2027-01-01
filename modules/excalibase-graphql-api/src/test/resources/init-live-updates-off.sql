-- One table with live updates on, and tables that are not in the publication the platform reads.
CREATE SCHEMA live_demo;

CREATE TABLE live_demo.live (id BIGINT PRIMARY KEY, title TEXT NOT NULL);
CREATE TABLE live_demo.orders (id BIGINT PRIMARY KEY, title TEXT NOT NULL);
CREATE TABLE live_demo.later (id BIGINT PRIMARY KEY, title TEXT NOT NULL);
CREATE TABLE live_demo.parts (id BIGINT NOT NULL, title TEXT NOT NULL) PARTITION BY RANGE (id);
CREATE TABLE live_demo.parts_low PARTITION OF live_demo.parts FOR VALUES FROM (0) TO (1000);
