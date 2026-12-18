// Optional first-user mailbox for the local Android regression. The two
// original messages (IDs 11 and 12) are included in the requested total.
export function mailboxSize(value) {
 if (value === undefined) return;
 if (!['100', '1000', '10000'].includes(value)) {
  throw new Error('CLOUD_MAIL_FIXTURE_MESSAGES must be 100, 1000 or 10000');
 }
 return Number(value);
}

export async function seedMailbox(db, total) {
 // Use one bounded SQL statement instead of retaining thousands of JS rows.
 // Fixed dates put the original two rows last. The marker after character 512
 // distinguishes a full body from the cache summary and the list preview.
 const text = 'A synthetic paragraph for checking the encrypted mailbox cache. '.repeat(10);
 const html = '<p>Longer synthetic HTML for the mailbox cache.</p>'.repeat(160);
 await db.batch([
  db.prepare(`UPDATE email SET create_time = datetime('2025-01-01', printf('+%d seconds', email_id - 10))
              WHERE user_id = 1 AND email_id IN (11,12)`),
  db.prepare(`WITH RECURSIVE messages(n) AS (
                SELECT 3 UNION ALL SELECT n + 1 FROM messages WHERE n < ?
              )
              INSERT INTO email(email_id,user_id,account_id,send_email,name,subject,text,content,
                                recipient,to_email,message_id,unread,create_time)
              SELECT 100 + n, 1, 1, 'sender@outside.invalid', 'Sender', printf('Mailbox %05d', n),
                     ? || printf('End of message %05d', n), CASE WHEN n % 10 = 0 THEN ? ELSE '' END,
                     '[{"address":"user1@example.com","name":""}]', 'user1@example.com',
                     printf('<mailbox-%05d@invalid>', n), 1, datetime('2025-01-01', printf('+%d seconds', n))
              FROM messages`).bind(total, text, html),
 ]);
}
