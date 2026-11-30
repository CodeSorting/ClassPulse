package com.example.classpulse.ui.online;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import com.example.classpulse.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Professor-only, server-redacted answers. Never persists reports in student download caches. */
public final class OnlineQuizResponsesFragment extends OnlineFragment {
    private final List<JSONObject> responses = new ArrayList<>();
    private JSONObject quiz = new JSONObject();
    private int version;
    private String nextCursor = "", failure = "";
    private boolean loading;

    @Override protected String title() { return "익명 퀴즈 답안"; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) version = state.getInt("version");
    }

    @Override public void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("version", version);
    }

    @Override public void onStart() {
        super.onStart();
        loading = false;
        if (repo != null) load(false);
    }

    private void load(boolean more) {
        if (loading) return;
        loading = true;
        failure = "";
        if (!more) { responses.clear(); nextCursor = ""; }
        render();
        learning("getAnonymousQuizResponses", value -> {
                    quiz = value.optJSONObject("quiz");
                    if (quiz == null) quiz = new JSONObject();
                    version = quiz.optInt("version");
                    JSONArray page = value.optJSONArray("responses");
                    if (page != null) for (int i = 0; i < page.length(); i++) {
                        JSONObject row = page.optJSONObject(i);
                        if (row != null && responses.stream().noneMatch(r -> r.optString("id").equals(row.optString("id"))))
                            responses.add(row);
                    }
                    nextCursor = value.optString("nextCursor");
                    loading = false;
                    render();
                }, message -> {
                    failure = message;
                    loading = false;
                    render();
                }, "quizId", screen.quizId, "version", version == 0 ? JSONObject.NULL : version,
                "cursor", more ? nextCursor : "");
    }

    @Override protected void render() {
        if (shell == null || repo == null) return;
        clear();
        shell.roleLabel.setText("교수자");
        if (lesson().optString("id").isEmpty()) {
            ui.note(shell.content, "수업을 불러오고 있어요.");
            return;
        }
        if (!owner()) {
            ui.note(shell.content, "담당 교수만 제출 답안을 볼 수 있어요.");
            return;
        }
        ui.heading(shell.content, quiz.optString("title", "제출 답안"), "학생 이름과 이메일은 표시하지 않아요.");
        ui.note(shell.content, "같은 퀴즈의 재응시는 같은 익명 번호로 묶어요. 다른 퀴즈에서는 번호가 달라져요.");
        ui.button(shell.content, "공개 버전 " + (version == 0 ? "확인 중" : version) + " · 버전 선택", false,
                this::chooseVersion).setEnabled(!loading && quiz.optInt("latestVersion") > 0);
        ui.button(shell.content, "답안 새로고침", false, () -> load(false)).setEnabled(!loading);
        if (!failure.isEmpty()) ui.note(shell.content, failure);
        if (loading) ui.note(shell.content, "답안을 불러오는 중…");
        if (!loading && failure.isEmpty() && responses.isEmpty())
            ui.note(shell.content, "이 버전에 제출된 답안이 없어요.");
        Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
        for (JSONObject row : responses)
            groups.computeIfAbsent(row.optString("pseudonym"), key -> new ArrayList<>()).add(row);
        for (Map.Entry<String, List<JSONObject>> group : groups.entrySet()) {
            ui.section(shell.content, group.getKey(), "불러온 제출 " + group.getValue().size() + "건");
            for (JSONObject row : group.getValue()) {
                int score = row.optInt("score"), total = row.optInt("total");
                View card = ui.card(shell.content, "맞힌 문제 " + score + " / " + total, "눌러서 답안 보기",
                        scoreLabel(score, total), () -> detail(row.optString("id")));
                paintBadge(card.findViewById(R.id.badge), score, total);
            }
        }
        if (!nextCursor.isEmpty())
            ui.button(shell.content, "답안 더 불러오기", false, () -> load(true)).setEnabled(!loading);
        else if (!responses.isEmpty() && !loading) ui.note(shell.content, "모든 제출 답안을 불러왔어요.");
    }

    private void chooseVersion() {
        int latest = quiz.optInt("latestVersion");
        String[] labels = new String[latest];
        for (int i = 0; i < latest; i++) labels[i] = "버전 " + (latest - i);
        new MaterialAlertDialogBuilder(requireContext()).setTitle("공개 버전 선택")
                .setSingleChoiceItems(labels, latest - version, (dialog, which) -> {
                    version = latest - which;
                    dialog.dismiss();
                    load(false);
                }).setNegativeButton("닫기", null).show();
    }

    private void detail(String id) {
        if (loading) return;
        loading = true;
        render();
        learning("getAnonymousQuizResponse", value -> {
                    loading = false;
                    render();
                    showDetail(value);
                }, message -> { loading = false; render(); error(message); },
                "quizId", screen.quizId, "version", version, "responseId", id);
    }

    private void showDetail(JSONObject response) {
        ScrollView scroll = new ScrollView(requireContext());
        LinearLayout body = new LinearLayout(requireContext());
        body.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        body.setPadding(padding, padding, padding, padding);
        scroll.addView(body);
        ui.note(body, "맞힌 문제 " + response.optInt("score") + " / " + response.optInt("total"));
        JSONArray items = response.optJSONArray("items");
        if (items != null) for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            int selected = item.optInt("selected"), answer = item.optInt("correctIndex");
            boolean correct = selected == answer;
            TextView title = ui.section(body, "문제 " + (i + 1) + " · " + (correct ? "✓ 정답" : "✗ 오답"),
                    item.optString("prompt"));
            title.setTextColor(color(correct ? R.color.cp_accent : R.color.cp_danger));
            JSONArray choices = item.optJSONArray("choices");
            if (choices != null) for (int j = 0; j < choices.length(); j++) {
                TextView choice = ui.text(body, (j + 1) + ". " + choices.optString(j));
                if (j == answer) {          // 정답 보기: 초록 + ✓
                    markChoice(choice, "✓ ", j == selected ? "  · 학생 선택 · 정답" : "  · 정답",
                            R.color.cp_accent, R.color.cp_mint);
                } else if (j == selected) { // 학생이 고른 오답: 빨강 + ✗
                    markChoice(choice, "✗ ", "  · 학생 선택", R.color.cp_danger, R.color.cp_danger_soft);
                }
            }
            ui.note(body, "해설 · " + item.optString("explanation"));
        }
        new MaterialAlertDialogBuilder(requireContext()).setTitle(response.optString("pseudonym") + " · 제출 답안")
                .setView(scroll).setPositiveButton("닫기", null).show();
    }

    /** 점수 비율에 맞는 배지 글자: 만점 / 절반 이상 / 절반 미만. */
    private static String scoreLabel(int score, int total) {
        if (total <= 0) return "채점 없음";
        if (score == total) return "만점";
        return score * 2 >= total ? "절반 이상" : "복습 필요";
    }

    /** 배지 색: 만점 초록, 절반 이상 노랑, 절반 미만 빨강, 채점 없음 회색. */
    private void paintBadge(TextView badge, int score, int total) {
        if (badge == null) return;
        int bg, fg;
        if (total <= 0) { bg = R.color.cp_neutral_soft; fg = R.color.cp_muted; }
        else if (score == total) { bg = R.color.cp_mint; fg = R.color.cp_accent; }
        else if (score * 2 >= total) { bg = R.color.cp_warning; fg = R.color.cp_warning_ink; }
        else { bg = R.color.cp_danger_soft; fg = R.color.cp_danger; }
        badge.setBackgroundTintList(ColorStateList.valueOf(color(bg)));
        badge.setTextColor(color(fg));
    }

    /** 보기 한 줄을 색 배경 + 기호 + 꼬리표로 강조한다. */
    private void markChoice(TextView choice, String mark, String tail, int textColor, int backgroundColor) {
        choice.setText(mark + choice.getText() + tail);
        choice.setTextColor(color(textColor));
        choice.setTypeface(choice.getTypeface(), Typeface.BOLD);
        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(8 * density);
        choice.setPadding(Math.round(12 * density), pad, Math.round(12 * density), pad);
        GradientDrawable background = new GradientDrawable();
        background.setColor(color(backgroundColor));
        background.setCornerRadius(10 * density);
        choice.setBackground(background);
    }

    private int color(int id) {
        return ContextCompat.getColor(requireContext(), id);
    }
}