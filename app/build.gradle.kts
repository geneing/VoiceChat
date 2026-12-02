import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
    // Declared here so the plugin is on the module's classpath, but applied
    // below only when secrets/google-services.json exists.
    id("com.google.gms.google-services") apply false
}

/**
 * Google Sign-In and Cloud Firestore are optional at build time, exactly like
 * the API keys above: the configuration arrives in the git-ignored
 * `secrets/google-services.json`, and a checkout without it must still
 * configure, assemble and test. The google-services plugin is therefore applied
 * only when that file exists, and `BuildConfig.FIREBASE_CONFIGURED` tells the
 * app whether cloud sync can be offered at all.
 *
 * The plugin only searches `app/` and the variant source sets for its JSON file,
 * so the secret is copied to `app/src/debug/` and applied to the debug variant
 * only. The Firebase project has a client for `com.voicechat.assistant.debug`
 * and one for `com.voicechat.assistant`, but this is a private debug build with
 * no release signing, so only the debug variant is configured.
 *
 * A project in the console can exist before Google Sign-In is usable. The
 * console writes an `oauth_client` entry only after an Android app (package +
 * SHA-1) is registered, and Google Sign-In also needs the web client that
 * produces the generated `default_web_client_id` resource. `FIREBASE_SIGN_IN_READY`
 * reads both out of the JSON for the package this variant installs as, so a
 * half-configured file is reported as "sign-in is not registered yet" instead of
 * letting a sign-in attempt fail with a raw ApiException.
 */
val appId = "com.voicechat.assistant"
val debugApplicationId = "$appId.debug"
val googleServicesJson = rootProject.file("secrets/google-services.json")
val firebaseConfigured = googleServicesJson.isFile

/**
 * `ready` is true when the JSON has, for [debugApplicationId]: an Android OAuth
 * client (`client_type` 1) with a certificate hash and a web client
 * (`client_type` 3). [reason] is a one-line explanation for the build log; it
 * never contains anything from the file except what is missing.
 */
val firebaseSignIn: Pair<Boolean, String> = run {
    if (!firebaseConfigured) return@run Pair(false, "no secrets/google-services.json")
    runCatching {
        val root = groovy.json.JsonSlurper().parse(googleServicesJson) as Map<*, *>
        val clients = root["client"] as? List<*> ?: emptyList<Any>()
        val client = clients
            .mapNotNull { it as? Map<*, *> }
            .firstOrNull { candidate ->
                val packageName = ((candidate["client_info"] as? Map<*, *>)
                    ?.get("android_client_info") as? Map<*, *>)?.get("package_name") as? String
                packageName == debugApplicationId
            } ?: return@runCatching Pair(false, "no client for $debugApplicationId")

        val oauthClients = (client["oauth_client"] as? List<*> ?: emptyList<Any>())
            .mapNotNull { it as? Map<*, *> }
        val androidClient = oauthClients.any { entry ->
            (entry["client_type"] as? Number)?.toInt() == 1 &&
                ((entry["android_info"] as? Map<*, *>)?.get("certificate_hash") as? String)
                    ?.isNotBlank() == true
        }
        val webClient = oauthClients.any { entry ->
            (entry["client_type"] as? Number)?.toInt() == 3
        }
        when {
            !androidClient -> Pair(false, "no Android OAuth client for $debugApplicationId")
            !webClient -> Pair(false, "no web OAuth client (default_web_client_id)")
            else -> Pair(true, "Android and web OAuth clients present")
        }
    }.getOrDefault(Pair(false, "secrets/google-services.json is unreadable"))
}
val firebaseSignInReady: Boolean = firebaseSignIn.first

val debugGoogleServices = file("src/debug/google-services.json")
if (firebaseConfigured) {
    debugGoogleServices.parentFile.mkdirs()
    if (!debugGoogleServices.isFile ||
        !debugGoogleServices.readBytes().contentEquals(googleServicesJson.readBytes())
    ) {
        googleServicesJson.copyTo(debugGoogleServices, overwrite = true)
    }
    apply(plugin = "com.google.gms.google-services")
    // The JSON is debug-only (this private build has no release signing), and the
    // google-services plugin fails a variant whose file is missing. Disable the
    // release task instead of letting `:app:assembleRelease`, which worked before
    // cloud sync, die with "File google-services.json is missing". Release builds
    // simply have no Firebase config: BuildConfig.FIREBASE_CONFIGURED is false.
    tasks.matching { it.name == "processReleaseGoogleServices" }.configureEach { enabled = false }
    logger.lifecycle(
        "VoiceChat: Firebase configured from secrets/google-services.json " +
            "(debug variant, Google Sign-In: ${firebaseSignIn.second})",
    )
} else {
    // A stale copy from an earlier configured build must not survive: if the
    // secret was removed, the next build should not be able to pick it up.
    if (debugGoogleServices.exists()) debugGoogleServices.delete()
    logger.lifecycle("VoiceChat: no secrets/google-services.json; cloud sync is not configured.")
}

/**
 * The Qwen credentials live in a git-ignored CSV, and search keys live in
 * git-ignored secret files. They are read at build time into BuildConfig.
 *
 * secrets/qwen-apiKey-*.csv rows are simple "name,value" pairs:
 *   id,ws-...
 *   apiKey,sk-...
 *   apiHost,ws-....ap-southeast-1.maas.aliyuncs.com
 *   openAiCompatible,https://.../compatible-mode/v1
 *   dashScope,https://.../api/v1
 */
val secrets: Map<String, String> = run {
    val candidates = rootProject.file("secrets").listFiles()
        ?.filter { it.isFile && it.name.startsWith("qwen-apiKey") && it.extension == "csv" }
        ?.sortedByDescending { it.lastModified() }
        .orEmpty()
    val file = candidates.firstOrNull()
    if (file == null) {
        logger.lifecycle("VoiceChat: no secrets/qwen-apiKey-*.csv found; API key left empty.")
        emptyMap()
    } else {
        logger.lifecycle("VoiceChat: reading credentials from ${file.name}")
        file.readLines()
            .mapNotNull { line ->
                val index = line.indexOf(',')
                if (index <= 0) null
                else line.substring(0, index).trim() to line.substring(index + 1).trim()
            }
            .toMap()
    }
}

fun secret(name: String, fallback: String = ""): String = secrets[name] ?: fallback

/**
 * Reads a search-provider key from `secrets/`. Accepts a bare key or the
 * `name=value` / `name,value` form people paste from a dashboard; handing the
 * raw line to the API produced a 401 on the device.
 */
fun keyFile(name: String): String {
    val file = rootProject.file("secrets/$name")
    if (!file.isFile) return ""
    val line = file.readLines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val value = when {
        line.contains('=') -> line.substringAfterLast('=')
        line.contains(',') -> line.substringAfterLast(',')
        else -> line
    }
    return value.trim().trim('"', '\'')
}

fun quoted(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

android {
    namespace = "com.voicechat.assistant"
    compileSdk = 36

    defaultConfig {
        applicationId = appId
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        buildConfigField("String", "QWEN_API_KEY", quoted(secret("apiKey")))
        buildConfigField("String", "QWEN_WORKSPACE_ID", quoted(secret("workspaceId")))
        buildConfigField("String", "QWEN_API_HOST", quoted(secret("apiHost")))
        buildConfigField("String", "QWEN_OPENAI_BASE", quoted(secret("openAiCompatible")))
        buildConfigField("String", "QWEN_DASHSCOPE_BASE", quoted(secret("dashScope")))
        buildConfigField("String", "EXA_API_KEY", quoted(keyFile("exa.key")))
        buildConfigField("String", "BRAVE_SEARCH_API_KEY", quoted(keyFile("brave.key")))
        buildConfigField("String", "GOOGLE_MAPS_API_KEY", quoted(keyFile("google-maps.key")))
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // True when secrets/google-services.json exists for this variant.
            // Nothing reads the project id, api key or app id from BuildConfig —
            // the plugin generates those resources from the JSON at build time.
            buildConfigField("boolean", "FIREBASE_CONFIGURED", firebaseConfigured.toString())
            // False until the console has an Android app with a SHA-1, which is
            // what makes an oauth_client entry appear in the JSON.
            buildConfigField("boolean", "FIREBASE_SIGN_IN_READY", firebaseSignInReady.toString())
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // No release Firebase client exists; cloud sync is off in release.
            buildConfigField("boolean", "FIREBASE_CONFIGURED", "false")
            buildConfigField("boolean", "FIREBASE_SIGN_IN_READY", "false")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            // firebase-auth/firestore from BoM 35.2.0 ship Kotlin 2.4 metadata.
            // This module compiles with Kotlin 2.2.20 (see AGENTS.md), and the only
            // way to consume that metadata without upgrading the whole toolchain is
            // to skip the version check. Remove it together with the Kotlin bump.
            freeCompilerArgs.add("-Xskip-metadata-version-check")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // The AOQ SDK loads its Opus plugin by library name; extracting the
        // native libraries keeps both System.loadLibrary and plugin lookups happy.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
        )
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("androidx.datastore:datastore-preferences:1.2.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Cloud sync: Firebase Authentication (Google Sign-In) and Cloud Firestore,
    // plus WorkManager for the periodic push/pull. The SDKs are always on the
    // classpath; nothing initialises them unless BuildConfig.FIREBASE_CONFIGURED
    // is true, so a build without secrets/google-services.json still runs.
    //
    // No firebase-analytics: this is a private build with no telemetry. The
    // BOM's own artifacts are Kotlin-first, so there are no -ktx shims to add.
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    // Google Sign-In through Credential Manager — the API that replaced the
    // deprecated GoogleSignInClient. googleid parses the ID token credential.
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")

    // Alibaba AOQ (AI over QUIC) native SDK, arm64-v8a / armeabi-v7a only.
    implementation(files("libs/AoqClientSdk-release.aar"))

    // WebRTC media stack (mic capture, AEC/NS, playback, data channels).
    implementation("io.github.webrtc-sdk:android:137.7151.05")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
