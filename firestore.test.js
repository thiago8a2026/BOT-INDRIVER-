const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ADMIN_EMAIL = "cm2026enero@gmail.com";
const ADMIN_UID = "admin_uid_001";
const ALICE_UID = "driver_alice_001";
const BOB_UID = "driver_bob_002";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function adminDb() {
  return testEnv
    .authenticatedContext(ADMIN_UID, {
      email: ADMIN_EMAIL,
      email_verified: true,
    })
    .firestore();
}

function userDb(uid, email = `${uid}@gmail.com`, verified = true) {
  return testEnv
    .authenticatedContext(uid, {
      email,
      email_verified: verified,
    })
    .firestore();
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

test("Unauthenticated and unverified users cannot read or write licenses", async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  const unverifiedAdmin = userDb("spoof_uid", ADMIN_EMAIL, false);

  await assertFails(unauth.collection("licenses").get());
  await assertFails(unauth.collection("licenses").doc("ANT-7D01-TEST").get());
  await assertFails(
    unverifiedAdmin.collection("licenses").doc("ANT-7D01-TEST").set({
      code: "ANT-7D01-TEST",
      durationType: "7d",
      durationLabel: "7 días",
      status: "active",
      createdByEmail: ADMIN_EMAIL,
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Admin can create, list, pause, extend, and revoke codes; regular user cannot create or list", async () => {
  const adb = adminDb();
  const alice = userDb(ALICE_UID, "alice@gmail.com", true);
  const now = new Date(Date.now() - 1000);

  await assertSucceeds(
    adb.collection("licenses").doc("ANT-7D01-AAAA").set({
      code: "ANT-7D01-AAAA",
      durationType: "7d",
      durationLabel: "7 días",
      status: "active",
      createdByEmail: ADMIN_EMAIL,
      createdAt: now,
      updatedAt: now,
      activatedAt: null,
      expiresAt: null,
      boundUserId: null,
      boundEmail: null,
      boundDeviceId: null,
      note: "Prueba 7d",
    })
  );

  await assertSucceeds(
    adb.collection("licenses").doc("ANT-FOREVER-01").set({
      code: "ANT-FOREVER-01",
      durationType: "forever",
      durationLabel: "Para siempre",
      status: "active",
      createdByEmail: ADMIN_EMAIL,
      createdAt: now,
      updatedAt: now,
      activatedAt: null,
      expiresAt: null,
      boundUserId: null,
      boundEmail: null,
      boundDeviceId: null,
      note: "",
    })
  );

  // Admin can list all codes
  await assertSucceeds(adb.collection("licenses").orderBy("createdAt", "desc").get());

  // Admin can pause & extend & revoke
  await assertSucceeds(
    adb.collection("licenses").doc("ANT-7D01-AAAA").update({
      status: "paused",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertSucceeds(
    adb.collection("licenses").doc("ANT-7D01-AAAA").update({
      status: "active",
      expiresAt: new Date(Date.now() + 30 * 86400 * 1000),
      updatedAt: new Date(Date.now() - 300),
    })
  );
  await assertSucceeds(
    adb.collection("licenses").doc("ANT-7D01-AAAA").update({
      status: "revoked",
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Regular user CANNOT list all codes or create codes
  await assertFails(alice.collection("licenses").get());
  await assertFails(
    alice.collection("licenses").doc("ANT-HACK-9999").set({
      code: "ANT-HACK-9999",
      durationType: "forever",
      durationLabel: "Para siempre",
      status: "active",
      createdByEmail: ADMIN_EMAIL,
      createdAt: now,
      updatedAt: now,
    })
  );
});

test("Driver can claim active code once, cannot forge expiry or steal another driver's code", async () => {
  const adb = adminDb();
  const alice = userDb(ALICE_UID, "alice@gmail.com", true);
  const bob = userDb(BOB_UID, "bob@gmail.com", true);
  const created = new Date(Date.now() - 5000);

  await assertSucceeds(
    adb.collection("licenses").doc("ANT-1M01-BBBB").set({
      code: "ANT-1M01-BBBB",
      durationType: "1m",
      durationLabel: "1 mes",
      status: "active",
      createdByEmail: ADMIN_EMAIL,
      createdAt: created,
      updatedAt: created,
      activatedAt: null,
      expiresAt: null,
      boundUserId: null,
      boundEmail: null,
      boundDeviceId: null,
      note: "",
    })
  );

  // Reject forged expiry far beyond 1 month (e.g. 200 days)
  await assertFails(
    alice.collection("licenses").doc("ANT-1M01-BBBB").update({
      boundUserId: ALICE_UID,
      boundEmail: "alice@gmail.com",
      boundDeviceId: "dev_alice_1",
      activatedAt: new Date(Date.now() - 1000),
      expiresAt: new Date(Date.now() + 200 * 86400 * 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Valid claim by Alice (30 days) succeeds
  const validExpiry = new Date(Date.now() + 30 * 86400 * 1000);
  await assertSucceeds(
    alice.collection("licenses").doc("ANT-1M01-BBBB").update({
      boundUserId: ALICE_UID,
      boundEmail: "alice@gmail.com",
      boundDeviceId: "dev_alice_1",
      activatedAt: new Date(Date.now() - 1000),
      expiresAt: validExpiry,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Bob CANNOT hijack Alice's claimed code
  await assertFails(
    bob.collection("licenses").doc("ANT-1M01-BBBB").update({
      boundUserId: BOB_UID,
      boundEmail: "bob@gmail.com",
      boundDeviceId: "dev_bob_1",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Alice CANNOT rebind from a different device
  await assertFails(
    alice.collection("licenses").doc("ANT-1M01-BBBB").update({
      boundDeviceId: "dev_alice_OTHER",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Same user + same device re-sync succeeds
  await assertSucceeds(
    alice.collection("licenses").doc("ANT-1M01-BBBB").update({
      updatedAt: new Date(Date.now() - 400),
    })
  );
});

test("Paused or revoked codes cannot be claimed", async () => {
  const adb = adminDb();
  const alice = userDb(ALICE_UID, "alice@gmail.com", true);
  const created = new Date(Date.now() - 5000);

  await assertSucceeds(
    adb.collection("licenses").doc("ANT-PAUS-1111").set({
      code: "ANT-PAUS-1111",
      durationType: "7d",
      durationLabel: "7 días",
      status: "paused",
      createdByEmail: ADMIN_EMAIL,
      createdAt: created,
      updatedAt: created,
      activatedAt: null,
      expiresAt: null,
      boundUserId: null,
      boundEmail: null,
      boundDeviceId: null,
      note: "",
    })
  );

  await assertFails(
    alice.collection("licenses").doc("ANT-PAUS-1111").update({
      boundUserId: ALICE_UID,
      boundEmail: "alice@gmail.com",
      boundDeviceId: "dev_alice_1",
      activatedAt: new Date(Date.now() - 1000),
      expiresAt: new Date(Date.now() + 7 * 86400 * 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("User profile document is strictly isolated per uid", async () => {
  const alice = userDb(ALICE_UID, "alice@gmail.com", true);
  const bob = userDb(BOB_UID, "bob@gmail.com", true);

  await assertSucceeds(
    alice.collection("users").doc(ALICE_UID).set({
      uid: ALICE_UID,
      email: "alice@gmail.com",
      displayName: "Alice",
      activeLicenseCode: "ANT-1M01-BBBB",
      deviceId: "dev_alice_1",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(bob.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bob.collection("users").doc(ALICE_UID).set({
      uid: ALICE_UID,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(alice.collection("users").get());
});

test("Driver can claim a forever license with null expiresAt", async () => {
  const adb = adminDb();
  const alice = userDb(ALICE_UID, "alice@gmail.com", true);
  const created = new Date(Date.now() - 5000);

  await assertSucceeds(
    adb.collection("licenses").doc("ANT-FORV-8888").set({
      code: "ANT-FORV-8888",
      durationType: "forever",
      durationLabel: "Para siempre",
      status: "active",
      createdByEmail: ADMIN_EMAIL,
      createdAt: created,
      updatedAt: created,
      activatedAt: null,
      expiresAt: null,
      boundUserId: null,
      boundEmail: null,
      boundDeviceId: null,
      note: "Vitalicia",
    })
  );

  await assertSucceeds(
    alice.collection("licenses").doc("ANT-FORV-8888").update({
      boundUserId: ALICE_UID,
      boundEmail: "alice@gmail.com",
      boundDeviceId: "dev_alice_1",
      activatedAt: new Date(Date.now() - 1000),
      expiresAt: null,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject tampering expiresAt on forever license
  await assertFails(
    alice.collection("licenses").doc("ANT-FORV-8888").update({
      expiresAt: new Date(Date.now() + 86400 * 1000),
      updatedAt: new Date(Date.now() - 500),
    })
  );
});
