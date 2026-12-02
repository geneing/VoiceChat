# Firestore rules test

Evaluates `docs/firestore.rules` against the real Firestore emulator. This is the
only place the rules are actually executed: the JVM suite cannot run Firestore,
so `cloud/FirestoreRulesLintTest` is a lint that compares the documents the adapter
writes with the fields the rules require, and this script is the behaviour check.

## Why it is not part of the Gradle build

It needs Node and a Java runtime to run the emulator; the Android build has
neither as a requirement. Keep it as a manual check after editing the rules.

## Run

```powershell
# Java 21 (the Gradle toolchain JDK works):
$env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2"
.\tools\firestore-rules-test\run.ps1
```

`run.ps1` downloads the emulator jar on first use (about 60 MB) to
`$env:TEMP\voicechat-firestore-emulator.jar`, starts it with
`docs/firestore.rules`, runs `rules.test.cjs`, and stops it again. Set
`FIRESTORE_EMULATOR_JAR` to reuse an existing jar.

## Cases

- the profile document may be created without an email, and the Google email and
  display name may change later (a pinned field denies every write after the
  account's name changes); `createdAt` is immutable and both strings are bounded
- a live chat is written, but not without its `title`
- a metadata-only tombstone is written, a tombstone carrying extra fields is not,
  and a tombstone can be deleted (the retention purge)
- a live chat cannot be hard-deleted
- messages, memory facts and the tutor record are written; a message over 20 000
  characters is refused; tombstones can be deleted
- settings are written per field
- another user's subtree and a signed-out client are refused
