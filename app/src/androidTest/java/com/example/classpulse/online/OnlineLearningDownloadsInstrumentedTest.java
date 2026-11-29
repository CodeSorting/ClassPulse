package com.example.classpulse.online;

import android.content.Context;
import android.graphics.Bitmap;
import androidx.room.Room;
import androidx.sqlite.db.SupportSQLiteOpenHelper;
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.classpulse.MainActivity;
import com.example.classpulse.R;
import com.example.classpulse.auth.AuthIdentity;
import com.example.classpulse.auth.AuthTestEnvironment;
import com.example.classpulse.data.LocalDatabaseScope;
import com.example.classpulse.ui.ScreenContext;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.*;
import static androidx.test.espresso.matcher.ViewMatchers.*;

/** Real Room, persistence, migration and native review pages, without production Firebase/API use. */
@RunWith(AndroidJUnit4.class)
public class OnlineLearningDownloadsInstrumentedTest {
    private static final String SID = "review-session-0001", UID = "review-student-0001", TOPIC = "review-topic-0001";
    private Context context;
    private OnlineDatabase db;
    private OnlineRepository repo;
    private FakeTransport server;
    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final List<String> databaseNames = new ArrayList<>();
    private ActivityScenario<MainActivity> scenario;
    private AuthTestEnvironment auth;
    private LocalDatabaseScope local;
    private String previousRole;
    private OnlineServices.Factory previousFactory;

    @Before public void setUp() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        server = new FakeTransport();
        db = Room.inMemoryDatabaseBuilder(context, OnlineDatabase.class).build();
        repo = new OnlineRepository(context, UID, db, server, false);
        seed(db, UID);
    }

    private void seed(OnlineDatabase target, String uid) throws Exception {
        disk.submit(() -> {
            OnlineDatabase.Session row = new OnlineDatabase.Session();
            row.id = SID; row.ownerUid = "review-teacher-0001"; row.title = "오프라인 복습 검증"; row.status = "ENDED";
            row.json = OnlineJson.values("id", SID, "ownerUid", row.ownerUid, "title", row.title,
                    "status", "ENDED", "deletedAt", JSONObject.NULL, "revision", 1).toString();
            target.store().session(row);
            OnlineDatabase.Document topic = new OnlineDatabase.Document();
            topic.sessionId = SID; topic.kind = "TOPIC"; topic.id = TOPIC;
            topic.json = OnlineJson.values("id", TOPIC, "title", "조건부확률", "position", 0,
                    "parentTopicId", JSONObject.NULL).toString();
            target.store().document(topic);
        }).get(10, TimeUnit.SECONDS);
    }

    private JSONObject result(Consumer<OnlineRepository.Callback> call) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        call.accept(new OnlineRepository.Callback() {
            public void success(JSONObject value) { result.complete(value); }
            public void error(String reason, String message) { result.completeExceptionally(new OnlineTransport.Failure(reason, message)); }
        });
        return result.get(55, TimeUnit.SECONDS);
    }
    private JSONObject saved(String action, Object... fields) throws Exception {
        return result(cb -> repo.learningDownloads().read(SID, action, OnlineJson.values(fields), cb)).getJSONObject("data");
    }
    private void refresh() throws Exception { result(cb -> repo.learningDownloads().refresh(SID, cb)); }
    private String failure(Consumer<OnlineRepository.Callback> call) throws Exception {
        try { result(call); fail("Expected failure"); return ""; }
        catch (ExecutionException error) { return ((OnlineTransport.Failure) error.getCause()).reason; }
    }
    private void await(Callable<Boolean> condition) throws Exception {
        long until = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < until) { if (condition.call()) return; Thread.sleep(100); }
        fail("Review state did not become ready");
    }

    @Test public void completePublicSnapshotSurvivesDatabaseReopenAndLargeKoreanTranscript() throws Exception {
        repo.close(); await(() -> !db.isOpen());
        String name = "review-persistence-" + UUID.randomUUID() + ".db"; databaseNames.add(name);
        db = Room.databaseBuilder(context, OnlineDatabase.class, name).addMigrations(OnlineDatabase.MIGRATION_1_2).build();
        repo = new OnlineRepository(context, UID, db, server, false); seed(db, UID);
        server.longTranscript = true;
        refresh();
        assertTrue(disk.submit(() -> db.store().learningChunks(SID, "material").size()).get() > 20);
        repo.close(); await(() -> !db.isOpen());
        server.offline = true;
        db = Room.databaseBuilder(context, OnlineDatabase.class, name).addMigrations(OnlineDatabase.MIGRATION_1_2).build();
        repo = new OnlineRepository(context, UID, db, server, false);
        JSONObject material = saved("getLectureMaterial");
        assertEquals(150, material.getJSONArray("parts").length());
        assertEquals(server.longText(), material.getJSONArray("parts").getJSONObject(149).getString("text"));
        assertTrue(material.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 2 * 1024 * 1024);
        assertFalse(material.has("job"));
        assertFalse(material.has("jobs"));
        assertEquals("요약 버전 1", material.getJSONArray("notes").getJSONObject(0).getString("summary"));
        JSONObject quiz = saved("getLearningQuiz", "quizId", TOPIC, "version", 1);
        assertFalse(quiz.getJSONArray("items").getJSONObject(0).has("correctIndex"));
        assertFalse(quiz.getJSONArray("items").getJSONObject(0).has("explanation"));
    }

    @Test public void refreshUsesNewPublishedVersionsAndKeepsPreviousSnapshotOnPartialFailure() throws Exception {
        refresh();
        long firstSaved = disk.submit(() -> db.store().savedLearning(SID).savedAt).get();
        int firstRequests = server.quizRequests.get();
        refresh(); assertEquals(firstRequests, server.quizRequests.get());
        long beforeFailure = disk.submit(() -> db.store().savedLearning(SID).savedAt).get();
        server.version = 2; server.failQuiz = true;
        assertEquals("NETWORK", failure(cb -> repo.learningDownloads().refresh(SID, cb)));
        assertEquals("원문 버전 1", saved("getLectureMaterial").getJSONArray("parts").getJSONObject(0).getString("text"));
        assertEquals(1, saved("getLearningQuizzes").getJSONArray("quizzes").getJSONObject(0).getInt("version"));
        assertEquals(beforeFailure, (long) disk.submit(() -> db.store().savedLearning(SID).savedAt).get());
        server.failQuiz = false; refresh(); server.offline = true;
        assertEquals("원문 버전 2", saved("getLectureMaterial").getJSONArray("parts").getJSONObject(0).getString("text"));
        assertEquals("문제 버전 2", saved("getLearningQuiz", "quizId", TOPIC, "version", 2).getJSONArray("items").getJSONObject(0).getString("prompt"));
        assertEquals("NOT_SAVED", failure(cb -> repo.learningDownloads().read(SID, "getLearningQuiz",
                OnlineJson.values("quizId", TOPIC, "version", 1), cb)));
    }

    @Test public void teacherDraftsAndDifferentAccountAreNeverUsedAsStudentDownloads() throws Exception {
        server.teacher = true;
        assertEquals("STUDENT_REQUIRED", failure(cb -> repo.learningDownloads().refresh(SID, cb)));
        assertNull(disk.submit(() -> db.store().savedLearning(SID)).get());
        server.teacher = false; refresh();
        OnlineDatabase otherDb = Room.inMemoryDatabaseBuilder(context, OnlineDatabase.class).build();
        FakeTransport otherServer = new FakeTransport(); otherServer.uid = "another-review-student";
        OnlineRepository other = new OnlineRepository(context, otherServer.uid, otherDb, otherServer, false);
        try {
            seed(otherDb, otherServer.uid);
            assertEquals("NOT_SAVED", failure(cb -> other.learningDownloads().read(SID, "getLectureMaterial", new JSONObject(), cb)));
        } finally { other.close(); }
    }

    @Test public void revokedMembershipInvalidatesSavedMaterialsInsteadOfServingThemOffline() throws Exception {
        refresh(); server.denied = true;
        assertEquals("MEMBERSHIP_REQUIRED", failure(cb -> repo.learningDownloads().refresh(SID, cb)));
        assertNull(disk.submit(() -> db.store().savedLearning(SID)).get());
        server.offline = true;
        assertEquals("NOT_SAVED", failure(cb -> repo.learningDownloads().read(SID, "getLectureMaterial", new JSONObject(), cb)));
    }

    @Test public void versionOneMigrationPreservesExistingDraftsAndOutbox() throws Exception {
        String name = "review-migration-" + UUID.randomUUID() + ".db"; databaseNames.add(name);
        JSONObject schema;
        try (InputStream stream = InstrumentationRegistry.getInstrumentation().getContext().getAssets()
                .open("com.example.classpulse.online.OnlineDatabase/1.json")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096]; int count;
            while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
            schema = new JSONObject(bytes.toString("UTF-8")).getJSONObject("database");
        }
        SupportSQLiteOpenHelper helper = new FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                        .callback(new SupportSQLiteOpenHelper.Callback(1) {
                            public void onCreate(androidx.sqlite.db.SupportSQLiteDatabase sqlite) {
                                try {
                                    JSONArray entities = schema.getJSONArray("entities");
                                    for (int i = 0; i < entities.length(); i++) {
                                        JSONObject entity = entities.getJSONObject(i);
                                        sqlite.execSQL(entity.getString("createSql").replace("${TABLE_NAME}", entity.getString("tableName")));
                                        JSONArray indexes = entity.optJSONArray("indices");
                                        for (int j = 0; indexes != null && j < indexes.length(); j++) sqlite.execSQL(indexes.getJSONObject(j).getString("createSql").replace("${TABLE_NAME}", entity.getString("tableName")));
                                    }
                                    for (int i = 0; i < schema.getJSONArray("setupQueries").length(); i++)
                                        sqlite.execSQL(schema.getJSONArray("setupQueries").getString(i));
                                } catch (JSONException error) { throw new AssertionError(error); }
                            }
                            public void onUpgrade(androidx.sqlite.db.SupportSQLiteDatabase sqlite, int from, int to) { throw new AssertionError(); }
                        }).build());
        helper.getWritableDatabase().execSQL("INSERT INTO personal_drafts VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                new Object[]{SID, "QUESTION_DRAFT", "migration-draft", TOPIC, "보존할 질문", "LOCAL_DRAFT", 0, 1, 0, 1, 0});
        helper.getWritableDatabase().execSQL("INSERT INTO outbox VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                new Object[]{"migration-operation", UID, SID, "entity", "savePersonalDraft", "{}", "PENDING", "", "", 1, 0, 1, 0, 0});
        helper.close();
        OnlineDatabase upgraded = Room.databaseBuilder(context, OnlineDatabase.class, name)
                .addMigrations(OnlineDatabase.MIGRATION_1_2).build();
        try {
            assertEquals("보존할 질문", disk.submit(() -> upgraded.store().draft(SID, "QUESTION_DRAFT", "migration-draft").text).get());
            assertEquals("PENDING", disk.submit(() -> upgraded.store().operation("migration-operation").state).get());
            assertNull(disk.submit(() -> upgraded.store().savedLearning(SID)).get());
        } finally { upgraded.close(); }
    }

    @Test public void nativePagesOpenSavedTranscriptSummaryAndQuizWithNetworkUnavailable() throws Exception {
        previousRole = context.getSharedPreferences("local_demo", 0).getString("role", null);
        local = new LocalDatabaseScope(context);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            auth = AuthTestEnvironment.signedOut();
            auth.backend.user = new AuthIdentity(UID, "복습 학생", "review@example.test");
            previousFactory = OnlineServices.testFactory;
            OnlineServices.testFactory = (c, uid) -> repo;
        });
        context.getSharedPreferences("local_demo", 0).edit().putString("role", "NONE").commit();
        scenario = ActivityScenario.launch(MainActivity.class);
        open("online_session");
        await(() -> hasTextInTree("복습 자료 기기에 저장"));
        onView(withText("복습 자료 기기에 저장")).perform(scrollTo(), click());
        await(() -> disk.submit(() -> db.store().savedLearning(SID) != null).get());
        server.offline = true;
        open("online_transcript");
        await(() -> hasText("원문 버전 1"));
        scenario.recreate(); await(() -> hasText("원문 버전 1"));
        capture("offline-transcript");
        open("online_summary");
        await(() -> hasTextInTree("요약\n요약 버전 1"));
        onView(withText("요약\n요약 버전 1")).perform(scrollTo()).check(matches(isDisplayed()));
        capture("offline-summary");
        open("online_quizzes");
        await(() -> hasTextInTree("복습 퀴즈 · 풀기"));
        onView(withText("복습 퀴즈 · 풀기")).perform(scrollTo(), click());
        await(() -> hasTextInTree("문제 버전 1"));
        onView(withText("문제 버전 1")).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withText("선택 A")).perform(scrollTo(), click());
        onView(withText("풀이 제출")).perform(scrollTo(), click());
        await(() -> hasText("인터넷 연결이 없어요."));
        onView(withText("확인")).perform(click());
        onView(withText("선택 A")).check(matches(isChecked()));
        onView(withText("정답")).check(doesNotExist());
        capture("offline-quiz");
    }

    private void open(String page) {
        scenario.onActivity(a -> {
            a.navigate(page, ScreenContext.empty().forLesson(SID));
            a.getSupportFragmentManager().executePendingTransactions();
        });
    }
    private boolean hasText(String label) { try { onView(withText(label)).check(matches(isDisplayed())); return true; } catch (AssertionError | androidx.test.espresso.NoMatchingViewException e) { return false; } }
    private boolean hasTextInTree(String label) { try { onView(withText(label)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))); return true; } catch (AssertionError | androidx.test.espresso.NoMatchingViewException e) { return false; } }
    private void capture(String name) throws Exception {
        File dir = new File(context.getExternalFilesDir(null), "offline-review-qa"); assertTrue(dir.isDirectory() || dir.mkdirs());
        Bitmap image = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
        try (FileOutputStream output = new FileOutputStream(new File(dir, name + ".png"))) { image.compress(Bitmap.CompressFormat.PNG, 100, output); }
        image.recycle();
    }

    @After public void tearDown() throws Exception {
        if (scenario != null) scenario.close();
        if (auth != null) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                OnlineServices.close(); OnlineServices.testFactory = previousFactory; auth.close();
            });
            android.content.SharedPreferences.Editor editor = context.getSharedPreferences("local_demo", 0).edit();
            if (previousRole == null) editor.remove("role"); else editor.putString("role", previousRole);
            editor.commit();
        }
        if (local != null) local.close();
        repo.close(); disk.shutdown();
        await(() -> !db.isOpen());
        for (String name : databaseNames) {
            assertTrue(name.startsWith("review-persistence-") || name.startsWith("review-migration-"));
            context.deleteDatabase(name);
        }
    }

    private static class FakeTransport implements OnlineTransport {
        volatile boolean offline, denied, teacher, failQuiz, longTranscript;
        volatile int version = 1;
        volatile String uid = UID;
        final AtomicInteger quizRequests = new AtomicInteger();
        String longText() { return String.join("", Collections.nCopies(7998, "가")) + "🙂"; }
        public boolean authenticatedAs(String identity) { return uid.equals(identity); }
        public CompletableFuture<JSONObject> call(String command, JSONObject payload) {
            try {
                if (offline) throw new Failure("NETWORK", "인터넷 연결이 없어요.");
                if (denied) throw new Failure("MEMBERSHIP_REQUIRED", "수업 참여 권한이 없어요.");
                if ("getSessionBootstrap".equals(command)) return done(OnlineJson.values("owner", teacher,
                        "session", OnlineJson.values("id", SID, "ownerUid", "review-teacher-0001", "title", "오프라인 복습 검증", "status", "ENDED", "revision", 1, "deletedAt", JSONObject.NULL)));
                if ("learning.getLectureMaterial".equals(command)) {
                    JSONArray parts = new JSONArray();
                    for (int i = 0; i < (longTranscript ? 150 : 1); i++) parts.put(OnlineJson.values(
                            "id", String.valueOf(i), "topicId", TOPIC, "startMs", i * 1000, "endMs", (i + 1) * 1000,
                            "text", longTranscript ? longText() : "원문 버전 " + version));
                    return done(OnlineJson.values("material", OnlineJson.values("version", version),
                            "published", OnlineJson.values("version", version), "parts", parts,
                            "notes", new JSONArray().put(OnlineJson.values("topicId", TOPIC, "summary", "요약 버전 " + version,
                                    "supplement", "교수 보충 설명 버전 " + version, "revision", version)),
                            "jobs", new JSONArray().put("never cache processing metadata")));
                }
                if ("learning.getLearningQuizzes".equals(command)) return done(OnlineJson.values(
                        "quizzes", new JSONArray().put(OnlineJson.values("id", TOPIC, "topicId", TOPIC, "title", "복습 퀴즈", "version", version)),
                        "drafts", new JSONArray(), "attempts", new JSONArray()));
                if ("learning.getLearningQuiz".equals(command)) {
                    quizRequests.incrementAndGet();
                    if (failQuiz) throw new Failure("NETWORK", "다운로드 중 연결이 끊겼어요.");
                    return done(OnlineJson.values("topicId", TOPIC, "title", "복습 퀴즈", "version", version,
                            "items", new JSONArray().put(OnlineJson.values("prompt", "문제 버전 " + version,
                                    "choices", new JSONArray().put("선택 A").put("선택 B").put("선택 C").put("선택 D"),
                                    "correctIndex", 0, "explanation", "must never be downloaded before grading"))));
                }
                throw new Failure("NETWORK", "테스트 요청을 지원하지 않아요.");
            } catch (Exception e) { CompletableFuture<JSONObject> future = new CompletableFuture<>(); future.completeExceptionally(e); return future; }
        }
        private CompletableFuture<JSONObject> done(JSONObject value) { return CompletableFuture.completedFuture(value); }
        public CompletableFuture<JSONObject> receipt(String uid, String id) { return done(new JSONObject()); }
        public CompletableFuture<JSONObject> page(String uid, String sid, String kind, boolean owner, String cursor) { return done(new JSONObject()); }
        public Subscription watchHome(String uid, Consumer<String> sessions, Sink sink) { return () -> {}; }
        public Subscription watchLesson(String uid, String sid, boolean owner, Sink sink) { return () -> {}; }
    }
}
