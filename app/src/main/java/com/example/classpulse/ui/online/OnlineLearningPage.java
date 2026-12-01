package com.example.classpulse.ui.online;

import android.widget.LinearLayout;
import android.widget.ScrollView;
import androidx.appcompat.app.AlertDialog;
import com.example.classpulse.online.OnlineDatabase;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

abstract class OnlineLearningPage extends OnlineFragment {
    protected boolean loading, sending;
    protected JSONObject content;
    private long loadGeneration;
    private String lessonViewKey;
    private long savedAt;
    private String savedItems = "";
    private boolean fromSaved, downloading;

    protected abstract String loadAction();

    @Override
    protected void changed() {
        if (shell == null || repo == null) return;
        JSONObject lesson = lesson();
        StringBuilder key = new StringBuilder()
                .append(lesson.optString("id")).append('\n')
                .append(lesson.optString("status")).append('\n')
                .append(lesson.optString("title")).append('\n')
                .append(lesson.optString("ownerUid"));
        for (OnlineDatabase.Document topic : topics()) key.append('\n').append(topic.id).append(topic.json);
        String next = key.toString();
        if (next.equals(lessonViewKey)) return;
        lessonViewKey = next;
        render();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (shell != null && repo != null) reload();
    }

    @Override
    public void onStop() {
        loadGeneration++;
        loading = false;
        sending = false;
        downloading = false;
        super.onStop();
    }

    protected void reload() {
        reload(false);
    }

    protected void reload(boolean quiet) {
        if (loading) return;
        long generation = ++loadGeneration;
        long token = viewToken();
        loading = true;
        if (owner()) { loadNetwork(generation, quiet); return; }
        repo.learningDownloads().read(screen.lessonId, loadAction(), new JSONObject(), new com.example.classpulse.online.OnlineRepository.Callback() {
            public void success(JSONObject value) {
                if (!current(token) || generation != loadGeneration) return;
                content = value.optJSONObject("data");
                savedAt = value.optLong("savedAt");
                savedItems = "원문 " + value.optInt("parts") + "구간 · 요약 " + value.optInt("notes") + "개 · 퀴즈 " + value.optInt("quizzes") + "개";
                fromSaved = true;
                render();
                repo.learningDownloads().refresh(screen.lessonId, new com.example.classpulse.online.OnlineRepository.Callback() {
                    public void success(JSONObject updated) {
                        if (current(token) && generation == loadGeneration) loadSaved(generation, false);
                    }
                    public void error(String reason, String message) {
                        if (!current(token) || generation != loadGeneration) return;
                        loading = false;
                        if (accessRevoked(reason)) { content = null; savedAt = 0; fromSaved = false; }
                        render();
                        if (accessRevoked(reason)) OnlineLearningPage.this.error(message);
                    }
                });
            }
            public void error(String reason, String message) {
                if (current(token) && generation == loadGeneration) loadNetwork(generation, quiet);
            }
        });
    }

    private void loadNetwork(long generation, boolean quiet) {
        learning(loadAction(), value -> {
            if (generation != loadGeneration) return;
            loading = false;
            content = value;
            fromSaved = false;
            render();
        }, message -> {
            if (generation != loadGeneration) return;
            loading = false;
            render();
            if (!quiet) error(message);
        });
    }

    private static boolean accessRevoked(String reason) {
        return "PERMISSION_DENIED".equals(reason) || "MEMBERSHIP_REQUIRED".equals(reason)
                || "NOT_FOUND".equals(reason) || "ACCESS_CHANGED".equals(reason);
    }

    private void loadSaved(long generation, boolean offline) {
        long token = viewToken();
        repo.learningDownloads().read(screen.lessonId, loadAction(), new JSONObject(), new com.example.classpulse.online.OnlineRepository.Callback() {
            public void success(JSONObject value) {
                if (!current(token) || generation != loadGeneration) return;
                content = value.optJSONObject("data");
                savedAt = value.optLong("savedAt");
                savedItems = "원문 " + value.optInt("parts") + "구간 · 요약 " + value.optInt("notes") + "개 · 퀴즈 " + value.optInt("quizzes") + "개";
                fromSaved = offline;
                loading = false;
                downloading = false;
                render();
            }
            public void error(String reason, String message) {
                if (!current(token) || generation != loadGeneration) return;
                loading = false;
                downloading = false;
                render();
                OnlineLearningPage.this.error(message);
            }
        });
    }

    protected void reviewStorage() {
        if (owner() || !"ENDED".equals(lesson().optString("status"))) return;
        String state = savedAt == 0 ? "원문·요약·퀴즈를 저장하면 인터넷 없이 다시 열 수 있어요."
                : (fromSaved ? "기기 저장본 표시 · " : "기기 저장본 갱신 · ")
                        + com.example.classpulse.ui.Ui.time(savedAt) + "\n" + savedItems;
        ui.note(shell.content, state);
        ui.button(shell.content, downloading ? "복습 자료 저장 중…"
                : savedAt == 0 ? "복습 자료 기기에 저장" : "저장한 복습 자료 갱신", false, () -> {
            downloading = true;
            long generation = ++loadGeneration;
            long token = viewToken();
            render();
            repo.learningDownloads().refresh(screen.lessonId, new com.example.classpulse.online.OnlineRepository.Callback() {
                public void success(JSONObject value) {
                    if (current(token) && generation == loadGeneration) loadSaved(generation, false);
                }
                public void error(String reason, String message) {
                    if (!current(token) || generation != loadGeneration) return;
                    downloading = false;
                    loading = false;
                    if (accessRevoked(reason)) { content = null; savedAt = 0; }
                    render();
                    OnlineLearningPage.this.error(message);
                }
            });
        }).setEnabled(!downloading && !loading && !sending);
    }

    protected void readQuiz(String id, int version, Consumer<JSONObject> success) {
        if (sending) return;
        sending = true;
        render();
        long token = viewToken();
        repo.learningDownloads().read(screen.lessonId, "getLearningQuiz",
                com.example.classpulse.online.OnlineJson.values("quizId", id, "version", version),
                new com.example.classpulse.online.OnlineRepository.Callback() {
                    public void success(JSONObject value) {
                        if (!current(token)) return;
                        sending = false;
                        success.accept(value.optJSONObject("data"));
                    }
                    public void error(String reason, String message) {
                        if (!current(token)) return;
                        sending = false;
                        request("getLearningQuiz", success, "quizId", id, "version", version);
                    }
                });
    }

    protected void request(String action, Consumer<JSONObject> success, Object... fields) {
        if (sending) return;
        sending = true;
        render();
        learning(action, value -> {
            sending = false;
            success.accept(value);
        }, message -> {
            sending = false;
            render();
            error(message);
        }, fields);
    }

    protected void chooseTopic(boolean includeUnassigned, Consumer<String> selected) {
        List<String> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (includeUnassigned) {
            ids.add("");
            names.add("소단원 미지정");
        }
        topics().forEach(topic -> {
            JSONObject value = com.example.classpulse.online.OnlineJson.object(topic.json);
            if (value.isNull("parentTopicId") || value.optString("parentTopicId").isEmpty()) return;
            ids.add(topic.id);
            names.add(topicTitle(topic.id));
        });
        if (ids.isEmpty()) {
            error("소단원을 불러오고 있어요.");
            return;
        }
        new MaterialAlertDialogBuilder(requireContext()).setTitle("소단원 선택")
                .setItems(names.toArray(new String[0]), (dialog, index) -> selected.accept(ids.get(index)))
                .setNegativeButton("취소", null)
                .show();
    }

    protected LinearLayout editorContent() {
        LinearLayout fields = new LinearLayout(requireContext());
        fields.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        fields.setPadding(padding, padding / 2, padding, padding / 2);
        return fields;
    }

    protected MaterialAlertDialogBuilder editor(String title, LinearLayout fields) {
        ScrollView scroll = new ScrollView(requireContext());
        scroll.addView(fields);
        return new MaterialAlertDialogBuilder(requireContext()).setTitle(title).setView(scroll)
                .setNegativeButton("닫기", null);
    }

    protected void saveEditor(AlertDialog dialog, String action, Runnable success, Object... fields) {
        if (sending) return;
        sending = true;
        learning(action, value -> {
            sending = false;
            dialog.dismiss();
            success.run();
        }, message -> {
            sending = false;
            error(message);
        }, fields);
    }

    protected static JSONObject find(JSONArray items, String key, String value) {
        if (items != null) for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && value.equals(item.optString(key))) return item;
        }
        return new JSONObject();
    }
}
