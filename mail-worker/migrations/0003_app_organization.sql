-- Apply after 0001_app_v1.sql. Additive and idempotent.
-- Organization state is sparse: a row exists only when the mail is filed
-- outside the inbox or marked important. Folder 'inbox' rows exist only as
-- the carrier of an important flag; unfiled, unimportant mail has no row.
CREATE TABLE IF NOT EXISTS app_mail_organization (
    user_id INTEGER NOT NULL,
    email_id INTEGER NOT NULL,
    folder TEXT NOT NULL DEFAULT 'inbox' CHECK (folder IN ('inbox','archive','spam')),
    important INTEGER NOT NULL DEFAULT 0 CHECK (important IN (0,1)),
    PRIMARY KEY (user_id, email_id)
);

-- Organization changes are sync events in the same transaction as the write.
CREATE TRIGGER IF NOT EXISTS app_org_insert AFTER INSERT ON app_mail_organization BEGIN
 INSERT INTO app_change_log(user_id,message_id) VALUES(NEW.user_id,NEW.email_id);
END;
CREATE TRIGGER IF NOT EXISTS app_org_update AFTER UPDATE ON app_mail_organization BEGIN
 INSERT INTO app_change_log(user_id,message_id) VALUES(NEW.user_id,NEW.email_id);
END;
CREATE TRIGGER IF NOT EXISTS app_org_delete AFTER DELETE ON app_mail_organization BEGIN
 INSERT INTO app_change_log(user_id,message_id) VALUES(OLD.user_id,OLD.email_id);
END;

-- Physical removal and ownership transfer drop organization state entirely.
-- Soft delete (is_del) and undo keep it, so trash/restore preserves filing.
CREATE TRIGGER IF NOT EXISTS app_org_email_delete AFTER DELETE ON email BEGIN
 DELETE FROM app_mail_organization WHERE user_id=OLD.user_id AND email_id=OLD.email_id;
END;
CREATE TRIGGER IF NOT EXISTS app_org_email_transfer AFTER UPDATE OF user_id,account_id ON email
 WHEN OLD.user_id IS NOT NEW.user_id OR OLD.account_id IS NOT NEW.account_id BEGIN
 DELETE FROM app_mail_organization WHERE user_id=OLD.user_id AND email_id=OLD.email_id;
END;
