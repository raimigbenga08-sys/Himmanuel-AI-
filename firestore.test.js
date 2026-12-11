const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_creator_123";
const BOB_UID = "bob_creator_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validProjectPayload(uid, overrides = {}) {
  const past = new Date(Date.now() - 5000);
  return {
    userId: uid,
    title: "Weekly AI Productivity Hacks",
    prompt: "Create a 2-minute engaging explainer on 5 free AI workflows for creators",
    durationSeconds: 120,
    aspectRatio: "PORTRAIT_9_16",
    visualStyle: "Cinematic Realism",
    socialCaption: "5 free AI workflows I use every week to save 10 hours!",
    hashtags: ["#AICreator", "#Productivity", "#TechTips"],
    scenesJson: JSON.stringify([
      {
        index: 0,
        durationSec: 10,
        narration: "Stop paying for bloated video tools.",
        caption: "Stop paying for bloated video tools",
        visualPrompt: "Minimalist neon desk setup",
        motion: "ZOOM_IN"
      }
    ]),
    sceneCount: 12,
    voiceoverEnabled: true,
    captionsEnabled: true,
    status: "DRAFT",
    createdAt: past,
    updatedAt: past,
    ...overrides,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user: cannot list, get, or create projects", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("projects").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_1").set(
      validProjectPayload(ALICE_UID)
    )
  );
});

test("Authenticated owner: valid Kotlin create, list query, partial updates, and delete succeed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const projectsRef = aliceDb.collection("users").doc(ALICE_UID).collection("projects");

  // Empty collection list succeeds
  await assertSucceeds(projectsRef.orderBy("createdAt", "desc").get());

  // Create without @DocumentId `id` field
  await assertSucceeds(projectsRef.doc("proj_1").set(validProjectPayload(ALICE_UID)));

  // List query matching Kotlin repository
  await assertSucceeds(projectsRef.orderBy("createdAt", "desc").get());

  // Partial update: edit storyboard/status
  await assertSucceeds(
    projectsRef.doc("proj_1").update({
      title: "Updated 2-Min AI Video",
      status: "RENDERED",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Partial update: mark posted with optional postedPlatform
  await assertSucceeds(
    projectsRef.doc("proj_1").update({
      status: "POSTED",
      postedPlatform: "Instagram Reels",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Delete own project
  await assertSucceeds(projectsRef.doc("proj_1").delete());
});

test("Cross-user isolation: Alice cannot read, write, or delete Bob's projects", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore()
      .collection("users").doc(BOB_UID)
      .collection("projects").doc("bob_proj_1")
      .set(validProjectPayload(BOB_UID));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobProjects = aliceDb.collection("users").doc(BOB_UID).collection("projects");

  await assertFails(bobProjects.get());
  await assertFails(bobProjects.doc("bob_proj_1").get());
  await assertFails(bobProjects.doc("bob_proj_1").update({ title: "Hijacked", updatedAt: new Date(Date.now() - 500) }));
  await assertFails(bobProjects.doc("bob_proj_1").delete());
  await assertFails(bobProjects.doc("injected").set(validProjectPayload(ALICE_UID)));
});

test("Validation & security bounds: reject ghost fields, @DocumentId id key, bad duration, future timestamps, and immutable field mutation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const projectsRef = aliceDb.collection("users").doc(ALICE_UID).collection("projects");

  // Reject ghost field
  await assertFails(
    projectsRef.doc("bad_ghost").set(validProjectPayload(ALICE_UID, { isPremium: true }))
  );

  // Reject explicit 'id' field when @DocumentId is used
  await assertFails(
    projectsRef.doc("bad_id_field").set(validProjectPayload(ALICE_UID, { id: "bad_id_field" }))
  );

  // Reject duration > 120s
  await assertFails(
    projectsRef.doc("bad_duration").set(validProjectPayload(ALICE_UID, { durationSeconds: 180 }))
  );

  // Reject future timestamp
  await assertFails(
    projectsRef.doc("bad_time").set(validProjectPayload(ALICE_UID, { createdAt: new Date(Date.now() + 60000) }))
  );

  // Reject spoofed userId inside Alice's own subcollection
  await assertFails(
    projectsRef.doc("bad_uid").set(validProjectPayload(BOB_UID))
  );

  // Create valid doc, then test immutable createdAt & userId mutation rejection
  await assertSucceeds(projectsRef.doc("proj_immutable").set(validProjectPayload(ALICE_UID)));
  await assertFails(
    projectsRef.doc("proj_immutable").update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );
  await assertFails(
    projectsRef.doc("proj_immutable").update({
      userId: BOB_UID,
      updatedAt: new Date(Date.now() - 100),
    })
  );
});
