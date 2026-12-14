// Exercises production SQLite point-lookup plans, dialog watermark table/skip logic,
// concurrent batch completion, prioritization, and cold-start preview fast paths.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const ui = fs.readFileSync(path.join(__dirname, '../TMessagesProj/src/main/java/org/telegram/ui/FilteredSearchView.java'), 'utf8');
const storage = fs.readFileSync(path.join(__dirname, '../TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java'), 'utf8');

function methodBody(source, signaturePattern) {
    const start = source.search(signaturePattern);
    assert.ok(start >= 0, 'Missing method: ' + signaturePattern);
    const open = source.indexOf('{', start);
    let depth = 0;
    for (let i = open; i < source.length; i++) {
        if (source[i] === '{') depth++;
        if (source[i] === '}' && --depth === 0) return source.slice(open + 1, i);
    }
    throw new Error('Unclosed method: ' + signaturePattern);
}

// 1. Verify loadGlobalMediaStoredMessagesInternal uses indexed point lookups (never full type=0 scan).
const storedInternal = methodBody(storage, /private void loadGlobalMediaStoredMessagesInternal\(/);
const storedSqlMatch = storedInternal.match(/database\.queryFinalized\(([\s\S]*?)\);/);
assert.ok(storedSqlMatch, 'Missing stored messages query');
const makeStoredSql = new Function('dialogId', 'mids', 'MediaDataController', `return ${storedSqlMatch[1]};`);

const db = new DatabaseSync(':memory:');
db.exec('CREATE TABLE media_v4(mid INTEGER, uid INTEGER, date INTEGER, type INTEGER, data BLOB, PRIMARY KEY(mid, uid, type));');
db.exec('CREATE INDEX uid_mid_type_date_idx_media_v4 ON media_v4(uid, mid, type, date);');
db.exec('CREATE INDEX uid_type_date_mid_idx_media_v4 ON media_v4(uid, type, date DESC, mid DESC);');
db.exec('CREATE INDEX type_date_uid_mid_idx_media_v4 ON media_v4(type, date DESC, uid DESC, mid DESC);');

const insertMedia = db.prepare('INSERT INTO media_v4 VALUES(?, ?, ?, 0, NULL)');
for (let i = 1; i <= 500; i++) {
    insertMedia.run(i, -101, 1700000000 + i);
    insertMedia.run(i, -202, 1700000000 + i);
}
const storedSql = makeStoredSql(-101, '498,499,500', { MEDIA_PHOTOVIDEO: 0 });
const storedPlan = db.prepare('EXPLAIN QUERY PLAN ' + storedSql).all();
assert.ok(storedPlan.some(r => r.detail.includes('uid_mid_type_date_idx_media_v4 (uid=? AND mid=? AND type=?)')),
    'Stored message readback must use indexed (uid, mid, type) point lookup, got: ' + JSON.stringify(storedPlan));
assert.ok(storedPlan.every(r => !r.detail.includes('type_date_uid_mid_idx_media_v4')),
    'Stored message readback must never scan all type=0 rows in media_v4');
assert.deepEqual(db.prepare(storedSql).all().map(r => r.mid).sort((a, b) => a - b), [498, 499, 500]);

// 2. Verify global_media_dialog_watermark schema, upsert, touch, and invalidation.
const stateSchema = storage.match(/database\.executeFast\("(CREATE TABLE IF NOT EXISTS global_media_search_state[^"\n]+)"\)/)[1];
const watermarkSchema = storage.match(/database\.executeFast\("(CREATE TABLE IF NOT EXISTS global_media_dialog_watermark[^"\n]+)"\)/)[1];
const watermarkUpsert = storage.match(/database\.executeFast\("(REPLACE INTO global_media_dialog_watermark[^"\n]+)"\)/)[1];
const watermarkSelect = storage.match(/watermarkCursor = database\.queryFinalized\(([^;]+)\);/)[1];
const touchStateSql = storage.match(/stateStatement = database\.executeFast\("(UPDATE global_media_search_state SET last_head_sync_at[^"\n]+)"\)/)[1];
const touchWatermarkSql = storage.match(/watermarkStatement = database\.executeFast\("(UPDATE global_media_dialog_watermark SET synced_server_time[^"\n]+)"\)/)[1];
const invalidateWatermarkSql = storage.match(/database\.executeFast\("(DELETE FROM global_media_dialog_watermark WHERE uid = )" \+ dialogId\)/)[1];

db.exec(stateSchema);
db.exec(watermarkSchema);
db.prepare('INSERT INTO global_media_search_state VALUES(-101,1,1,50,100,1700000000,1000,0,0,0,0,0)').run();
db.prepare(watermarkUpsert).run(-101, 120, 999, 100, 1700000500);
const makeWatermarkSelect = new Function('ids', `return ${watermarkSelect};`);
const wmRow = db.prepare(makeWatermarkSelect('-101')).get();
assert.deepEqual({ uid: wmRow.uid, top: wmRow.top_message, pts: wmRow.pts, boundary: wmRow.head_boundary_id, serverTime: wmRow.synced_server_time },
    { uid: -101, top: 120, pts: 999, boundary: 100, serverTime: 1700000500 });
db.prepare(touchStateSql).run(2000, -101);
db.prepare(touchWatermarkSql).run(1700001000, -101);
assert.equal(db.prepare('SELECT last_head_sync_at FROM global_media_search_state WHERE uid=-101').get().last_head_sync_at, 2000);
assert.equal(db.prepare('SELECT synced_server_time FROM global_media_dialog_watermark WHERE uid=-101').get().synced_server_time, 1700001000);
db.exec(invalidateWatermarkSql + '-101');
assert.equal(db.prepare(makeWatermarkSelect('-101')).get(), undefined, 'Invalidation must remove dialog watermark');
assert.ok(storage.includes('DELETE FROM global_media_dialog_watermark"'), 'Full cache clear must wipe watermarks');
assert.ok(storage.includes('DELETE FROM global_media_dialog_watermark WHERE uid IN " + ids'), 'Deleted dialogs must wipe watermarks');
db.close();
console.log('PASS: indexed media_v4 point lookups and dialog watermark persistence/invalidation');

// 3. Execute production applyGlobalMediaWatermarkProbeResults logic across all edge cases.
const applyWmBody = methodBody(ui, /private void applyGlobalMediaWatermarkProbeResults\(/)
    .replace(/MessagesController controller = MessagesController\.getInstance\(globalMediaSearchAccount\);/, 'const controller = MessagesController.getInstance();')
    .replace(/long now = System\.currentTimeMillis\(\);/, 'const now = 5000000;')
    .replace(/ArrayList<Long> unchangedDialogIds = new ArrayList<>\(\);/, 'const unchangedDialogIds = [];')
    .replace(/for \(GlobalMediaDialogSearch dialogSearch : candidates\)/, 'for (const dialogSearch of candidates)')
    .replace(/MessagesStorage\.GlobalMediaSearchProgress progress = dialogSearch\.progress;/, 'const progress = dialogSearch.progress;')
    .replace(/boolean unchanged = false;/, 'let unchanged = false;')
    .replace(/Integer (serverTop|serverPts) =/g, 'const $1 =')
    .replace(/int pts =/g, 'const pts =')
    .replace(/TLRPC\.Dialog localDialog =/g, 'const localDialog =')
    .replace(/unchangedDialogIds\.isEmpty\(\)/g, '(unchangedDialogIds.length === 0)')
    .replace(/unchangedDialogIds\.add\(/g, 'unchangedDialogIds.push(');

const runWatermarkApply = new Function('candidates', 'serverTops', 'serverPtsMap', 'localDialogs', 'reachedTimeCutoff', 'cutoffServerTime', 'probeServerTime', `
    const generation = 1, requestIndex = 1, globalMediaSearchGeneration = 1, globalMediaSearchAccount = 0;
    const GLOBAL_MEDIA_WATERMARK_SAFETY_MARGIN_SEC = 600;
    const globalMediaServerDialogTopMessages = serverTops;
    const globalMediaServerDialogPts = serverPtsMap;
    const globalMediaHeadCompletedDialogs = new Set();
    const touched = [];
    let launched = false;
    const MessagesController = { getInstance: () => ({ dialogs_dict: localDialogs }) };
    const MessagesStorage = { getInstance: () => ({ touchGlobalMediaHeadSyncTime: (ids, now, st) => touched.push({ ids, now, st }) }) };
    function updateGlobalMediaSyncLabel() {}
    function launchGlobalMediaHeadRefreshBatch() { launched = true; }
    (() => { ${applyWmBody} })();
    return {
        skipped: candidates.filter(c => !c.refreshHead).map(c => c.dialogId),
        stillNeedRefresh: candidates.filter(c => c.refreshHead).map(c => c.dialogId),
        completed: [...globalMediaHeadCompletedDialogs],
        touched,
        launched
    };
`);

function wmCandidate(dialogId, headTopMessageId, headPts = 0, headSyncedServerTime = 10000) {
    return {
        dialogId,
        refreshHead: true,
        progress: {
            initialized: true,
            catchingUp: false,
            headTopMessageId,
            headPts,
            headSyncedServerTime,
            lastHeadSyncAt: 1000
        }
    };
}

const candidates = [
    wmCandidate(1, 500, 10),   // seen, exact match -> skip
    wmCandidate(2, 500, 10),   // seen, new message (501) -> refresh
    wmCandidate(3, 500, 10),   // seen, deleted top message (499) -> refresh
    wmCandidate(4, 500, 10),   // seen, same top_message but channel pts changed (11) -> refresh
    wmCandidate(5, 500, 0),    // unseen, non-pinned, old local date < 9400, matching top -> skip on cutoff
    wmCandidate(6, 500, 0),    // unseen, pinned -> NEVER skip on cutoff
    wmCandidate(7, 500, 0),    // unseen, non-pinned, recent local date >= 9400 -> NEVER skip
];
const serverTops = new Map([[1, 500], [2, 501], [3, 499], [4, 500]]);
const serverPtsMap = new Map([[1, 10], [2, 10], [3, 10], [4, 11]]);
const localDialogs = new Map([
    [5, { pinned: false, top_message: 500, pts: 0, last_message_date: 8000 }],
    [6, { pinned: true, top_message: 500, pts: 0, last_message_date: 8000 }],
    [7, { pinned: false, top_message: 500, pts: 0, last_message_date: 9500 }],
]);
const wmRes = runWatermarkApply(candidates, serverTops, serverPtsMap, localDialogs, true, 10000, 12000);
assert.deepEqual(wmRes.skipped, [1, 5], 'Only server-confirmed or safely cutoff-confirmed unchanged chats may skip');
assert.deepEqual(wmRes.stillNeedRefresh, [2, 3, 4, 6, 7]);
assert.deepEqual(wmRes.completed, [1, 5]);
assert.equal(wmRes.touched.length, 1);
assert.deepEqual(wmRes.touched[0].ids, [1, 5]);
assert.equal(wmRes.launched, true);

// Without time cutoff, unseen dialog #5 must NOT be skipped.
const wmNoCutoff = runWatermarkApply([wmCandidate(5, 500, 0)], new Map(), new Map(), localDialogs, false, 10000, 12000);
assert.deepEqual(wmNoCutoff.skipped, [], 'Unseen dialog must not skip when probe did not reach time cutoff');
console.log('PASS: watermark probe skip logic (exact match, new/deleted msg, pts change, pinned, cutoff guard)');

// 4. Verify Phase 2 multi-dialog batching when targetDate > 0 and concurrent finishGlobalMediaNetworkPage.
const batchBody = methodBody(ui, /private void startGlobalMediaDialogBatch\(/)
    .replace(/new ArrayList<[^>]*>\(\)/g, '[]')
    .replace(/for \(GlobalMediaDialogSearch dialogSearch : globalMediaDialogSearches\)/g, 'for (const dialogSearch of globalMediaDialogSearches)')
    .replace(/int newestFloor/g, 'let newestFloor')
    .replace(/int targetDate/g, 'const targetDate')
    .replace(/globalMediaDialogBatch\.isEmpty\(\)/g, '(globalMediaDialogBatch.length === 0)')
    .replace(/globalMediaDialogBatch\.add\(/g, 'globalMediaDialogBatch.push(');
const runBatch = new Function('globalMediaDialogSearches', 'targetDate', `
    const generation = 1, requestIndex = 1, globalMediaSearchGeneration = 1;
    let globalMediaDialogBatch = null, globalMediaRequestsInFlight = 0;
    let globalMediaBatchCursor = 0, globalMediaBatchCompleted = 0, isLoading = false;
    let globalMediaCoverageWaiting = true;
    const globalMediaPageRequestInFlight = false, globalMediaPendingPage = null;
    const globalMediaHistoryPagesRemaining = 200;
    function getGlobalMediaCoverageTargetDate() { return targetDate; }
    function showGlobalMediaSyncProgress() {}
    function dispatchGlobalMediaDialogSearches() {}
    function flushGlobalMediaCacheDirty() {}
    function updateGlobalMediaSyncLabel() {}
    (() => { ${batchBody} })();
    return globalMediaDialogBatch ? globalMediaDialogBatch.map(p => p.dialogId) : [];
`);
const p = (id, floor) => ({ dialogId: id, progress: { initialized: true, catchingUp: false, historyEndReached: false, headFloorDate: floor } });
assert.deepEqual(runBatch([p(1, 500), p(2, 400), p(3, 300), p(4, 100)], 250), [1, 2, 3],
    'Phase 2 with targetDate > 0 must batch all uncovered peers for concurrent execution');
assert.deepEqual(runBatch([p(1, 500), p(2, 400), p(3, 100)], 0), [1],
    'Phase 2 with targetDate == 0 still focuses on the newest frontier');

const finishBody = methodBody(ui, /private void finishGlobalMediaNetworkPage\(/);
const runConcurrentFinish = new Function(`
    let globalMediaRequestsInFlight = 3, globalMediaBatchCompleted = 0;
    let globalMediaDialogBatch = { size: () => 3 };
    const events = [];
    function showGlobalMediaSyncProgress() {}
    function updateGlobalMediaSyncLabel() {}
    function updateGlobalMediaTotalCount() {}
    function dispatchGlobalMediaDialogSearches() { events.push('dispatch'); }
    function onGlobalMediaSyncRoundFinished(g, ok) { events.push(ok ? 'done' : 'fail'); }
    function finishGlobalMediaNetworkPage(generation, success) { ${finishBody} }
    finishGlobalMediaNetworkPage(1, true);
    finishGlobalMediaNetworkPage(1, true);
    finishGlobalMediaNetworkPage(1, true);
    return { inFlight: globalMediaRequestsInFlight, completed: globalMediaBatchCompleted, batchNull: globalMediaDialogBatch === null, events };
`);
assert.deepEqual(runConcurrentFinish(), {
    inFlight: 0,
    completed: 3,
    batchNull: true,
    events: ['dispatch', 'dispatch', 'done']
}, 'Concurrent batch must finish only when all in-flight slots drain to zero');

// 5. Verify onGlobalMediaProgressReady starts batch when dialogsReady && !globalMediaSnapshotActive.
const readyBody = methodBody(ui, /private void onGlobalMediaProgressReady\(/).replace(/boolean dialogsReady/g, 'const dialogsReady');
const runReady = new Function('cached', 'dialogsReady', 'visible', `
    let globalMediaProgressLoaded = false, globalMediaFailurePaused = true;
    let globalMediaSnapshotActive = cached, globalMediaSearchAccount = 0, globalMediaSearchFolder = 0;
    const rawMessages = { isEmpty: () => !visible }, calls = [], generation = 1;
    const MessagesController = { getInstance: () => ({ isServerDialogsEndReached: () => dialogsReady }) };
    function refreshGlobalMediaSnapshotBounds() {}
    function requestGlobalMediaDatabasePage() { calls.push('cache'); }
    function startGlobalMediaHeadRefresh() { calls.push('refresh'); }
    function continueGlobalMediaSearch() { calls.push('discover'); }
    function startGlobalMediaDialogBatch() { calls.push('batch'); }
    (() => { ${readyBody} })();
    return calls;
`);
assert.deepEqual(runReady(false, true, false), ['cache', 'batch'],
    'Initial sync must start even when dialogs were already loaded before opening media tab');

// 6. Verify acceleration constants, preview batching, video preview fast path, and flood-wait retry queue.
assert.ok(ui.includes('GLOBAL_MEDIA_PAGE_SIZE = 50;'));
assert.ok(ui.includes('GLOBAL_MEDIA_PREVIEW_LIMIT = 100;'));
assert.ok(ui.includes('GLOBAL_MEDIA_MAX_CONCURRENT_REQUESTS = 5;'));
assert.ok(ui.includes('new TLRPC.TL_inputMessagesFilterVideo()'));
assert.ok(ui.includes('storage.putGlobalMediaPreviewBatch(batchMessages'));
assert.ok(ui.includes('globalMediaRetryQueue.addFirst(dialogSearch)'));
assert.ok(ui.includes('batchToken != globalMediaBatchToken'));
assert.ok(ui.includes('globalMediaHistoryPagesRemaining - globalMediaHistoryPagesInFlight <= 0'));
assert.ok(ui.includes('getGlobalMediaReadableDialogIds()'));

// 7. Verify startup/update-sync background prewarm controller and foreground handoff.
const prewarm = fs.readFileSync(path.join(__dirname, '../TMessagesProj/src/main/java/tw/nekomimi/nekogram/helpers/GlobalMediaSyncController.java'), 'utf8');
const controller = fs.readFileSync(path.join(__dirname, '../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java'), 'utf8');
assert.ok(controller.includes('GlobalMediaSyncController.getInstance(currentAccount).schedulePrewarm()'),
    'MessagesController must trigger prewarm after getDifference completes');
assert.ok(ui.includes('GlobalMediaSyncController.getInstance(currentAccount).setForegroundActive(true)'),
    'FilteredSearchView must cancel background prewarm when opening global media');
assert.ok(ui.includes('GlobalMediaSyncController.getInstance(globalMediaSearchAccount).setForegroundActive(false)'),
    'FilteredSearchView must release foreground lock on detach/reset');
assert.ok(prewarm.includes('PREWARM_COOLDOWN_MS') && prewarm.includes('ApplicationLoader.mainInterfacePaused'),
    'Prewarm must respect cooldown and pause in background');
assert.ok(prewarm.includes('putGlobalMediaPreviewBatch') && prewarm.includes('touchGlobalMediaHeadSyncTime'),
    'Prewarm must warm preview cache and skip unchanged dialogs via watermarks');
console.log('PASS: concurrent pipelining, Phase 2 multi-dialog batching, no-deadlock startup, preview batching, flood-wait retry and startup prewarm');
