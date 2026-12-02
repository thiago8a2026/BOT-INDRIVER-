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

test("Non-admin users cannot list, create, or delete tokens", async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  const regularUser = userDb("user_1", "driver@gmail.com", true);
  const unverifiedAdmin = userDb("spoof_uid", ADMIN_EMAIL, false);
  const now = new Date(Date.now() - 1000);
  const exp = new Date(Date.now() + 7 * 86400 * 1000);

  await assertFails(unauth.collection("tokens").get());
  await assertFails(regularUser.collection("tokens").get());
  await assertFails(unverifiedAdmin.collection("tokens").get());

  await assertFails(
    unauth.collection("tokens").doc("ANTHI-8492").set({
      codigo: "ANTHI-8492",
      diasDuracion: 7,
      fechaCreacion: now,
      fechaExpiracion: exp,
      estado: "activo",
      deviceId: null,
    })
  );

  await assertFails(
    unverifiedAdmin.collection("tokens").doc("ANTHI-8492").set({
      codigo: "ANTHI-8492",
      diasDuracion: 7,
      fechaCreacion: now,
      fechaExpiracion: exp,
      estado: "activo",
      deviceId: null,
    })
  );
});

test("Admin can create, list, block, extend, and delete tokens", async () => {
  const adb = adminDb();
  const now = new Date(Date.now() - 1000);
  const exp = new Date(Date.now() + 15 * 86400 * 1000);

  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-8492").set({
      codigo: "ANTHI-8492",
      diasDuracion: 15,
      fechaCreacion: now,
      fechaExpiracion: exp,
      estado: "activo",
      deviceId: null,
    })
  );

  await assertSucceeds(adb.collection("tokens").orderBy("fechaCreacion", "desc").get());

  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-8492").update({
      estado: "bloqueado",
    })
  );

  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-8492").update({
      estado: "activo",
      diasDuracion: 30,
      fechaExpiracion: new Date(Date.now() + 30 * 86400 * 1000),
    })
  );

  await assertSucceeds(adb.collection("tokens").doc("ANTHI-8492").delete());
});

test("APK can get exact token and bind deviceId once; cannot rebind or mutate estado/expiry", async () => {
  const adb = adminDb();
  const apkClient = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 1000);
  const exp = new Date(Date.now() + 7 * 86400 * 1000);

  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-7D01").set({
      codigo: "ANTHI-7D01",
      diasDuracion: 7,
      fechaCreacion: now,
      fechaExpiracion: exp,
      estado: "activo",
      deviceId: null,
    })
  );

  // Exact lookup succeeds
  await assertSucceeds(apkClient.collection("tokens").doc("ANTHI-7D01").get());

  // Cannot modify fechaExpiracion or estado from APK
  await assertFails(
    apkClient.collection("tokens").doc("ANTHI-7D01").update({
      deviceId: "android_id_001",
      fechaExpiracion: new Date(Date.now() + 365 * 86400 * 1000),
    })
  );
  await assertFails(
    apkClient.collection("tokens").doc("ANTHI-7D01").update({
      deviceId: "android_id_001",
      estado: "bloqueado",
    })
  );

  // First device binding succeeds
  await assertSucceeds(
    apkClient.collection("tokens").doc("ANTHI-7D01").update({
      deviceId: "android_id_001",
    })
  );

  // Second phone cannot overwrite deviceId
  await assertFails(
    apkClient.collection("tokens").doc("ANTHI-7D01").update({
      deviceId: "android_id_002",
    })
  );

  // Admin can release deviceId
  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-7D01").update({
      deviceId: null,
    })
  );
});

test("Expired or blocked tokens cannot be bound by APK", async () => {
  const adb = adminDb();
  const apkClient = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 5000);

  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-EXP1").set({
      codigo: "ANTHI-EXP1",
      diasDuracion: 1,
      fechaCreacion: now,
      fechaExpiracion: new Date(Date.now() - 1000),
      estado: "activo",
      deviceId: null,
    })
  );

  await assertSucceeds(
    adb.collection("tokens").doc("ANTHI-BLK1").set({
      codigo: "ANTHI-BLK1",
      diasDuracion: 7,
      fechaCreacion: now,
      fechaExpiracion: new Date(Date.now() + 7 * 86400 * 1000),
      estado: "bloqueado",
      deviceId: null,
    })
  );

  await assertFails(
    apkClient.collection("tokens").doc("ANTHI-EXP1").update({
      deviceId: "android_id_001",
    })
  );
  await assertFails(
    apkClient.collection("tokens").doc("ANTHI-BLK1").update({
      deviceId: "android_id_001",
    })
  );
});
