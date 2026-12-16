CREATE TABLE IF NOT EXISTS stats_invalidation (
    merchant_id BIGINT NOT NULL PRIMARY KEY,
    ticket VARCHAR(36) NOT NULL,
    pending INT NOT NULL
);
