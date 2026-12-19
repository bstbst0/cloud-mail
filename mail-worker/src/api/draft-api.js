import { bodyLimit } from 'hono/body-limit';
import app from '../hono/hono';
import result from '../model/result';
import userContext from '../security/user-context';
import draftService from '../service/draft-service';

const drafts = '/app/v1/drafts';
const draft = drafts + '/:id';
const uid = c => userContext.getUserId(c);
const limitBody = maxSize => bodyLimit({
    maxSize,
    onError: c => c.json(result.fail('Draft request too large', 413), 413),
});

async function requireAccess(c, next) {
    c.header('Cache-Control', 'private, no-store');
    await draftService.authorize(c, uid(c));
    return next();
}

app.get(drafts, requireAccess, async c => {
    const page = c.req.query('view') === 'active'
        ? await draftService.active(c, uid(c))
        : await draftService.list(c, uid(c), c.req.query());
    return c.json(result.ok(page));
});

app.get(draft, requireAccess, async c => {
    const record = await draftService.get(c, uid(c), c.req.param('id'));
    return c.json(result.ok(record));
});

app.put(draft, requireAccess, limitBody(512 * 1024), async c => {
    const record = await draftService.put(c, uid(c), c.req.param('id'), await c.req.json());
    return c.json(result.ok(record));
});

app.delete(draft, requireAccess, limitBody(1024), async c => {
    const record = await draftService.remove(c, uid(c), c.req.param('id'), await c.req.json());
    return c.json(result.ok(record));
});
