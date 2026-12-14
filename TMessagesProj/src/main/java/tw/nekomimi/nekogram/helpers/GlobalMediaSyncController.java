package tw.nekomimi.nekogram.helpers;

import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * Background pre-warmer for the global media library.
 * Triggered right after Telegram's startup / foreground update sync (getDifference)
 * completes, so that when the user later opens the global media tab, recent media
 * and per-dialog head checkpoints are already fresh in SQLite.
 */
public class GlobalMediaSyncController {

    private static final long PREWARM_START_DELAY_MS = 1500;
    private static final long PREWARM_COOLDOWN_MS = 2 * 60 * 1000L;
    private static final long HEAD_STALENESS_MS = 5 * 60 * 1000L;
    private static final int PAGE_SIZE = 50;
    private static final int PREVIEW_LIMIT = 100;
    private static final int MAX_CONCURRENT_REQUESTS = 3;
    private static final long DISPATCH_INTERVAL_MS = 100;
    private static final int WATERMARK_MAX_PAGES = 10;
    private static final int WATERMARK_SAFETY_MARGIN_SEC = 600;
    private static final int MAX_HEAD_PAGES_PER_PREWARM = 60;

    private static final GlobalMediaSyncController[] instances = new GlobalMediaSyncController[UserConfig.MAX_ACCOUNT_COUNT];

    public static GlobalMediaSyncController getInstance(int account) {
        if (account < 0 || account >= instances.length) {
            account = UserConfig.selectedAccount;
        }
        GlobalMediaSyncController instance = instances[account];
        if (instance == null) {
            synchronized (GlobalMediaSyncController.class) {
                instance = instances[account];
                if (instance == null) {
                    instance = new GlobalMediaSyncController(account);
                    instances[account] = instance;
                }
            }
        }
        return instance;
    }

    private static class DialogTask {
        final long dialogId;
        final TLRPC.InputPeer peer;
        MessagesStorage.GlobalMediaSearchProgress progress;
        boolean refreshHead;
        int pendingWatermarkTopMessage;
        int pendingWatermarkPts;
        int pendingWatermarkServerTime;

        DialogTask(long dialogId, TLRPC.InputPeer peer) {
            this.dialogId = dialogId;
            this.peer = peer;
        }
    }

    private final int currentAccount;
    private boolean running;
    private boolean foregroundActive;
    private int sessionToken;
    private long lastPrewarmStartedAt;
    private Runnable startRunnable;
    private Runnable dispatchRunnable;

    private final ArrayList<Integer> activeRequestIds = new ArrayList<>();
    private final ArrayDeque<DialogTask> taskQueue = new ArrayDeque<>();
    private final HashMap<Long, Integer> serverTopMessages = new HashMap<>();
    private final HashMap<Long, Integer> serverPts = new HashMap<>();
    private int requestsInFlight;
    private int pagesCompletedThisRun;
    private int concurrencyLimit = MAX_CONCURRENT_REQUESTS;
    private long dispatchIntervalMs = DISPATCH_INTERVAL_MS;
    private long rateLimitUntil;
    private long lastRequestTime;

    private GlobalMediaSyncController(int account) {
        this.currentAccount = account;
    }

    public void setForegroundActive(boolean active) {
        AndroidUtilities.runOnUIThread(() -> {
            foregroundActive = active;
            if (active) {
                cancelPrewarmInternal();
            }
        });
    }

    public void cancelPrewarm() {
        AndroidUtilities.runOnUIThread(this::cancelPrewarmInternal);
    }

    public void schedulePrewarm() {
        AndroidUtilities.runOnUIThread(() -> {
            if (foregroundActive || running || ApplicationLoader.mainInterfacePaused) {
                return;
            }
            if (currentAccount != UserConfig.selectedAccount
                    || !UserConfig.getInstance(currentAccount).isClientActivated()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (lastPrewarmStartedAt > 0 && now - lastPrewarmStartedAt < PREWARM_COOLDOWN_MS) {
                return;
            }
            if (startRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(startRunnable);
            }
            startRunnable = () -> {
                startRunnable = null;
                startPrewarmInternal();
            };
            AndroidUtilities.runOnUIThread(startRunnable, PREWARM_START_DELAY_MS);
        });
    }

    private void cancelPrewarmInternal() {
        sessionToken++;
        running = false;
        if (startRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(startRunnable);
            startRunnable = null;
        }
        if (dispatchRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(dispatchRunnable);
            dispatchRunnable = null;
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        for (int i = 0; i < activeRequestIds.size(); i++) {
            cm.cancelRequest(activeRequestIds.get(i), true);
        }
        activeRequestIds.clear();
        taskQueue.clear();
        serverTopMessages.clear();
        serverPts.clear();
        requestsInFlight = 0;
        pagesCompletedThisRun = 0;
    }

    private void startPrewarmInternal() {
        if (foregroundActive || running || ApplicationLoader.mainInterfacePaused) {
            return;
        }
        if (currentAccount != UserConfig.selectedAccount
                || !UserConfig.getInstance(currentAccount).isClientActivated()) {
            return;
        }
        running = true;
        lastPrewarmStartedAt = SystemClock.elapsedRealtime();
        final int token = ++sessionToken;
        requestsInFlight = 0;
        pagesCompletedThisRun = 0;
        concurrencyLimit = MAX_CONCURRENT_REQUESTS;
        dispatchIntervalMs = DISPATCH_INTERVAL_MS;
        rateLimitUntil = 0;
        taskQueue.clear();
        serverTopMessages.clear();
        serverPts.clear();

        MessagesStorage.getInstance(currentAccount).loadGlobalMediaCachedDialogs(0, cached -> {
            if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
                finishPrewarm(token);
                return;
            }
            if (cached == null || cached.dialogIds.isEmpty()) {
                finishPrewarm(token);
                return;
            }
            MessagesController controller = MessagesController.getInstance(currentAccount);
            controller.putUsers(cached.users, true);
            controller.putChats(cached.chats, true);
            ArrayList<DialogTask> tasks = new ArrayList<>();
            ArrayList<Long> idsToLoad = new ArrayList<>();
            HashSet<Long> seen = new HashSet<>();
            for (Long dialogId : cached.dialogIds) {
                if (dialogId == null || dialogId == 0 || !seen.add(dialogId)) continue;
                TLRPC.InputPeer peer = controller.getInputPeer(dialogId);
                if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) continue;
                tasks.add(new DialogTask(dialogId, peer));
                idsToLoad.add(dialogId);
            }
            if (tasks.isEmpty()) {
                finishPrewarm(token);
                return;
            }
            MessagesStorage.getInstance(currentAccount).loadGlobalMediaSearchProgress(idsToLoad, states -> {
                if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
                    finishPrewarm(token);
                    return;
                }
                long now = System.currentTimeMillis();
                ArrayList<DialogTask> watermarkCandidates = new ArrayList<>();
                ArrayList<DialogTask> staleTasks = new ArrayList<>();
                for (DialogTask task : tasks) {
                    MessagesStorage.GlobalMediaSearchProgress loaded = states != null ? states.get(task.dialogId) : null;
                    task.progress = loaded != null ? loaded : new MessagesStorage.GlobalMediaSearchProgress();
                    boolean headIsStale = !task.progress.initialized || task.progress.lastHeadSyncAt <= 0
                            || now < task.progress.lastHeadSyncAt
                            || now - task.progress.lastHeadSyncAt >= HEAD_STALENESS_MS;
                    if (!task.progress.initialized || task.progress.catchingUp) {
                        staleTasks.add(task);
                    } else if (headIsStale) {
                        task.refreshHead = true;
                        staleTasks.add(task);
                        if (task.progress.headTopMessageId > 0) {
                            watermarkCandidates.add(task);
                        }
                    }
                }
                if (staleTasks.isEmpty()) {
                    finishPrewarm(token);
                    return;
                }
                // Warm the latest 100 global media items into media_v4 in parallel.
                requestPreviewBatch(token);
                if (watermarkCandidates.size() >= 4) {
                    probeWatermarks(token, staleTasks, watermarkCandidates);
                } else {
                    enqueueStaleTasks(token, staleTasks);
                }
            });
        });
    }

    private void requestPreviewBatch(int token) {
        TLRPC.TL_messages_searchGlobal request = new TLRPC.TL_messages_searchGlobal();
        request.q = "";
        request.limit = PREVIEW_LIMIT;
        request.filter = new TLRPC.TL_inputMessagesFilterPhotoVideo();
        request.community = MessagesController.getInstance(currentAccount).getInputChannel(0);
        request.offset_peer = new TLRPC.TL_inputPeerEmpty();
        request.flags |= 1;
        request.folder_id = 0;
        final int[] reqHolder = new int[]{-1};
        int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (reqHolder[0] >= 0) {
                activeRequestIds.remove((Integer) reqHolder[0]);
            }
            if (token != sessionToken || foregroundActive || error != null || !(response instanceof TLRPC.messages_Messages)) {
                return;
            }
            TLRPC.messages_Messages result = (TLRPC.messages_Messages) response;
            MessagesController controller = MessagesController.getInstance(currentAccount);
            controller.putUsers(result.users, false);
            controller.putChats(result.chats, false);
            MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
            storage.putUsersAndChats(result.users, result.chats, true, true);
            HashMap<Long, ArrayList<TLRPC.Message>> byDialog = new HashMap<>();
            for (TLRPC.Message message : result.messages) {
                if (message == null || message.id <= 0) continue;
                long dialogId = MessageObject.getPeerId(message.peer_id);
                if (dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) continue;
                message.dialog_id = dialogId;
                byDialog.computeIfAbsent(dialogId, ignored -> new ArrayList<>()).add(message);
            }
            ArrayList<Long> peers = new ArrayList<>(byDialog.keySet());
            storage.rememberGlobalMediaPreviewPeers(0, peers);
            ArrayList<TLRPC.Message> batchMessages = new ArrayList<>(result.messages.size());
            for (Long dialogId : peers) {
                ArrayList<TLRPC.Message> peerMessages = byDialog.get(dialogId);
                controller.removeDeletedMessagesFromArray(dialogId, peerMessages);
                batchMessages.addAll(peerMessages);
            }
            if (!batchMessages.isEmpty()) {
                storage.putGlobalMediaPreviewBatch(batchMessages, null);
            }
        }));
        reqHolder[0] = reqId;
        activeRequestIds.add(reqId);
    }

    private void probeWatermarks(int token, ArrayList<DialogTask> staleTasks, ArrayList<DialogTask> candidates) {
        int minSyncServerTime = Integer.MAX_VALUE;
        for (DialogTask task : candidates) {
            if (task.progress.headSyncedServerTime <= 0) {
                minSyncServerTime = 0;
                break;
            }
            minSyncServerTime = Math.min(minSyncServerTime, task.progress.headSyncedServerTime);
        }
        int cutoffServerTime = minSyncServerTime == Integer.MAX_VALUE ? 0 : minSyncServerTime;
        int probeServerTime = ConnectionsManager.getInstance(currentAccount).getCurrentTime();
        HashSet<Long> remaining = new HashSet<>(candidates.size());
        for (DialogTask task : candidates) {
            remaining.add(task.dialogId);
        }
        probeWatermarksPage(token, staleTasks, candidates, remaining, cutoffServerTime, probeServerTime,
                0, 0, new TLRPC.TL_inputPeerEmpty(), 0L, 0);
    }

    private void probeWatermarksPage(int token, ArrayList<DialogTask> staleTasks, ArrayList<DialogTask> candidates,
                                     HashSet<Long> remaining, int cutoffServerTime, int probeServerTime,
                                     int offsetDate, int offsetId, TLRPC.InputPeer offsetPeer,
                                     long prevOffsetDialogId, int pageCount) {
        if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
            finishPrewarm(token);
            return;
        }
        TLRPC.TL_messages_getDialogs request = new TLRPC.TL_messages_getDialogs();
        request.limit = 100;
        request.exclude_pinned = false;
        request.flags |= 2;
        request.folder_id = 0;
        request.offset_date = offsetDate;
        request.offset_id = offsetId;
        request.offset_peer = offsetPeer != null ? offsetPeer : new TLRPC.TL_inputPeerEmpty();
        final int[] reqHolder = new int[]{-1};
        int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (reqHolder[0] >= 0) {
                activeRequestIds.remove((Integer) reqHolder[0]);
            }
            if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
                finishPrewarm(token);
                return;
            }
            if (error != null || !(response instanceof TLRPC.messages_Dialogs)) {
                enqueueStaleTasks(token, staleTasks);
                return;
            }
            TLRPC.messages_Dialogs result = (TLRPC.messages_Dialogs) response;
            MessagesController controller = MessagesController.getInstance(currentAccount);
            controller.putUsers(result.users, false);
            controller.putChats(result.chats, false);
            HashMap<Long, Integer> messageDates = new HashMap<>();
            for (TLRPC.Message message : result.messages) {
                if (message == null || message.peer_id == null) continue;
                long did = MessageObject.getPeerId(message.peer_id);
                if (did == 0) continue;
                Integer existing = messageDates.get(did);
                if (existing == null || message.date > existing) {
                    messageDates.put(did, message.date);
                }
            }
            int oldestNonPinnedDate = Integer.MAX_VALUE;
            TLRPC.Dialog lastDialog = null;
            long lastDialogId = 0;
            int lastDialogDate = 0;
            int realDialogsInPage = 0;
            for (TLRPC.Dialog dialog : result.dialogs) {
                if (!(dialog instanceof TLRPC.TL_dialog) || dialog.peer == null) continue;
                long did = DialogObject.getPeerDialogId(dialog.peer);
                if (did == 0) continue;
                realDialogsInPage++;
                serverTopMessages.put(did, dialog.top_message);
                serverPts.put(did, dialog.pts);
                remaining.remove(did);
                Integer msgDate = messageDates.get(did);
                int date = msgDate != null ? msgDate : 0;
                if (!dialog.pinned && date > 0) {
                    oldestNonPinnedDate = Math.min(oldestNonPinnedDate, date);
                }
                lastDialog = dialog;
                lastDialogId = did;
                lastDialogDate = date;
            }
            boolean reachedTimeCutoff = cutoffServerTime > 0
                    && oldestNonPinnedDate != Integer.MAX_VALUE
                    && oldestNonPinnedDate < cutoffServerTime - WATERMARK_SAFETY_MARGIN_SEC;
            boolean reachedEnd = (result instanceof TLRPC.TL_messages_dialogs)
                    || result.dialogs.isEmpty() || realDialogsInPage < 100;
            int nextPageCount = pageCount + 1;
            if (remaining.isEmpty() || reachedTimeCutoff || reachedEnd
                    || nextPageCount >= WATERMARK_MAX_PAGES || lastDialog == null || lastDialogDate <= 0) {
                applyWatermarkResults(token, staleTasks, candidates, reachedTimeCutoff, cutoffServerTime, probeServerTime);
                return;
            }
            TLRPC.InputPeer nextOffsetPeer = controller.getInputPeer(lastDialogId);
            if (nextOffsetPeer == null || nextOffsetPeer instanceof TLRPC.TL_inputPeerEmpty
                    || (lastDialogDate == offsetDate && lastDialog.top_message == offsetId && lastDialogId == prevOffsetDialogId)) {
                applyWatermarkResults(token, staleTasks, candidates, false, cutoffServerTime, probeServerTime);
                return;
            }
            probeWatermarksPage(token, staleTasks, candidates, remaining, cutoffServerTime, probeServerTime,
                    lastDialogDate, lastDialog.top_message, nextOffsetPeer, lastDialogId, nextPageCount);
        }));
        reqHolder[0] = reqId;
        activeRequestIds.add(reqId);
    }

    private void applyWatermarkResults(int token, ArrayList<DialogTask> staleTasks, ArrayList<DialogTask> candidates,
                                       boolean reachedTimeCutoff, int cutoffServerTime, int probeServerTime) {
        if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
            finishPrewarm(token);
            return;
        }
        MessagesController controller = MessagesController.getInstance(currentAccount);
        long now = System.currentTimeMillis();
        ArrayList<Long> unchangedDialogIds = new ArrayList<>();
        for (DialogTask task : candidates) {
            MessagesStorage.GlobalMediaSearchProgress progress = task.progress;
            if (!task.refreshHead || !progress.initialized || progress.catchingUp || progress.headTopMessageId <= 0) {
                continue;
            }
            boolean unchanged = false;
            Integer serverTop = serverTopMessages.get(task.dialogId);
            if (serverTop != null) {
                Integer pts = serverPts.get(task.dialogId);
                int ptsVal = pts != null ? pts : 0;
                unchanged = serverTop > 0 && serverTop == progress.headTopMessageId
                        && (progress.headPts == 0 || ptsVal == progress.headPts);
            } else if (reachedTimeCutoff && cutoffServerTime > 0) {
                TLRPC.Dialog localDialog = controller.dialogs_dict.get(task.dialogId);
                unchanged = localDialog != null && !localDialog.pinned
                        && localDialog.top_message == progress.headTopMessageId
                        && (progress.headPts == 0 || localDialog.pts == progress.headPts)
                        && (localDialog.last_message_date == 0
                        || localDialog.last_message_date < cutoffServerTime - WATERMARK_SAFETY_MARGIN_SEC);
            }
            if (unchanged) {
                task.refreshHead = false;
                unchangedDialogIds.add(task.dialogId);
            }
        }
        if (!unchangedDialogIds.isEmpty()) {
            MessagesStorage.getInstance(currentAccount)
                    .touchGlobalMediaHeadSyncTime(unchangedDialogIds, now, probeServerTime);
        }
        enqueueStaleTasks(token, staleTasks);
    }

    private void enqueueStaleTasks(int token, ArrayList<DialogTask> staleTasks) {
        if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
            finishPrewarm(token);
            return;
        }
        MessagesController controller = MessagesController.getInstance(currentAccount);
        ArrayList<DialogTask> toRun = new ArrayList<>();
        for (DialogTask task : staleTasks) {
            MessagesStorage.GlobalMediaSearchProgress progress = task.progress;
            if (task.refreshHead && progress.initialized && !progress.catchingUp) {
                progress.catchingUp = true;
                progress.catchupOffsetId = 0;
                progress.catchupBoundaryId = progress.headBoundaryId;
                progress.pendingHeadBoundaryId = 0;
                task.refreshHead = false;
                toRun.add(task);
            } else if (!progress.initialized || progress.catchingUp) {
                toRun.add(task);
            }
        }
        if (toRun.isEmpty()) {
            finishPrewarm(token);
            return;
        }
        toRun.sort((left, right) -> {
            TLRPC.Dialog l = controller.dialogs_dict.get(left.dialogId);
            TLRPC.Dialog r = controller.dialogs_dict.get(right.dialogId);
            int lDate = l != null ? l.last_message_date : 0;
            int rDate = r != null ? r.last_message_date : 0;
            return Integer.compare(rDate, lDate);
        });
        taskQueue.clear();
        taskQueue.addAll(toRun);
        dispatchNext(token);
    }

    private void dispatchNext(int token) {
        if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
            finishPrewarm(token);
            return;
        }
        while (requestsInFlight < concurrencyLimit
                && !taskQueue.isEmpty()
                && pagesCompletedThisRun + requestsInFlight < MAX_HEAD_PAGES_PER_PREWARM) {
            long now = SystemClock.elapsedRealtime();
            long nextAt = Math.max(rateLimitUntil,
                    lastRequestTime == 0 ? 0 : lastRequestTime + dispatchIntervalMs);
            long delay = nextAt - now;
            if (delay > 0) {
                if (dispatchRunnable == null) {
                    dispatchRunnable = () -> {
                        dispatchRunnable = null;
                        dispatchNext(token);
                    };
                    AndroidUtilities.runOnUIThread(dispatchRunnable, delay);
                }
                return;
            }
            DialogTask task = taskQueue.pollFirst();
            if (task == null) {
                break;
            }
            sendDialogHeadRequest(token, task, now);
        }
        if (requestsInFlight == 0 && (taskQueue.isEmpty() || pagesCompletedThisRun >= MAX_HEAD_PAGES_PER_PREWARM)) {
            finishPrewarm(token);
        }
    }

    private void sendDialogHeadRequest(int token, DialogTask task, long now) {
        MessagesController controller = MessagesController.getInstance(currentAccount);
        TLRPC.TL_messages_search request = new TLRPC.TL_messages_search();
        request.peer = controller.getInputPeer(task.dialogId);
        if (request.peer == null || request.peer instanceof TLRPC.TL_inputPeerEmpty) {
            request.peer = task.peer;
        }
        request.q = "";
        request.filter = new TLRPC.TL_inputMessagesFilterPhotoVideo();
        request.limit = PAGE_SIZE;
        final MessagesStorage.GlobalMediaSearchProgress before = copyProgress(task.progress);
        request.offset_id = before.catchupOffsetId;

        if (request.offset_id == 0) {
            Integer serverTop = serverTopMessages.get(task.dialogId);
            Integer pts = serverPts.get(task.dialogId);
            TLRPC.Dialog localDialog = controller.dialogs_dict.get(task.dialogId);
            task.pendingWatermarkTopMessage = serverTop != null && serverTop > 0 ? serverTop
                    : (localDialog != null ? localDialog.top_message : 0);
            task.pendingWatermarkPts = serverTop != null && serverTop > 0 ? (pts != null ? pts : 0)
                    : (localDialog != null ? localDialog.pts : 0);
            task.pendingWatermarkServerTime = ConnectionsManager.getInstance(currentAccount).getCurrentTime();
        }

        lastRequestTime = now;
        requestsInFlight++;
        final int[] reqHolder = new int[]{-1};
        int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (reqHolder[0] >= 0) {
                activeRequestIds.remove((Integer) reqHolder[0]);
            }
            if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
                finishPrewarm(token);
                return;
            }
            if (error == null && response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages result = (TLRPC.messages_Messages) response;
                boolean pageEndReached = result.messages.isEmpty()
                        || (!result.inexact && result.messages.size() < PAGE_SIZE);
                int oldestMessageId = Integer.MAX_VALUE;
                int newestMessageId = 0;
                int oldestDate = Integer.MAX_VALUE;
                for (TLRPC.Message message : result.messages) {
                    if (message.id <= 0 || message.date <= 0) {
                        onTaskDone(token);
                        return;
                    }
                    if (message.id < oldestMessageId) {
                        oldestMessageId = message.id;
                    }
                    newestMessageId = Math.max(newestMessageId, message.id);
                    oldestDate = Math.min(oldestDate, message.date);
                    message.dialog_id = task.dialogId;
                }
                if (result.messages.isEmpty()) {
                    oldestMessageId = 0;
                    oldestDate = 0;
                } else if (request.offset_id > 0 && oldestMessageId >= request.offset_id) {
                    onTaskDone(token);
                    return;
                }
                MessagesStorage.GlobalMediaSearchProgress after = copyProgress(before);
                if (request.offset_id == 0) {
                    after.pendingHeadBoundaryId = newestMessageId;
                }
                boolean initialHeadScan = !before.initialized;
                boolean catchupComplete = initialHeadScan || pageEndReached
                        || oldestMessageId <= before.catchupBoundaryId;
                if (catchupComplete) {
                    after.initialized = true;
                    after.headBoundaryId = after.pendingHeadBoundaryId;
                    after.lastHeadSyncAt = System.currentTimeMillis();
                    after.catchingUp = false;
                    after.catchupOffsetId = 0;
                    after.catchupBoundaryId = 0;
                    after.pendingHeadBoundaryId = 0;
                    if (task.pendingWatermarkTopMessage > 0
                            && after.headBoundaryId <= task.pendingWatermarkTopMessage) {
                        after.headTopMessageId = task.pendingWatermarkTopMessage;
                        after.headPts = task.pendingWatermarkPts;
                        after.headSyncedServerTime = task.pendingWatermarkServerTime;
                    } else {
                        after.headTopMessageId = 0;
                        after.headPts = 0;
                        after.headSyncedServerTime = 0;
                    }
                    if (initialHeadScan) {
                        after.historyOffsetId = oldestMessageId;
                        after.headFloorDate = oldestDate;
                        after.historyEndReached = pageEndReached;
                    } else if (pageEndReached) {
                        after.historyEndReached = true;
                    }
                } else {
                    after.catchingUp = true;
                    after.catchupOffsetId = oldestMessageId;
                    after.headTopMessageId = 0;
                    after.headPts = 0;
                    after.headSyncedServerTime = 0;
                }
                controller.putUsers(result.users, false);
                controller.putChats(result.chats, false);
                controller.removeDeletedMessagesFromArray(task.dialogId, result.messages);
                MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
                storage.putUsersAndChats(result.users, result.chats, true, true);
                storage.putGlobalMediaSearchMessagesWithCount(result.messages, task.dialogId, after, (stored, inserted) -> {
                    if (token != sessionToken || foregroundActive || ApplicationLoader.mainInterfacePaused) {
                        finishPrewarm(token);
                        return;
                    }
                    if (stored) {
                        task.progress = after;
                        pagesCompletedThisRun++;
                        if (after.catchingUp) {
                            taskQueue.addLast(task);
                        }
                    }
                    onTaskDone(token);
                });
            } else {
                if (error != null && error.text != null
                        && (error.text.startsWith("FLOOD_WAIT_") || error.text.startsWith("FLOOD_PREMIUM_WAIT_"))) {
                    try {
                        int waitSeconds = Integer.parseInt(error.text.substring(error.text.lastIndexOf('_') + 1));
                        long retryAt = SystemClock.elapsedRealtime() + Math.max(1, waitSeconds) * 1000L;
                        rateLimitUntil = Math.max(rateLimitUntil, retryAt);
                        concurrencyLimit = Math.max(1, concurrencyLimit / 2);
                        dispatchIntervalMs = Math.min(300, Math.max(dispatchIntervalMs * 2, 150));
                        taskQueue.addFirst(task);
                    } catch (NumberFormatException ignored) {
                    }
                } else if (error != null) {
                    FileLog.d("GlobalMediaSyncController skipped dialog " + task.dialogId + ": " + error.text);
                }
                onTaskDone(token);
            }
        }));
        reqHolder[0] = reqId;
        activeRequestIds.add(reqId);
    }

    private void onTaskDone(int token) {
        requestsInFlight = Math.max(0, requestsInFlight - 1);
        dispatchNext(token);
    }

    private void finishPrewarm(int token) {
        if (token != sessionToken) {
            return;
        }
        running = false;
        if (dispatchRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(dispatchRunnable);
            dispatchRunnable = null;
        }
        taskQueue.clear();
        requestsInFlight = 0;
    }

    private static MessagesStorage.GlobalMediaSearchProgress copyProgress(MessagesStorage.GlobalMediaSearchProgress source) {
        MessagesStorage.GlobalMediaSearchProgress copy = new MessagesStorage.GlobalMediaSearchProgress();
        if (source != null) {
            copy.initialized = source.initialized;
            copy.historyOffsetId = source.historyOffsetId;
            copy.headBoundaryId = source.headBoundaryId;
            copy.headFloorDate = source.headFloorDate;
            copy.lastHeadSyncAt = source.lastHeadSyncAt;
            copy.historyEndReached = source.historyEndReached;
            copy.catchingUp = source.catchingUp;
            copy.catchupOffsetId = source.catchupOffsetId;
            copy.catchupBoundaryId = source.catchupBoundaryId;
            copy.pendingHeadBoundaryId = source.pendingHeadBoundaryId;
            copy.pendingGroupId = source.pendingGroupId;
            copy.headTopMessageId = source.headTopMessageId;
            copy.headPts = source.headPts;
            copy.headSyncedServerTime = source.headSyncedServerTime;
        }
        return copy;
    }
}
