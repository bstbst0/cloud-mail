-- Apply after 0001_app_v1.sql. A NULL body marks a retired ID.
CREATE TABLE IF NOT EXISTS app_draft (
    user_id INTEGER NOT NULL,
    draft_id TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    operation_id TEXT,
    account_id INTEGER,
    body TEXT,
    byte_count INTEGER NOT NULL,
    PRIMARY KEY (user_id, draft_id),
    UNIQUE (user_id, operation_id),
    CHECK (
        (body IS NULL AND account_id IS NULL AND byte_count = 0)
        OR (body IS NOT NULL AND account_id IS NOT NULL AND operation_id IS NOT NULL
            AND byte_count = length(CAST(body AS BLOB)) AND byte_count <= 262144)
    )
);
CREATE INDEX IF NOT EXISTS app_draft_account ON app_draft(account_id) WHERE account_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS app_draft_usage ON app_draft(user_id, draft_id, byte_count) WHERE body IS NOT NULL;

-- A rollback and reapply gets a new epoch, so old snapshot cursors cannot match rebuilt sequences.
CREATE TABLE IF NOT EXISTS app_draft_meta (id INTEGER PRIMARY KEY CHECK (id = 1), epoch TEXT NOT NULL);
INSERT OR IGNORE INTO app_draft_meta VALUES (1, lower(hex(randomblob(16))));

-- A per-user snapshot watermark and bounded operation ID history. No draft content here.
CREATE TABLE IF NOT EXISTS app_draft_change (
    user_id INTEGER NOT NULL,
    seq INTEGER NOT NULL,
    operation_id TEXT,
    retired_id TEXT,
    PRIMARY KEY (user_id, seq),
    UNIQUE (user_id, operation_id)
);
CREATE TRIGGER IF NOT EXISTS app_draft_insert AFTER INSERT ON app_draft BEGIN
    INSERT INTO app_draft_change(user_id, seq, operation_id)
    SELECT NEW.user_id, COALESCE(MAX(seq), 0) + 1, NEW.operation_id
    FROM app_draft_change WHERE user_id = NEW.user_id;
END;
CREATE TRIGGER IF NOT EXISTS app_draft_update AFTER UPDATE ON app_draft BEGIN
    INSERT INTO app_draft_change(user_id, seq, operation_id, retired_id)
    SELECT NEW.user_id, COALESCE(MAX(seq), 0) + 1, NEW.operation_id,
        CASE WHEN NEW.body IS NULL AND NEW.draft_id GLOB 'd2_*' THEN NEW.draft_id END
    FROM app_draft_change WHERE user_id = NEW.user_id;
END;
CREATE TRIGGER IF NOT EXISTS app_draft_trim AFTER INSERT ON app_draft_change BEGIN
    -- Creation accepts this or the previous 1,024-change generation only.
    -- The ID can never be recreated once its deletion falls out of this window.
    DELETE FROM app_draft WHERE user_id = NEW.user_id AND body IS NULL
        AND draft_id = (SELECT retired_id FROM app_draft_change
            WHERE user_id = NEW.user_id AND seq = NEW.seq - 2048);
    DELETE FROM app_draft_change WHERE user_id = NEW.user_id AND seq = NEW.seq - 2048;
END;

-- REPLACE on the unique case-insensitive email index can discard a *different*
-- primary key without firing DELETE. Remember only the numeric candidate within
-- the write transaction. An ignored insert never runs the destructive AFTER step.
CREATE TABLE IF NOT EXISTS app_draft_replacement (
    kind TEXT PRIMARY KEY, prior_id INTEGER NOT NULL
);
CREATE TRIGGER IF NOT EXISTS app_draft_account_candidate BEFORE INSERT ON account BEGIN
    DELETE FROM app_draft_replacement WHERE kind = 'account';
    INSERT INTO app_draft_replacement SELECT 'account', account_id FROM account
        WHERE email = NEW.email COLLATE NOCASE LIMIT 1;
END;
CREATE TRIGGER IF NOT EXISTS app_draft_user_candidate BEFORE INSERT ON user BEGIN
    DELETE FROM app_draft_replacement WHERE kind = 'user';
    INSERT INTO app_draft_replacement SELECT 'user', user_id FROM user
        WHERE email = NEW.email COLLATE NOCASE LIMIT 1;
END;

-- Erase the prior owner's content in the same transaction as the legacy account write.
CREATE TRIGGER IF NOT EXISTS app_draft_account_update AFTER UPDATE OF user_id, account_id, is_del ON account
WHEN NEW.user_id IS NOT OLD.user_id OR NEW.account_id IS NOT OLD.account_id OR NEW.is_del IS NOT 0 BEGIN
    UPDATE app_draft SET body = NULL, byte_count = 0, account_id = NULL, operation_id = NULL, version = version + 1
    WHERE account_id = OLD.account_id;
END;
CREATE TRIGGER IF NOT EXISTS app_draft_account_delete AFTER DELETE ON account BEGIN
    UPDATE app_draft SET body = NULL, byte_count = 0, account_id = NULL, operation_id = NULL, version = version + 1
    WHERE account_id = OLD.account_id;
END;
-- SQLite INSERT OR REPLACE can skip DELETE triggers on the replaced account.
CREATE TRIGGER IF NOT EXISTS app_draft_account_insert AFTER INSERT ON account BEGIN
    UPDATE app_draft SET body = NULL, byte_count = 0, account_id = NULL, operation_id = NULL, version = version + 1
    WHERE account_id = NEW.account_id OR account_id IN (
        SELECT prior_id FROM app_draft_replacement WHERE kind = 'account'
            AND NOT EXISTS (SELECT 1 FROM account WHERE account_id = prior_id)
    );
    DELETE FROM app_draft_replacement WHERE kind = 'account';
END;
CREATE TRIGGER IF NOT EXISTS app_draft_user_remove AFTER UPDATE OF is_del ON user
WHEN NEW.is_del IS NOT 0 BEGIN
    UPDATE app_draft SET body = NULL, byte_count = 0, account_id = NULL, operation_id = NULL, version = version + 1
    WHERE user_id = OLD.user_id AND body IS NOT NULL;
END;
CREATE TRIGGER IF NOT EXISTS app_draft_user_delete AFTER DELETE ON user BEGIN
    DELETE FROM app_draft WHERE user_id = OLD.user_id;
    DELETE FROM app_draft_change WHERE user_id = OLD.user_id;
END;
-- SQLite INSERT OR REPLACE can skip DELETE triggers on the replaced user.
CREATE TRIGGER IF NOT EXISTS app_draft_user_insert AFTER INSERT ON user BEGIN
    DELETE FROM app_draft WHERE user_id = NEW.user_id OR user_id IN (
        SELECT prior_id FROM app_draft_replacement WHERE kind = 'user'
            AND NOT EXISTS (SELECT 1 FROM user WHERE user_id = prior_id)
    );
    DELETE FROM app_draft_change WHERE user_id = NEW.user_id OR user_id IN (
        SELECT prior_id FROM app_draft_replacement WHERE kind = 'user'
            AND NOT EXISTS (SELECT 1 FROM user WHERE user_id = prior_id)
    );
    DELETE FROM app_draft_replacement WHERE kind = 'user';
END;
