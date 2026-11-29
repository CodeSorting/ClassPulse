package com.example.classpulse.online;

import android.os.Handler;
import android.os.Looper;
import androidx.lifecycle.LiveData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static com.example.classpulse.online.OnlineDatabase.*;

/** Account-owned, complete public review snapshots. A failed refresh never replaces a saved copy. */
public final class LearningDownloads implements AutoCloseable {
    private static final int CHUNK_SIZE = 16000;
    private final OnlineDatabase db;
    private final Store store;
    private final OnlineTransport transport;
    private final String uid;
    private final BooleanSupplier active;
    private final ExecutorService disk;
    private final java.util.function.Consumer<JSONObject> applyBootstrap;
    private final ExecutorService transfers = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, List<OnlineRepository.Callback>> pending = new LinkedHashMap<>();

    LearningDownloads(OnlineDatabase db, OnlineTransport transport, String uid,
                      BooleanSupplier active, ExecutorService disk, java.util.function.Consumer<JSONObject> applyBootstrap) {
        this.db = db;
        store = db.store();
        this.transport = transport;
        this.uid = uid;
        this.active = active;
        this.disk = disk;
        this.applyBootstrap = applyBootstrap;
    }

    public LiveData<LearningDownload> observe(String sid) { return store.learningDownload(sid); }

    private void post(OnlineRepository.Callback callback, JSONObject value, OnlineTransport.Failure error) {
        if (callback == null) return;
        main.post(() -> {
            if (!active.getAsBoolean()) return;
            if (error == null) callback.success(value);
            else callback.error(error.reason, error.getMessage());
        });
    }

    private boolean allowed(String sid) {
        Session session = store.session(sid);
        return active.getAsBoolean() && session != null && session.accessible
                && !uid.equals(session.ownerUid) && "ENDED".equals(session.status)
                && OnlineJson.object(session.json).isNull("deletedAt");
    }

    private static String key(String action, JSONObject payload) {
        if ("getLectureMaterial".equals(action)) return "material";
        if ("getLearningQuizzes".equals(action)) return "quizzes";
        if ("getLearningQuiz".equals(action))
            return "quiz:" + payload.optString("quizId") + ":" + payload.optInt("version");
        throw new IllegalArgumentException("Not a public review resource");
    }

    /** Read Room first; no network is needed, including after a full process restart. */
    public void read(String sid, String action, JSONObject payload, OnlineRepository.Callback callback) {
        if (!active.getAsBoolean()) return;
        disk.execute(() -> {
            try {
                if (!allowed(sid)) {
                    post(callback, null, new OnlineTransport.Failure("NOT_SAVED", "저장된 복습 자료가 없어요."));
                    return;
                }
                LearningDownload download = store.savedLearning(sid);
                JSONObject value = download == null ? null : resource(sid, key(action, payload));
                if (value == null) {
                    post(callback, null, new OnlineTransport.Failure("NOT_SAVED", "이 자료는 아직 기기에 저장되지 않았어요."));
                    return;
                }
                post(callback, OnlineJson.values("data", value, "savedAt", download.savedAt, "parts", download.partCount,
                        "notes", download.noteCount, "quizzes", download.quizCount), null);
            } catch (Exception error) {
                post(callback, null, new OnlineTransport.Failure("CACHE_READ", "저장 자료를 읽지 못했어요. 연결 후 다시 저장해 주세요."));
            }
        });
    }

    private JSONObject resource(String sid, String resource) {
        List<LearningChunk> parts = store.learningChunks(sid, resource);
        if (parts.isEmpty()) return null;
        StringBuilder json = new StringBuilder();
        int count = parts.get(0).count;
        if (parts.size() != count) return null;
        for (int index = 0; index < count; index++) {
            LearningChunk part = parts.get(index);
            if (part.position != index || part.count != count) return null;
            json.append(part.json);
        }
        return OnlineJson.object(json.toString());
    }

    /** Fetch through existing authenticated APIs; never download teacher drafts or quiz answer keys. */
    public void refresh(String sid, OnlineRepository.Callback callback) {
        if (!active.getAsBoolean()) return;
        synchronized (pending) {
            List<OnlineRepository.Callback> callbacks = pending.get(sid);
            if (callbacks != null) { callbacks.add(callback); return; }
            callbacks = new ArrayList<>();
            callbacks.add(callback);
            pending.put(sid, callbacks);
        }
        transfers.execute(() -> {
            JSONObject result = null;
            OnlineTransport.Failure failure = null;
            try {
                JSONObject bootstrap = call("getSessionBootstrap", OnlineJson.values("sessionId", sid));
                if (bootstrap.optBoolean("owner", true))
                    throw new OnlineTransport.Failure("STUDENT_REQUIRED", "참여 학생 계정에서 공개된 복습 자료를 저장할 수 있어요.");
                JSONObject session = bootstrap.optJSONObject("session");
                if (session == null || !"ENDED".equals(session.optString("status")))
                    throw new OnlineTransport.Failure("LESSON_NOT_ENDED", "수업 종료 후 공개된 자료를 저장해 주세요.");
                disk.submit(() -> {
                    if (!active.getAsBoolean()) throw new OnlineTransport.Failure("ACCESS_CHANGED", "계정이 바뀌었어요.");
                    applyBootstrap.accept(bootstrap);
                }).get(10, TimeUnit.SECONDS);
                JSONObject material = call("learning.getLectureMaterial", OnlineJson.values("sessionId", sid));
                JSONObject quizzes = call("learning.getLearningQuizzes", OnlineJson.values("sessionId", sid));
                // Keep only student response fields, even if a future endpoint adds teacher metadata.
                JSONObject published = OnlineJson.values("material", material.optJSONObject("material"),
                        "published", material.optJSONObject("published"),
                        "parts", array(material, "parts"), "notes", array(material, "notes"));
                JSONObject list = OnlineJson.values("quizzes", array(quizzes, "quizzes"),
                        "drafts", new JSONArray(), "attempts", array(quizzes, "attempts"));
                Map<String, JSONObject> resources = new LinkedHashMap<>();
                resources.put("material", published);
                resources.put("quizzes", list);
                JSONArray available = array(quizzes, "quizzes");
                for (int i = 0; i < available.length(); i++) {
                    JSONObject meta = available.getJSONObject(i);
                    String id = meta.getString("id");
                    int version = meta.getInt("version");
                    String resourceKey = "quiz:" + id + ":" + version;
                    // Immutable published versions need not be downloaded again on refresh.
                    JSONObject prior = disk.submit(() -> allowed(sid) ? resource(sid, resourceKey) : null)
                            .get(10, TimeUnit.SECONDS);
                    JSONObject quiz = prior != null ? prior : call("learning.getLearningQuiz",
                            OnlineJson.values("sessionId", sid, "quizId", id, "version", version));
                    JSONArray safeItems = new JSONArray();
                    for (int q = 0; q < array(quiz, "items").length(); q++) {
                        JSONObject item = array(quiz, "items").getJSONObject(q);
                        safeItems.put(OnlineJson.values("prompt", item.getString("prompt"),
                                "choices", item.getJSONArray("choices")));
                    }
                    resources.put(resourceKey, OnlineJson.values("title", quiz.getString("title"),
                            "topicId", quiz.getString("topicId"), "version", version, "items", safeItems));
                }
                LearningDownload download = new LearningDownload();
                download.sessionId = sid;
                download.savedAt = System.currentTimeMillis();
                download.materialVersion = material.optJSONObject("published") == null ? 0
                        : material.optJSONObject("published").optLong("version");
                download.partCount = array(material, "parts").length();
                download.noteCount = array(material, "notes").length();
                download.quizCount = available.length();
                disk.submit(() -> db.runInTransaction(() -> {
                    if (!allowed(sid)) throw new OnlineTransport.Failure("ACCESS_CHANGED", "계정 또는 수업 접근 상태가 바뀌었어요.");
                    store.deleteLearningChunks(sid);
                    for (Map.Entry<String, JSONObject> resource : resources.entrySet())
                        saveResource(sid, resource.getKey(), resource.getValue());
                    store.saveLearning(download);
                })).get(20, TimeUnit.SECONDS);
                result = OnlineJson.values("savedAt", download.savedAt, "parts", download.partCount,
                        "notes", download.noteCount, "quizzes", download.quizCount);
            } catch (Exception error) {
                Throwable cause = error;
                while ((cause instanceof ExecutionException || cause instanceof CompletionException) && cause.getCause() != null)
                    cause = cause.getCause();
                failure = cause instanceof OnlineTransport.Failure ? (OnlineTransport.Failure) cause
                        : new OnlineTransport.Failure("NETWORK", "자료를 모두 받지 못했어요. 기존 저장본은 유지돼요. 연결 후 다시 시도해 주세요.");
                if (revoked(failure.reason) && active.getAsBoolean()) {
                    try { disk.submit(() -> db.runInTransaction(() -> {
                        store.deleteLearningChunks(sid);
                        store.deleteLearning(sid);
                        Session row = store.session(sid);
                        if (row != null) { row.accessible = false; store.session(row); }
                    })).get(10, TimeUnit.SECONDS); } catch (Exception ignored) { }
                }
            }
            List<OnlineRepository.Callback> callbacks;
            synchronized (pending) { callbacks = pending.remove(sid); }
            if (callbacks != null) for (OnlineRepository.Callback next : callbacks) post(next, result, failure);
        });
    }

    static boolean revoked(String reason) {
        return "PERMISSION_DENIED".equals(reason) || "MEMBERSHIP_REQUIRED".equals(reason)
                || "NOT_FOUND".equals(reason) || "ACCESS_CHANGED".equals(reason);
    }

    private JSONObject call(String action, JSONObject payload) throws Exception {
        if (!active.getAsBoolean()) throw new OnlineTransport.Failure("ACCESS_CHANGED", "계정이 바뀌었어요.");
        return transport.call(action, payload).get(40, TimeUnit.SECONDS);
    }

    private static JSONArray array(JSONObject value, String key) {
        JSONArray result = value.optJSONArray(key);
        return result == null ? new JSONArray() : result;
    }

    private void saveResource(String sid, String key, JSONObject value) {
        String json = value.toString();
        List<String> pieces = new ArrayList<>();
        for (int start = 0; start < json.length();) {
            int end = Math.min(start + CHUNK_SIZE, json.length());
            if (end < json.length() && Character.isHighSurrogate(json.charAt(end - 1))) end--;
            pieces.add(json.substring(start, end));
            start = end;
        }
        for (int position = 0; position < pieces.size(); position++) {
            LearningChunk row = new LearningChunk();
            row.sessionId = sid;
            row.resource = key;
            row.position = position;
            row.count = pieces.size();
            row.json = pieces.get(position);
            store.saveLearningChunk(row);
        }
    }

    @Override public void close() { transfers.shutdownNow(); }
}
