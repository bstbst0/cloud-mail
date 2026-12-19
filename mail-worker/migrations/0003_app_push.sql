-- Apply after 0001_app_v1.sql and 0002_app_drafts.sql. Additive and idempotent.
-- Stores device push tokens bound to revocable native app sessions.
CREATE TABLE IF NOT EXISTS app_push_token (
    token TEXT PRIMARY KEY,
    session_token TEXT NOT NULL,
    user_id INTEGER NOT NULL,
    platform TEXT NOT NULL CHECK (platform IN ('android')),
    updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS app_push_token_user ON app_push_token(user_id, updated_at);
CREATE INDEX IF NOT EXISTS app_push_token_session ON app_push_token(session_token);

CREATE TRIGGER IF NOT EXISTS app_push_session_delete AFTER DELETE ON app_session BEGIN
    DELETE FROM app_push_token WHERE session_token = OLD.token;
END;
CREATE TRIGGER IF NOT EXISTS app_push_user_revoke AFTER UPDATE OF password, salt, status, is_del ON user
WHEN OLD.password != NEW.password OR OLD.salt != NEW.salt OR NEW.status != 0 OR NEW.is_del != 0 BEGIN
    DELETE FROM app_push_token WHERE user_id = NEW.user_id;
END;
CREATE TRIGGER IF NOT EXISTS app_push_user_delete AFTER DELETE ON user BEGIN
    DELETE FROM app_push_token WHERE user_id = OLD.user_id;
END;
