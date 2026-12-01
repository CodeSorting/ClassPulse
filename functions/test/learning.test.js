"use strict";

const { test, before, after } = require("node:test");
const assert = require("node:assert/strict");
const { randomUUID } = require("node:crypto");
const { readFileSync } = require("node:fs");
const path = require("node:path");
const { initializeApp, deleteApp } = require("firebase-admin/app");
const { getFirestore, Timestamp } = require("firebase-admin/firestore");
const { initializeTestEnvironment, assertFails, assertSucceeds } = require("@firebase/rules-unit-testing");
const { ref, uploadBytes, getMetadata } = require("firebase/storage");
const { doc, getDoc } = require("firebase/firestore");
const { createService } = require("../src/service");
const { ProviderError } = require("../src/ai-providers");

const projectId = "demo-classpulse";
let app, db, env;
before(async () => {
    app = initializeApp({ projectId }, "learning-tests");
    db = getFirestore(app);
    env = await initializeTestEnvironment({
        projectId,
        firestore: { host: "127.0.0.1", port: 8080 },
        storage: {
            host: "127.0.0.1", port: 9199,
            rules: readFileSync(path.join(__dirname, "../../storage.rules"), "utf8")
        }
    });
});
after(async () => {
    await env?.cleanup();
    await db?.terminate();
    if (app) await deleteApp(app);
});

async function fixture(providers = {}) {
    const sid = randomUUID(), teacher = randomUUID(), student = randomUUID(), stranger = randomUUID();
    const major = randomUUID(), topic = randomUUID(), nextTopic = randomUUID(), recordingId = randomUUID();
    const startedAt = Date.now() - 60000;
    const session = db.doc(`sessions/${sid}`);
    const batch = db.batch();
    batch.set(session, { status: "ENDED", ownerUid: teacher, deletedAt: null });
    batch.set(session.collection("members").doc(student), { state: "ACTIVE" });
    batch.set(session.collection("topics").doc(major), { title: "확률 기초", parentTopicId: null, deletedAt: null });
    batch.set(session.collection("topics").doc(topic), { title: "조건부 확률", parentTopicId: major, deletedAt: null });
    batch.set(session.collection("topics").doc(nextTopic), { title: "표본공간", parentTopicId: major, deletedAt: null });
    batch.set(session.collection("visits").doc(randomUUID()), {
        topicId: topic, startedAt: Timestamp.fromMillis(startedAt), endedAt: Timestamp.fromMillis(startedAt + 8000)
    });
    batch.set(session.collection("visits").doc(randomUUID()), {
        topicId: nextTopic, startedAt: Timestamp.fromMillis(startedAt + 8000), endedAt: Timestamp.fromMillis(startedAt + 15000)
    });
    await batch.commit();
    let sent, launches = 0;
    const service = createService(db, {
        learningProviders: {
            startRecording: async recording => {
                sent = recording;
                launches += 1;
                if (providers.startRecording) await providers.startRecording(recording);
            },
            rewriteQuestion: async question => ({ text: question + "?" }),
            generateDraft: async (mode, input) => providers.generateDraft?.(mode, input) || { text: "검토할 AI 초안" }
        }
    });
    const run = (uid, command, payload = {}) => service.dispatchLearning(uid, {
        command, payload: { sessionId: sid, ...payload }
    });
    const mutate = (uid, command, payload) => run(uid, command, { operationId: randomUUID(), ...payload });
    const start = () => run(teacher, "startLectureStt", { startedAt, recordingId });
    const callback = () => ({
        result: "COMPLETED", text: "첫 주제 두 번째 주제",
        segments: [{ start: 100, end: 3000, text: "첫 주제" }, { start: 9000, end: 9500, text: "두 번째 주제" }],
        params: { userdata: sent.userdata }
    });
    return { sid, teacher, student, stranger, major, topic, nextTopic, recordingId, session, service, run,
        mutate, start, callback, sent: () => sent, launches: () => launches };
}

test("recording submission is scoped to the owner and one upload; verified callback builds private topic parts", async () => {
    const f = await fixture();
    await assert.rejects(f.run(f.student, "startLectureStt", { recordingId: f.recordingId, startedAt: Date.now() }), {
        reason: "OWNER_REQUIRED"
    });
    await Promise.all([f.start(), f.start()]);
    assert.equal(f.launches(), 1);
    assert.equal(f.sent().path, `lecture-recordings/${f.sid}/${f.teacher}/${f.recordingId}.m4a`);
    const callback = f.callback();
    assert.equal(await f.service.acceptLectureResult({
        ...callback, params: { userdata: { ...callback.params.userdata, proof: "A".repeat(43) } }
    }), false);
    assert.equal(await f.service.acceptLectureResult(callback), true);
    assert.equal(await f.service.acceptLectureResult(callback), false);
    const ownerView = await f.run(f.teacher, "getLectureMaterial");
    assert.equal(ownerView.job.state, "READY");
    assert.equal(ownerView.parts[0].topicId, f.topic);
    assert.equal(ownerView.parts[1].topicId, f.nextTopic);
    const learnerView = await f.run(f.student, "getLectureMaterial");
    assert.equal(learnerView.material, null);
    assert.deepEqual(learnerView.parts, []);
    assert.equal(learnerView.job, null);
    await assert.rejects(f.run(f.stranger, "getLectureMaterial"), { reason: "MEMBERSHIP_REQUIRED" });
});

test("a timeout that may have reached CLOVA cannot submit a duplicate recording", async () => {
    const f = await fixture({ startRecording: async () => { throw new ProviderError("CLOVA_SPEECH", "TIMEOUT"); } });
    assert.equal((await f.start()).job.state, "PROCESSING");
    assert.equal((await f.start()).job.state, "PROCESSING");
    assert.equal(f.launches(), 1);
    assert.equal(await f.service.acceptLectureResult(f.callback()), true);
});

test("an imported recording can be transcribed without assigning it to unrelated lesson visits", async () => {
    const f = await fixture();
    await f.run(f.teacher, "startLectureStt", { recordingId: f.recordingId, startedAt: 0 });
    assert.equal(await f.service.acceptLectureResult({ ...f.callback(), result: "SUCCEEDED", progress: 100 }), true);
    const result = await f.run(f.teacher, "getLectureMaterial");
    assert.equal(result.job.state, "READY");
    assert.equal(result.parts.length, 1);
    assert.equal(result.parts[0].topicId, "");
    assert.equal(result.parts[0].text, "첫 주제\n두 번째 주제");
});

test("students see the published transcript version and note, while AI uses the selected topic source", async () => {
    let input;
    const f = await fixture({ generateDraft: (mode, value) => { input = value; return { text: "요약 원고" }; } });
    await f.start();
    await f.service.acceptLectureResult(f.callback());
    const initial = await f.run(f.teacher, "getLectureMaterial");
    const edit = { baseRevision: initial.material.revision, partId: initial.parts[0].id, topicId: f.topic, text: "교수 수정" };
    await f.mutate(f.teacher, "saveLecturePart", edit);
    await assert.rejects(f.mutate(f.teacher, "saveLecturePart", edit), { reason: "VERSION_CONFLICT" });
    const version = await f.mutate(f.teacher, "publishLecture", { baseRevision: edit.baseRevision + 1 });
    assert.equal(version.version, 1);
    assert.equal((await f.run(f.student, "getLectureMaterial")).parts[0].text, "교수 수정");
    await f.mutate(f.teacher, "saveLecturePart", { ...edit, baseRevision: edit.baseRevision + 1, text: "미공개 수정" });
    assert.equal((await f.run(f.student, "getLectureMaterial")).parts[0].text, "교수 수정");
    assert.equal((await f.run(f.teacher, "generateLearningDraft", { mode: "summary", topicId: f.topic })).text, "요약 원고");
    assert.equal(input.transcript, "미공개 수정");
    await assert.rejects(f.run(f.student, "generateLearningDraft", { mode: "summary", topicId: f.topic }), { reason: "OWNER_REQUIRED" });
    assert.equal((await f.run(f.student, "generateLearningDraft", { mode: "rewrite", text: "궁금해요" })).text, "궁금해요?");
    const draft = { baseRevision: 0, topicId: f.topic, summary: "선택 요약", supplement: "설명", publish: false };
    await f.mutate(f.teacher, "saveLearningNote", draft);
    assert.deepEqual((await f.run(f.student, "getLectureMaterial")).notes, []);
    await f.mutate(f.teacher, "saveLearningNote", { ...draft, baseRevision: 1, publish: true });
    assert.equal((await f.run(f.student, "getLectureMaterial")).notes[0].summary, "선택 요약");
});

test("quiz drafts and keys stay private; a student's attempt uses the version they opened", async () => {
    const f = await fixture();
    const item = { prompt: "조건부 확률은?", choices: ["1", "2", "3", "4"], correctIndex: 2, explanation: "첫 버전 해설" };
    const base = { topicId: f.topic, title: "복습 퀴즈", items: [item], baseRevision: 0 };
    await f.mutate(f.teacher, "saveLearningQuiz", base);
    assert.deepEqual((await f.run(f.student, "getLearningQuizzes")).drafts, []);
    await assert.rejects(f.run(f.student, "getLearningQuiz", { quizId: f.topic, version: 1 }), { reason: "QUIZ_NOT_FOUND" });
    await f.mutate(f.teacher, "saveLearningQuiz", { ...base, baseRevision: 1, publish: true });
    const visible = await f.run(f.student, "getLearningQuiz", { quizId: f.topic, version: 1 });
    assert.deepEqual(visible.items, [{ prompt: item.prompt, choices: item.choices }]);
    const studentDb = env.authenticatedContext(f.student).firestore();
    await assertFails(getDoc(doc(studentDb, `sessions/${f.sid}/quizKeys/${f.topic}_1`)));
    await f.mutate(f.teacher, "saveLearningQuiz", {
        ...base, baseRevision: 2, publish: true, items: [{ ...item, correctIndex: 0, explanation: "둘째 버전" }]
    });
    const attempt = { quizId: f.topic, version: 1, attemptId: randomUUID(), answers: [2] };
    const graded = await f.mutate(f.student, "submitLearningQuiz", attempt);
    assert.equal(graded.score, 1);
    assert.equal(graded.items[0].explanation, "첫 버전 해설");
    assert.equal((await f.mutate(f.student, "submitLearningQuiz", attempt)).id, graded.id);
    await assert.rejects(f.mutate(f.student, "submitLearningQuiz", { ...attempt, answers: [0] }), { reason: "OPERATION_REUSED" });
    assert.equal((await f.run(f.student, "getLearningQuizzes")).attempts.length, 1);
    await assertFails(getDoc(doc(env.authenticatedContext(f.teacher).firestore(),
        `users/${f.student}/lessonData/${f.sid}/attempts/${attempt.attemptId}`)));
});

test("only the teacher can create and inspect the immutable raw recording", async () => {
    const f = await fixture();
    const object = `lecture-recordings/${f.sid}/${f.teacher}/${f.recordingId}.m4a`;
    const teacherFile = ref(env.authenticatedContext(f.teacher).storage(), object);
    const studentFile = ref(env.authenticatedContext(f.student).storage(), object);
    const bytes = new Uint8Array([1, 2, 3]);
    await assertFails(uploadBytes(studentFile, bytes, { contentType: "audio/mp4" }));
    await assertFails(uploadBytes(teacherFile, bytes, { contentType: "text/plain" }));
    await assertSucceeds(uploadBytes(teacherFile, bytes, { contentType: "audio/mp4" }));
    await assertSucceeds(getMetadata(teacherFile));
    await assertFails(getMetadata(studentFile));
    await assertFails(uploadBytes(teacherFile, bytes, { contentType: "audio/mp4" }));
});

test("live subtopic jobs are independent, idempotent, and merge out-of-order results without losing edits", async () => {
    const sent = [];
    let aiInput;
    const f = await fixture({ startRecording: r => sent.push(r), generateDraft: (mode, input) => {
        aiInput = input; return { text: "대단원 요약" };
    } });
    await f.session.update({ status: "LIVE" });
    const first = { recordingId: randomUUID(), topicId: f.topic, startedAt: Date.now() - 30000, endedAt: Date.now() - 20000 };
    const second = { recordingId: randomUUID(), topicId: f.nextTopic, startedAt: Date.now() - 19000, endedAt: Date.now() - 10000 };
    await Promise.all([f.run(f.teacher, "startLectureStt", first), f.run(f.teacher, "startLectureStt", first)]);
    await f.run(f.teacher, "startLectureStt", second);
    assert.equal(sent.length, 2);
    const result = (i, text) => ({ result: "SUCCEEDED", progress: 100, text,
        segments: [{ start: 0, end: 5000, text }], params: { userdata: sent[i].userdata } });
    assert.equal(await f.service.acceptLectureResult(result(1, "둘째 대단원")), true);
    const view = await f.run(f.teacher, "getLectureMaterial");
    await f.mutate(f.teacher, "saveLecturePart", { baseRevision: view.material.revision,
        partId: view.parts[0].id, topicId: f.nextTopic, text: "검토한 둘째 대단원" });
    await f.mutate(f.teacher, "publishLecture", { baseRevision: view.material.revision + 1 });
    assert.equal(await f.service.acceptLectureResult(result(0, "첫째 대단원")), true);
    assert.equal(await f.service.acceptLectureResult(result(0, "중복 결과")), false);
    const merged = await f.run(f.teacher, "getLectureMaterial");
    assert.deepEqual(merged.parts.map(p => p.text), ["첫째 대단원", "검토한 둘째 대단원"]);
    assert.deepEqual(merged.parts.map(p => p.topicId), [f.topic, f.nextTopic]);
    assert.deepEqual(merged.parts.map(p => p.id), ["0000", "0001"]);
    assert.equal(merged.jobs.filter(j => j.state === "READY").length, 2);
    assert.deepEqual((await f.run(f.student, "getLectureMaterial")).parts.map(p => p.text), ["검토한 둘째 대단원"]);
    assert.deepEqual((await f.run(f.student, "getLectureMaterial")).jobs, []);
    await f.run(f.teacher, "generateLearningDraft", { mode: "summary", topicId: f.topic });
    assert.equal(aiInput.transcript, "첫째 대단원");
    await f.run(f.teacher, "startLectureStt", first);
    assert.equal(sent.length, 2);
});

test("unit validation, failed jobs, and post-class final chunks cannot erase existing transcripts", async () => {
    const sent = [];
    const f = await fixture({ startRecording: r => sent.push(r) });
    await f.session.update({ status: "LIVE" });
    const chunk = { recordingId: randomUUID(), topicId: f.topic, startedAt: Date.now() - 10000, endedAt: Date.now() - 1000 };
    await assert.rejects(f.start(), { reason: "LESSON_NOT_ENDED" });
    await assert.rejects(f.run(f.teacher, "startLectureStt", { ...chunk, endedAt: chunk.startedAt }), { reason: "INVALID_RECORDING_TIME" });
    await f.session.collection("topics").doc(f.nextTopic).update({ parentTopicId: null });
    await assert.rejects(f.run(f.teacher, "startLectureStt", { ...chunk, topicId: f.nextTopic }), { reason: "INVALID_TOPIC" });
    await f.run(f.teacher, "startLectureStt", chunk);
    await f.service.acceptLectureResult({ result: "SUCCEEDED", progress: 100, text: "보존할 원문", segments: [],
        params: { userdata: sent[0].userdata } });
    await f.session.update({ status: "ENDED" });
    const last = { ...chunk, recordingId: randomUUID() };
    await f.run(f.teacher, "startLectureStt", last);
    await f.service.acceptLectureResult({ result: "FAILED", params: { userdata: sent[1].userdata } });
    assert.equal((await f.run(f.teacher, "getLectureMaterial")).parts[0].text, "보존할 원문");
    await f.run(f.teacher, "startLectureStt", last);
    await f.service.acceptLectureResult({ result: "SUCCEEDED", progress: 100, text: "마지막 원문", segments: [],
        params: { userdata: sent[2].userdata } });
    assert.equal((await f.run(f.teacher, "getLectureMaterial")).parts.length, 2);
});

const quizItem = { prompt: "조건부 확률은?", choices: ["1", "2", "3", "4"], correctIndex: 2, explanation: "조건 사건을 기준으로 계산해요." };
async function publishReportQuiz(f, topicId = f.topic, baseRevision = 0) {
    await f.mutate(f.teacher, "saveLearningQuiz", {
        topicId, title: "익명 답안 테스트", items: [quizItem], baseRevision, publish: true
    });
}

test("anonymous quiz reports redact identity, group retakes and keep immutable grading versions", async () => {
    const f = await fixture();
    await publishReportQuiz(f);
    const attempt = { quizId: f.topic, version: 1, attemptId: randomUUID(), answers: [2] };
    await f.mutate(f.student, "submitLearningQuiz", attempt);
    await f.mutate(f.student, "submitLearningQuiz", attempt);
    await f.mutate(f.student, "submitLearningQuiz", { ...attempt, attemptId: randomUUID(), answers: [0] });
    const another = randomUUID();
    await f.session.collection("members").doc(another).set({ state: "ACTIVE" });
    await f.mutate(another, "submitLearningQuiz", { ...attempt, attemptId: randomUUID() });
    const report = await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic });
    assert.equal(report.quiz.version, 1);
    assert.equal(report.responses.length, 3);
    assert.equal(report.nextCursor, "");
    const aliases = report.responses.map(r => r.pseudonym);
    assert.equal(new Set(aliases).size, 2);
    const repeated = aliases.find(alias => aliases.filter(a => a === alias).length === 2);
    assert.ok(repeated);
    assert.deepEqual(report.responses.filter(r => r.pseudonym === repeated).map(r => r.score).sort(), [0, 1]);
    for (const row of report.responses) {
        assert.deepEqual(Object.keys(row).sort(), ["id", "pseudonym", "score", "total"]);
        assert.match(row.id, /^[a-f0-9]{64}$/);
        const detail = await f.run(f.teacher, "getAnonymousQuizResponse", {
            quizId: f.topic, version: 1, responseId: row.id
        });
        assert.equal(detail.items[0].correctIndex, 2);
        assert.equal(detail.items[0].explanation, quizItem.explanation);
        assert.equal(detail.score, row.score);
        for (const identity of [f.student, another, attempt.attemptId, "answersHash", "submittedAt", "secret"])
            assert.equal(JSON.stringify(detail).includes(identity), false, identity);
    }
    assert.equal(JSON.stringify(report).includes(f.student), false);
    await publishReportQuiz(f, f.nextTopic);
    await f.mutate(f.student, "submitLearningQuiz", { ...attempt, quizId: f.nextTopic, attemptId: randomUUID() });
    const otherQuiz = await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.nextTopic });
    assert.notEqual(otherQuiz.responses[0].pseudonym, repeated);
    await assert.rejects(f.run(f.teacher, "getAnonymousQuizResponse", {
        quizId: f.nextTopic, version: 1, responseId: report.responses[0].id
    }), { reason: "RESPONSE_NOT_FOUND" });
    await publishReportQuiz(f, f.topic, 1);
    await f.mutate(f.student, "submitLearningQuiz", { ...attempt, version: 2, attemptId: randomUUID() });
    const latest = await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic });
    assert.equal(latest.quiz.version, 2);
    assert.equal(latest.responses.length, 1);
    assert.equal(latest.responses[0].pseudonym, repeated);
    assert.equal((await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic, version: 1 })).responses.length, 3);
});

test("anonymous reporting is professor-only; mobile clients cannot read identities, secrets or raw reports", async () => {
    const f = await fixture();
    await publishReportQuiz(f);
    const attemptId = randomUUID();
    await f.mutate(f.student, "submitLearningQuiz", { quizId: f.topic, version: 1, attemptId, answers: [2] });
    for (const uid of [f.student, f.stranger]) {
        await assert.rejects(f.run(uid, "getAnonymousQuizResponses", { quizId: f.topic }), { reason: "OWNER_REQUIRED" });
        await assert.rejects(f.run(uid, "getAnonymousQuizResponse", {
            quizId: f.topic, version: 1, responseId: "0".repeat(64)
        }), { reason: "OWNER_REQUIRED" });
    }
    const list = await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic });
    const root = f.session.collection("quizReports").doc(f.topic);
    const row = root.collection("versions").doc("1").collection("submissions").doc(list.responses[0].id);
    // Even if storage gains identity fields later, the API must return only its allowlist.
    await row.update({ uid: f.student, email: "private@example.test", authorUid: f.student });
    const detail = await f.run(f.teacher, "getAnonymousQuizResponse", {
        quizId: f.topic, version: 1, responseId: row.id
    });
    assert.deepEqual(Object.keys(detail).sort(), ["id", "items", "pseudonym", "score", "total"]);
    for (const uid of [f.teacher, f.student, f.stranger]) {
        const client = env.authenticatedContext(uid).firestore();
        await assertFails(getDoc(doc(client, root.path)));
        await assertFails(getDoc(doc(client, row.path)));
        if (uid !== f.student) await assertFails(getDoc(doc(client, `users/${f.student}/lessonData/${f.sid}/attempts/${attemptId}`)));
    }
    await assertSucceeds(getDoc(doc(env.authenticatedContext(f.student).firestore(),
        `users/${f.student}/lessonData/${f.sid}/attempts/${attemptId}`)));
    await f.session.update({ deletedAt: Timestamp.now() });
    await assert.rejects(f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic }), { reason: "NOT_FOUND" });
    await assert.rejects(f.run(f.teacher, "getAnonymousQuizResponse", {
        quizId: f.topic, version: 1, responseId: row.id
    }), { reason: "NOT_FOUND" });
});

test("legacy attempts import once, paginate without duplicates at tied timestamps and do not alter personal results", async () => {
    const f = await fixture();
    await publishReportQuiz(f);
    const personal = db.collection(`users/${f.student}/lessonData/${f.sid}/attempts`);
    const now = Timestamp.now();
    const batch = db.batch();
    for (let i = 0; i < 45; i++) {
        const id = randomUUID();
        batch.create(personal.doc(id), { id, quizId: f.topic, version: 1, title: "이전 답안",
            items: [{ ...quizItem, selected: i % 4 }], score: i % 4 === 2 ? 1 : 0, submittedAt: now, answersHash: "old-hash" });
    }
    await batch.commit();
    const before = (await personal.get()).docs.map(d => [d.id, d.data()]);
    const seen = new Set();
    let cursor = "", pages = 0;
    do {
        const result = await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic, version: 1, cursor });
        assert.ok(result.responses.length <= 20);
        for (const row of result.responses) { assert.equal(seen.has(row.id), false); seen.add(row.id); }
        cursor = result.nextCursor;
        pages++;
    } while (cursor && pages < 5);
    assert.equal(pages, 3);
    assert.equal(seen.size, 45);
    assert.deepEqual((await personal.get()).docs.map(d => [d.id, d.data()]), before);
    const root = f.session.collection("quizReports").doc(f.topic);
    const migratedAt = (await root.get()).data().legacyImportedAt;
    await f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic });
    assert.equal((await root.get()).data().legacyImportedAt, migratedAt);
    await f.mutate(f.student, "submitLearningQuiz", { quizId: f.topic, version: 1, attemptId: randomUUID(), answers: [2] });
    assert.equal((await root.collection("versions/1/submissions").count().get()).data().count, 46);
    for (const payload of [{ cursor: "bad" }, { cursor: "0".repeat(64) }, { version: 0 }, { version: 2 }])
        await assert.rejects(f.run(f.teacher, "getAnonymousQuizResponses", { quizId: f.topic, ...payload }));
});


test("AI answers use the question major and its child sources without changing or publishing an answer", async () => {
    let generated;
    const f = await fixture({ generateDraft: (mode, input) => {
        generated = { mode, input }; return { text: "교수 검토용 답변" };
    } });
    await f.session.collection("topics").doc(f.major).set({ title: "확률 기초", parentTopicId: null, deletedAt: null });
    const other = randomUUID();
    await f.session.collection("topics").doc(other).set({ title: "다른 대주제", parentTopicId: null, deletedAt: null });
    await f.start();
    await f.service.acceptLectureResult(f.callback());
    const material = await f.run(f.teacher, "getLectureMaterial");
    await f.session.collection("materialDrafts").doc("lecture").collection("revisions")
        .doc(material.material.sourceId).collection("parts").doc("0002")
        .set({ id: "0002", topicId: other, text: "다른 대주제의 비관련 원문" });
    await f.session.collection("learningNoteDrafts").doc(f.topic)
        .set({ topicId: f.topic, summary: "첫 소주제 요약", supplement: "첫 소주제 보충" });
    await f.session.collection("learningNoteDrafts").doc(f.nextTopic)
        .set({ topicId: f.nextTopic, summary: "둘째 소주제 요약", supplement: "둘째 소주제 보충" });
    await f.session.collection("learningNoteDrafts").doc(other)
        .set({ topicId: other, summary: "포함하면 안 되는 요약" });
    const questionId = randomUUID();
    const question = f.session.collection("questions").doc(questionId);
    await question.set({ topicId: f.major, text: "두 소주제의 차이는 무엇인가요?", status: "SUBMITTED",
        authorUid: f.student, answerVersion: 0, deletedAt: null });
    const result = await f.run(f.teacher, "generateLearningDraft", { mode: "answer", questionId, topicId: other });
    assert.equal(result.text, "교수 검토용 답변");
    assert.equal(generated.mode, "answer");
    assert.equal(generated.input.topic, "확률 기초");
    assert.equal(generated.input.question, "두 소주제의 차이는 무엇인가요?");
    assert.equal(generated.input.transcript, "첫 주제\n두 번째 주제");
    assert.match(generated.input.summary, /첫 소주제 요약/);
    assert.match(generated.input.summary, /둘째 소주제 요약/);
    assert.doesNotMatch(generated.input.summary, /포함하면 안/);
    assert.match(generated.input.supplement, /첫 소주제 보충/);
    assert.match(generated.input.supplement, /둘째 소주제 보충/);
    assert.equal((await question.get()).data().answerVersion, 0);
    assert.equal((await f.session.collection("publicQna").get()).size, 0);
    await assert.rejects(f.run(f.student, "generateLearningDraft", { mode: "answer", questionId }), { reason: "OWNER_REQUIRED" });
    await question.update({ deletedAt: Timestamp.now() });
    await assert.rejects(f.run(f.teacher, "generateLearningDraft", { mode: "answer", questionId }), { reason: "NOT_FOUND" });
});

test("AI child answers stay scoped while summaries and quizzes still require a child topic", async () => {
    let generated;
    const f = await fixture({ generateDraft: (mode, input) => {
        generated = input; return { text: "소주제 답변" };
    } });
    await f.session.collection("topics").doc(f.major).set({ title: "대주제", parentTopicId: null, deletedAt: null });
    await f.start();
    await f.service.acceptLectureResult(f.callback());
    const questionId = randomUUID();
    await f.session.collection("questions").doc(questionId).set({ topicId: f.topic, text: "첫 소주제 질문", deletedAt: null });
    assert.equal((await f.run(f.teacher, "generateLearningDraft", { mode: "answer", questionId })).text, "소주제 답변");
    assert.equal(generated.transcript, "첫 주제");
    for (const mode of ["summary", "supplement", "quiz"]) {
        await assert.rejects(f.run(f.teacher, "generateLearningDraft", { mode, topicId: f.major }), { reason: "INVALID_TOPIC" });
    }
});
