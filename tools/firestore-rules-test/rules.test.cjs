/*
 * Evaluates docs/firestore.rules against the Firestore emulator.
 *
 * Run with tools/firestore-rules-test/run.ps1, which starts the emulator and
 * points this script at it. The cases mirror what the app writes: the profile
 * document, a live record, a metadata-only tombstone, the retention delete, and
 * the two things that must stay impossible (writing in another user's subtree,
 * hard-deleting a live record).
 */
const fs = require('fs');
const path = require('path');
const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require('@firebase/rules-unit-testing');
const {
  doc,
  setDoc,
  updateDoc,
  deleteDoc,
  collection,
  getDocs,
  serverTimestamp,
} = require('firebase/firestore');

const RULES = fs.readFileSync(path.join(__dirname, '..', '..', 'docs', 'firestore.rules'), 'utf8');
const PROJECT = 'voicechat-rules-test';
const HOST = process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8081';

let failures = 0;
// Accepts either a boolean or a promise, and prints the error that made a case
// fail instead of swallowing it.
async function check(name, value) {
  try {
    const ok = await value;
    if (ok) {
      console.log(`  ok   ${name}`);
    } else {
      failures += 1;
      console.log(`  FAIL ${name}`);
    }
  } catch (error) {
    failures += 1;
    console.log(`  FAIL ${name} — ${error && error.message ? error.message : error}`);
  }
}

async function run() {
  const [host, port] = HOST.split(':');
  const env = await initializeTestEnvironment({
    projectId: PROJECT,
    firestore: { host, port: Number(port), rules: RULES },
  });

  const alice = env.authenticatedContext('alice').firestore();
  const bob = env.authenticatedContext('bob').firestore();

  const now = Date.now();
  const device = (at) => ({
    name: 'Pixel 10',
    platform: 'android',
    registeredAt: at,
    lastSeenAt: at,
  });

  // --- profile -----------------------------------------------------------
  const profile = (email, displayName, at) => ({
    createdAt: at,
    lastSeenAt: at,
    devices: { 'device-a': device(at) },
    ...(email ? { email } : {}),
    ...(displayName ? { displayName } : {}),
  });

  await check(
    'profile create without email is allowed',
    await assertSucceeds(setDoc(doc(alice, 'users/alice'), profile(null, null, now))).then(() => true, () => false),
  );

  await check(
    'profile update may change the Google name and email',
    await assertSucceeds(
      updateDoc(doc(alice, 'users/alice'), { email: 'alice@example.com', displayName: 'Alice B' }),
    ).then(() => true, () => false),
  );

  await check(
    'profile update may change them again (the account changed in Google)',
    await assertSucceeds(
      updateDoc(doc(alice, 'users/alice'), {
        email: 'alice.new@example.com',
        displayName: 'Alice Brown',
        lastSeenAt: now + 1000,
      }),
    ).then(() => true, () => false),
  );

  await check(
    'profile update cannot rewrite createdAt',
    await assertFails(
      updateDoc(doc(alice, 'users/alice'), { createdAt: 1 }),
    ).then(() => true, () => false),
  );

  await check(
    'profile update cannot set an unbounded email',
    await assertFails(
      updateDoc(doc(alice, 'users/alice'), { email: 'x'.repeat(400) }),
    ).then(() => true, () => false),
  );

  await check(
    'another user cannot write the profile',
    await assertFails(setDoc(doc(bob, 'users/alice'), profile(null, null, now))).then(() => true, () => false),
  );

  // --- chats -------------------------------------------------------------
  const chatPath = 'users/alice/modes/assistant/chats/chat-1';
  const liveChat = {
    id: 'chat-1',
    title: 'Groceries',
    createdAt: now,
    updatedAt: now,
    updatedBy: 'device-a',
    deleted: false,
    preview: 'milk',
    schemaVersion: 1,
    serverUpdatedAt: serverTimestamp(),
  };

  await check(
    'a live chat is written',
    await assertSucceeds(setDoc(doc(alice, chatPath), liveChat)).then(() => true, () => false),
  );

  const { title: _omittedTitle, ...chatWithoutTitle } = liveChat;
  await check(
    'a live chat without a title is refused',
    await assertFails(
      setDoc(doc(alice, 'users/alice/modes/assistant/chats/chat-2'), {
        ...chatWithoutTitle,
        id: 'chat-2',
      }),
    ).then(() => true, () => false),
  );

  const tombstone = {
    id: 'chat-1',
    updatedAt: now + 5000,
    updatedBy: 'device-a',
    deleted: true,
    schemaVersion: 1,
    serverUpdatedAt: serverTimestamp(),
  };

  await check(
    'a metadata-only tombstone is written',
    await assertSucceeds(setDoc(doc(alice, chatPath), tombstone)).then(() => true, () => false),
  );

  await check(
    'a "tombstone" carrying an unbounded body is refused',
    await assertFails(
      setDoc(doc(alice, chatPath), {
        ...tombstone,
        updatedAt: now + 6000,
        big1: 'x'.repeat(1000),
        big2: 'y'.repeat(1000),
        big3: 'z'.repeat(1000),
      }),
    ).then(() => true, () => false),
  );

  await check(
    'a tombstone can be deleted (retention)',
    await assertSucceeds(deleteDoc(doc(alice, chatPath))).then(() => true, () => false),
  );

  // --- deleting a live record must stay impossible -----------------------
  const livePath = 'users/alice/modes/assistant/chats/chat-live';
  await assertSucceeds(setDoc(doc(alice, livePath), { ...liveChat, id: 'chat-live' }));
  await check(
    'a live chat cannot be hard-deleted',
    await assertFails(deleteDoc(doc(alice, livePath))).then(() => true, () => false),
  );

  // --- messages, memory, tutor progress ----------------------------------
  const message = {
    id: 'msg-1',
    chatId: 'chat-live',
    role: 'USER',
    kind: 'TEXT',
    text: 'hello',
    createdAt: now,
    updatedAt: now,
    updatedBy: 'device-a',
    deleted: false,
    schemaVersion: 1,
    serverUpdatedAt: serverTimestamp(),
  };
  const messagePath = 'users/alice/modes/assistant/messages/msg-1';
  await check(
    'a live message is written',
    await assertSucceeds(setDoc(doc(alice, messagePath), message)).then(() => true, () => false),
  );
  await check(
    'a 500 000-character message is accepted (the cap is a guard, not behaviour)',
    await assertSucceeds(
      setDoc(doc(alice, messagePath), { ...message, text: 'x'.repeat(500000) }),
    ).then(() => true, () => false),
  );
  await check(
    'a message over 500 000 characters is refused',
    await assertFails(
      setDoc(doc(alice, messagePath), { ...message, text: 'x'.repeat(500001) }),
    ).then(() => true, () => false),
  );
  await check(
    'a message tombstone is written and deleted',
    await assertSucceeds(
      setDoc(doc(alice, messagePath), {
        id: 'msg-1', updatedAt: now + 5000, updatedBy: 'device-a', deleted: true,
        schemaVersion: 1, serverUpdatedAt: now,
      }),
    ).then(() => assertSucceeds(deleteDoc(doc(alice, messagePath)))).then(() => true, () => false),
  );

  const fact = {
    id: 'fact-1', kind: 'LOCATION', subject: 'home', text: 'Berlin', keywords: 'berlin',
    confidence: 0.9, pinned: true, createdAt: now, updatedAt: now, updatedBy: 'device-a',
    deleted: false, schemaVersion: 1, serverUpdatedAt: now,
  };
  const factPath = 'users/alice/modes/assistant/memory/fact-1';
  await check(
    'a live memory fact is written',
    await assertSucceeds(setDoc(doc(alice, factPath), fact)).then(() => true, () => false),
  );
  await check(
    'a fact tombstone is written and deleted',
    await assertSucceeds(
      setDoc(doc(alice, factPath), {
        id: 'fact-1', updatedAt: now + 5000, updatedBy: 'device-a', deleted: true,
        schemaVersion: 1, serverUpdatedAt: now,
      }),
    ).then(() => assertSucceeds(deleteDoc(doc(alice, factPath)))).then(() => true, () => false),
  );

  const progressPath = 'users/alice/modes/spanish_tutor/tutor_progress/state';
  await check(
    'the tutor record is written',
    await assertSucceeds(
      setDoc(doc(alice, progressPath), {
        progressJson: '{"level":"A2"}', updatedAt: now, updatedBy: 'device-a', deleted: false,
        schemaVersion: 1, serverUpdatedAt: now,
      }),
    ).then(() => true, () => false),
  );

  // --- settings ----------------------------------------------------------
  await check(
    'the settings document is written per field',
    await assertSucceeds(
      setDoc(doc(alice, 'users/alice/settings/state'), {
        fields: { voice: { v: 'herm', t: now, d: 'device-a' } },
        updatedAt: now,
        updatedBy: 'device-a',
        schemaVersion: 1,
        serverUpdatedAt: serverTimestamp(),
      }),
    ).then(() => true, () => false),
  );

  await check(
    'another user cannot read the subtree',
    await assertFails(
        getDocs(collection(bob, 'users/alice/modes/assistant/chats')),
    ).then(() => true, () => false),
  );

  await check(
    'a signed-out client is refused',
    await assertFails(
      setDoc(doc(env.unauthenticatedContext().firestore(), chatPath), liveChat),
    ).then(() => true, () => false),
  );

  await env.cleanup();
  console.log(failures === 0 ? '\nAll rules cases passed.' : `\n${failures} rules case(s) failed.`);
  process.exit(failures === 0 ? 0 : 1);
}

run().catch((error) => {
  console.error(error);
  process.exit(1);
});
