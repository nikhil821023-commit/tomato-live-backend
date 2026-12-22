ALTER TABLE users
    ADD COLUMN capacity    INT NOT NULL DEFAULT 2,
    ADD COLUMN active_load INT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_rider_load
        CHECK (capacity >= 1 AND active_load >= 0 AND active_load <= capacity);