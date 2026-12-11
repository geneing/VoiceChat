package com.voicechat.assistant.realtime.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.voicechat.assistant.BuildConfig
import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.model.SearchProvider
import com.voicechat.assistant.memory.MemoryKind
import com.voicechat.assistant.memory.MemoryPrompt
import com.voicechat.assistant.memory.MemoryStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Client-side tools exposed to the model. Definitions are sent in
 * `session.tools`; results are written back as `function_call_output` items.
 */
class ToolRegistry(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val exaApiKey: String = BuildConfig.EXA_API_KEY,
    private val memory: MemoryStore? = null,
    private val tutorMemory: MemoryStore? = null,
    private val tutorProgress: com.voicechat.assistant.tutor.TutorStore? = null,
) {

    private val json = Json { prettyPrint = false }
    private val drivingHttp = httpClient.newBuilder().callTimeout(14, TimeUnit.SECONDS).build()
    private val trips = TripTools(drivingHttp)
    private val device = DeviceActions(context)
    private val briefings = BriefingTools(context, drivingHttp, exaApiKey)
    private val podcastCatalog = PocketCastsCatalog(drivingHttp)

    internal suspend fun resolvePhone(target: String, body: String?) =
        withContext(Dispatchers.IO) { device.resolve(target, body) }

    internal suspend fun completePhone(action: DeviceActions.Pending) = device.complete(action)

    /** Reports a provider that rejected its key, so the UI can tell the user. */
    @Volatile
    var onSearchIssue: ((String) -> Unit)? = null

    private val rejectedProviders = java.util.Collections.synchronizedSet(mutableSetOf<SearchProvider>())
    private val reportedProviders = java.util.Collections.synchronizedSet(mutableSetOf<SearchProvider>())

    private data class SearchAttempt(
        val results: List<SearchResult>,
        val rejected: Boolean = false,
    )

    /** One section of the news reference, or the digest the news model wrote. */
    private data class NewsSection(
        val name: String,
        val provider: String,
        val results: List<SearchResult>,
    )

    private data class CachedNews(val at: Long, val section: NewsSection)

    private val newsCache = java.util.concurrent.ConcurrentHashMap<String, CachedNews>()

    /** In-flight section fetches, so a prefetch and a tool call share one query. */
    private val newsFlights =
        java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<NewsSection>>()

    private data class CachedPage(val at: Long, val text: String)

    /** Read pages, so the same link costs one request in a search and a handoff. */
    private val pageCache =
        java.util.concurrent.ConcurrentHashMap<String, CachedPage>()
    private val pageFlights =
        java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<String?>>()

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val DIRECT_EXECUTOR = Executor { runnable -> runnable.run() }
        const val FIX_TIMEOUT_MS = 3_500L
        const val MAX_LOCATION_AGE_MS = 120_000L
        const val NEWS_SNIPPET_CHARS = 140
        const val NEWS_CACHE_TTL_MS = 10 * 60_000L
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/127.0 Mobile Safari/537.36 VoiceChat/1.0"
        const val RECALL_TOOL_LIMIT = 6
        const val NO_MEMORY = "Device memory is not available in this session."
    }

    fun definitions(
        includeWebSearch: Boolean,
        includeHandoff: Boolean = false,
        includeMemory: Boolean = false,
        includeTutor: Boolean = false,
    ): String = ToolDefinitions.json(includeWebSearch, includeHandoff, includeMemory, includeTutor)

    val definitionsJson: String get() = ToolDefinitions.all

    suspend fun execute(
        name: String,
        argumentsJson: String,
        searchProvider: SearchProvider = SearchProvider.EXA,
        spanishTutor: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val driving = name in ToolDefinitions.drivingNames || name == "get_weather"
        AppLog.info(LogCategory.TOOLS, "Executing $name", if (driving) "" else argumentsJson.take(400))
        val result = runCatching {
            when (name) {
                "get_current_datetime" -> currentDateTime(argumentsJson)
                "get_location" -> location()
                "get_weather" -> weather(json.parseToJsonElement(argumentsJson).jsonObject)
                "find_nearby" -> when (val fix = locate()) {
                    is Located.Failure -> errorResult(fix.message)
                    is Located.Ok -> trips.nearby(fix.location, json.parseToJsonElement(argumentsJson).jsonObject)
                }
                "get_trip_eta" -> when (val fix = locate()) {
                    is Located.Failure -> errorResult(fix.message)
                    is Located.Ok -> trips.eta(fix.location, argument(argumentsJson, "destination").take(200)) {
                        geocode(it)?.let { address -> address.latitude to address.longitude }
                    }
                }
                "start_navigation" -> device.navigate(argument(argumentsJson, "destination").take(200))
                "play_pocket_casts" -> {
                    val args = json.parseToJsonElement(argumentsJson).jsonObject
                    val action = args.string("action")
                    if (action == "find_episode" || action == "latest_episode") {
                        podcastCatalog.lookup(args.string("query").take(200), latest = action == "latest_episode")
                    } else {
                        device.pocketCasts(args)
                    }
                }
                "get_reddit_briefing" -> briefings.reddit(json.parseToJsonElement(argumentsJson).jsonObject)
                "save_for_later" -> briefings.save(json.parseToJsonElement(argumentsJson).jsonObject)
                "web_search" -> webSearch(argumentsJson, searchProvider)
                ToolDefinitions.FETCH_NAME -> fetchPage(argument(argumentsJson, "url"))
                ToolDefinitions.RECALL_NAME -> recallMemory(argumentsJson, if (spanishTutor) tutorMemory else memory)
                ToolDefinitions.REMEMBER_NAME -> rememberFact(argumentsJson, if (spanishTutor) tutorMemory else memory)
                ToolDefinitions.FORGET_NAME -> forgetFact(argumentsJson, if (spanishTutor) tutorMemory else memory)
                "record_tutor_progress" -> {
                    if (!spanishTutor || tutorProgress == null) errorResult("Spanish tutor is not active.")
                    else {
                        tutorProgress.update(json.parseToJsonElement(argumentsJson).jsonObject)
                        "{\"ok\":true,\"saved\":true}"
                    }
                }
                "recall_tutor_progress" -> {
                    if (!spanishTutor || tutorProgress == null) errorResult("Spanish tutor is not active.")
                    else {
                        val progress = tutorProgress.snapshot()
                        val query = argument(argumentsJson, "query")
                        if (query.isBlank()) json.encodeToString(com.voicechat.assistant.tutor.TutorProgress.serializer(), progress.copy(
                            vocabulary = progress.vocabulary.sortedBy { !it.needsWork }.take(60),
                            grammar = progress.grammar.sortedBy { !it.needsWork }.take(40),
                        ))
                        else json.encodeToString(com.voicechat.assistant.tutor.TutorProgress.serializer(), progress.copy(
                            vocabulary = progress.vocabulary.filter { "${it.topic} ${it.note}".contains(query, true) }.take(60),
                            grammar = progress.grammar.filter { "${it.topic} ${it.note}".contains(query, true) }.take(40),
                            activities = progress.activities.filter { it.contains(query, true) },
                            recentDialog = progress.recentDialog.filter { it.text.contains(query, true) },
                        ))
                    }
                }
                else -> errorResult("Unknown tool: $name")
            }
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            if (driving) errorResult("The $name lookup or action couldn't be completed.")
            else errorResult(error.message ?: error::class.java.simpleName)
        }
        AppLog.info(LogCategory.TOOLS, "Tool result: $name", if (driving) "" else result.take(600))
        result
    }

    /**
     * Device memory tools. They run against the local database only: the model
     * asks in words, the app ranks the stored facts and answers with JSON.
     */
    private suspend fun recallMemory(argumentsJson: String, selectedMemory: MemoryStore?): String {
        val store = selectedMemory ?: return MemoryPrompt.error(NO_MEMORY)
        val query = argument(argumentsJson, "query")
        if (query.isBlank()) return MemoryPrompt.error("A query is required.")
        return MemoryPrompt.recallResult(store.recall(query, RECALL_TOOL_LIMIT), query)
    }

    private suspend fun rememberFact(argumentsJson: String, selectedMemory: MemoryStore?): String {
        val store = selectedMemory ?: return MemoryPrompt.error(NO_MEMORY)
        val fact = argument(argumentsJson, "fact")
        if (fact.isBlank()) return MemoryPrompt.error("The fact is required.")
        val kind = argument(argumentsJson, "kind").takeIf { it.isNotBlank() }?.let { requested ->
            MemoryKind.entries.firstOrNull { it.name.equals(requested, ignoreCase = true) }
        }
        val stored = store.remember(fact, kind, chatId = null)
            ?: return MemoryPrompt.error(
                "That was not stored: it looks like a credential, an identifier or a " +
                    "paragraph. Keep facts short and free of secrets.",
            )
        return MemoryPrompt.rememberResult(stored)
    }

    private suspend fun forgetFact(argumentsJson: String, selectedMemory: MemoryStore?): String {
        val store = selectedMemory ?: return MemoryPrompt.error(NO_MEMORY)
        val query = argument(argumentsJson, "query")
        if (query.isBlank()) return MemoryPrompt.error("A query is required.")
        val forgotten = store.forget(query)
            ?: return MemoryPrompt.error("No stored fact matches that.")
        return MemoryPrompt.forgetResult(forgotten)
    }

    /** One string argument from a tool call, tolerant of a missing or malformed body. */
    private fun argument(argumentsJson: String, name: String): String = runCatching {
        json.parseToJsonElement(argumentsJson).jsonObject[name]?.jsonPrimitive?.content
    }.getOrNull().orEmpty().trim()

    private fun currentDateTime(argumentsJson: String): String {
        val requested = runCatching {
            json.parseToJsonElement(argumentsJson).jsonObject["timezone"]?.jsonPrimitive?.content
        }.getOrNull()
        val zone = runCatching {
            requested?.takeIf { it.isNotBlank() }?.let { ZoneId.of(it) } ?: ZoneId.systemDefault()
        }.getOrElse { ZoneId.systemDefault() }
        val now = ZonedDateTime.now(zone)
        return buildJsonObject {
            put("iso", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("date", now.format(DateTimeFormatter.ISO_LOCAL_DATE))
            put("time", now.format(DateTimeFormatter.ofPattern("HH:mm:ss")))
            put("weekday", now.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.US))
            put("timezone", zone.id)
            put("utc_offset", now.offset.id)
        }.toString()
    }

    @SuppressLint("MissingPermission")
    private fun location(): String {
        return when (val located = locate()) {
            is Located.Failure -> errorResult(located.message)
            is Located.Ok -> buildJsonObject {
                put("latitude", String.format(Locale.US, "%.5f", located.location.latitude))
                put("longitude", String.format(Locale.US, "%.5f", located.location.longitude))
                put("accuracy_m", located.location.accuracy.toInt())
                put(
                    "age_seconds",
                    ((System.currentTimeMillis() - located.location.time) / 1000).coerceAtLeast(0),
                )
                put("provider", located.location.provider)
                located.place?.let { put("place", it) }
            }.toString()
        }
    }

    private suspend fun weather(args: JsonObject): String {
        val place = args.string("location")
        val coordinates = if (place.isBlank()) {
            when (val fix = locate()) {
                is Located.Failure -> return errorResult(fix.message)
                is Located.Ok -> Triple(fix.location.latitude, fix.location.longitude, fix.place)
            }
        } else {
            val match = geocode(place)
                ?: return errorResult("Could not find that forecast location. Ask for a city and region.")
            Triple(match.latitude, match.longitude, match.locality ?: place)
        }
        val start = args.string("start").lowercase(Locale.ROOT).ifBlank { "today" }
        val days = args.string("days").ifBlank { "1" }.toIntOrNull()
            ?.takeIf { it in 1..16 } ?: return errorResult("Use 1 to 16 forecast days.")
        val hour = args.string("hour").takeIf { it.isNotBlank() }?.let {
            it.toIntOrNull()?.takeIf { value -> value in 0..23 }
                ?: return errorResult("Use a local hour between 0 and 23.")
        }
        if (hour != null && days != 1) return errorResult("An hourly lookup needs a single day.")
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", "%.4f".format(Locale.US, coordinates.first))
            .addQueryParameter("longitude", "%.4f".format(Locale.US, coordinates.second))
            .addQueryParameter("timezone", "auto")
            .addQueryParameter("forecast_days", "16")
            .addQueryParameter("current", "temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m")
            .addQueryParameter("daily", "temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code")
            .apply {
                if (hour != null) addQueryParameter("hourly", "temperature_2m,precipitation_probability,weather_code")
            }.build()
        val root = drivingHttp.toolJson(Request.Builder().url(url).build())
        val daily = root.obj("daily") ?: return errorResult("No daily forecast was returned.")
        val dates = (daily["time"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
        val from = when (start) {
            "today", "now" -> 0
            "tomorrow" -> 1
            else -> dates.indexOf(start)
        }
        if (from < 0 || from + days > dates.size) {
            return errorResult("That date range is outside the available forecast.")
        }
        return buildJsonObject {
            put("ok", true)
            coordinates.third?.let { put("place", it) }
            put("timezone", root.string("timezone"))
            if (from == 0 && hour == null && days == 1) root.obj("current")?.let { current ->
                putJsonObject("current") {
                    put("observed_at", current.string("time"))
                    numberField(current, "temperature_2m")?.let { put("temperature_c", it) }
                    numberField(current, "apparent_temperature")?.let { put("feels_like_c", it) }
                    numberField(current, "relative_humidity_2m")?.let { put("humidity_pct", it) }
                    numberField(current, "precipitation")?.let { put("precipitation_mm", it) }
                    numberField(current, "wind_speed_10m")?.let { put("wind_kmh", it) }
                    numberField(current, "weather_code")?.let { put("condition", weatherCondition(it.toInt())) }
                }
            }
            putJsonArray("daily") {
                for (index in from until from + days) add(buildJsonObject {
                    put("date", dates[index])
                    numberField(daily, "temperature_2m_max", index)?.let { put("high_c", it) }
                    numberField(daily, "temperature_2m_min", index)?.let { put("low_c", it) }
                    numberField(daily, "weather_code", index)?.let { put("condition", weatherCondition(it.toInt())) }
                    numberField(daily, "precipitation_probability_max", index)?.let {
                        put("rain_chance_pct", it)
                    }
                })
            }
            if (hour != null) root.obj("hourly")?.let { hourly ->
                val time = dates[from] + "T%02d:00".format(Locale.ROOT, hour)
                val index = (hourly["time"] as? JsonArray).orEmpty()
                    .indexOfFirst { it.jsonPrimitive.content == time }
                if (index >= 0) putJsonObject("hourly") {
                    put("time", time)
                    numberField(hourly, "temperature_2m", index)?.let { put("temperature_c", it) }
                    numberField(hourly, "weather_code", index)?.let { put("condition", weatherCondition(it.toInt())) }
                    numberField(hourly, "precipitation_probability", index)?.let { put("rain_chance_pct", it) }
                }
            }
        }.toString()
    }

    @Suppress("DEPRECATION")
    private fun geocode(name: String): android.location.Address? = runCatching {
        if (!android.location.Geocoder.isPresent()) return null
        android.location.Geocoder(context, Locale.getDefault())
            .getFromLocationName(name, 1)?.firstOrNull()
    }.getOrNull()

    private fun numberField(
        source: kotlinx.serialization.json.JsonObject?,
        key: String,
        index: Int = -1,
    ): Double? {
        val element = source?.get(key) ?: return null
        if (index < 0) return element.jsonPrimitive.doubleOrNull
        val array = element as? JsonArray ?: return null
        return (array.getOrNull(index) as? JsonPrimitive)?.doubleOrNull
    }

    private fun weatherCondition(code: Int): String = when (code) {
        0 -> "clear sky"
        1, 2 -> "partly cloudy"
        3 -> "overcast"
        45, 48 -> "fog"
        51, 53, 55, 56, 57 -> "drizzle"
        61, 63, 65, 66, 67 -> "rain"
        71, 73, 75, 77 -> "snow"
        80, 81, 82 -> "rain showers"
        85, 86 -> "snow showers"
        95 -> "thunderstorm"
        96, 99 -> "thunderstorm with hail"
        else -> "unknown"
    }

    /** Resolves the device location, or explains why it is unavailable. */
    @SuppressLint("MissingPermission")
    private fun locate(): Located {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return Located.Failure(
                "Location permission was not granted. Ask the user to allow location " +
                    "access for VoiceChat in Android settings, then try again.",
            )
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return Located.Failure("Location service unavailable.")
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            return Located.Failure("Location is turned off on this device.")
        }
        val lastKnown = providers
            .mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }
            .maxByOrNull { it.time }
        val stale = lastKnown == null ||
            System.currentTimeMillis() - lastKnown.time > MAX_LOCATION_AGE_MS
        val fresh = if (stale) providers.firstNotNullOfOrNull { requestFix(manager, it) } else null
        val best = fresh ?: lastKnown
            ?: return Located.Failure(
                "No location fix is available yet. Ask the user to step outside or " +
                    "enable Location Accuracy, then try again.",
            )
        return Located.Ok(best, placeName(best))
    }

    /** Best-effort reverse geocoding so answers can name the city. */
    private fun placeName(location: Location): String? = runCatching {
        if (!android.location.Geocoder.isPresent()) return null
        val geocoder = android.location.Geocoder(context, Locale.getDefault())
        val address = geocoder.getFromLocation(location.latitude, location.longitude, 1)
            ?.firstOrNull()
            ?: return null
        listOfNotNull(
            address.locality ?: address.subAdminArea,
            address.adminArea,
            address.countryName,
        ).distinct().joinToString(", ").ifBlank { null }
    }.getOrNull()

    private sealed interface Located {
        data class Ok(val location: Location, val place: String?) : Located
        data class Failure(val message: String) : Located
    }

    /**
     * Blocks briefly for a single fresh fix. Last known locations can be hours
     * old or missing entirely, which made voice answers claim the location was
     * unavailable.
     */
    @SuppressLint("MissingPermission")
    private fun requestFix(manager: LocationManager, provider: String): Location? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        val result = AtomicReference<Location?>(null)
        return try {
            manager.getCurrentLocation(provider, null, DIRECT_EXECUTOR) { location ->
                result.set(location)
                latch.countDown()
            }
            if (latch.await(FIX_TIMEOUT_MS, TimeUnit.MILLISECONDS)) result.get() else null
        } catch (error: SecurityException) {
            AppLog.warn(LogCategory.TOOLS, "Location fix denied", error.message)
            null
        } catch (error: IllegalArgumentException) {
            AppLog.warn(LogCategory.TOOLS, "Location provider unavailable", error.message)
            null
        }
    }

    private data class SearchOutcome(
        val provider: String?,
        val results: List<SearchResult>,
        val rejected: List<String> = emptyList(),
    )

    /**
     * Runs the selected provider first, then the remaining providers that have
     * credentials. Shared by the `web_search` tool and by [liveReference], so a
     * handoff search and a tool search cannot drift apart.
     */
    private fun search(query: String, provider: SearchProvider): SearchOutcome {
        val chain = searchFallbackChain(
            selected = provider,
            hasExaKey = exaApiKey.isNotBlank(),
            hasBraveKey = BuildConfig.BRAVE_SEARCH_API_KEY.isNotBlank(),
            rejected = rejectedProviders.toSet(),
        )
        val rejected = mutableListOf<String>()
        chain.forEach { candidate ->
            val attempt = when (candidate) {
                SearchProvider.EXA -> searchExa(query)
                SearchProvider.BRAVE -> searchBrave(query)
                SearchProvider.DUCKDUCKGO -> SearchAttempt(searchDuckDuckGo(query))
            }
            if (attempt.rejected) {
                rejectedProviders.add(candidate)
                rejected += candidate.name.lowercase()
                reportRejected(candidate)
            }
            if (attempt.results.isNotEmpty()) {
                AppLog.info(LogCategory.TOOLS, "Search provider used", candidate.name.lowercase())
                AppLog.info(
                    LogCategory.TOOLS,
                    "Search results",
                    "${candidate.name.lowercase()}: ${attempt.results.size}",
                )
                return SearchOutcome(candidate.name.lowercase(), attempt.results, rejected)
            }
            AppLog.warn(
                LogCategory.TOOLS,
                "Search provider returned nothing",
                candidate.name.lowercase(),
            )
        }
        return SearchOutcome(null, emptyList(), rejected)
    }

    private fun webSearch(argumentsJson: String, provider: SearchProvider): String {
        val query = runCatching {
            json.parseToJsonElement(argumentsJson).jsonObject["query"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return errorResult("Missing query.")
        val chain = searchFallbackChain(
            selected = provider,
            hasExaKey = exaApiKey.isNotBlank(),
            hasBraveKey = BuildConfig.BRAVE_SEARCH_API_KEY.isNotBlank(),
            rejected = rejectedProviders.toSet(),
        )
        if (chain.isEmpty()) {
            return errorResult(
                "No web search provider is available. Configure a valid Exa key in " +
                    "secrets/exa.key or a Brave key in secrets/brave.key and rebuild.",
            )
        }
        val outcome = search(query, provider)
        return buildJsonObject {
            put("query", query)
            outcome.provider?.let { put("provider", it) }
            put("today", LocalDate.now().toString())
            if (outcome.rejected.isNotEmpty()) {
                put(
                    "provider_warnings",
                    JsonArray(outcome.rejected.map { JsonPrimitive("$it rejected its API key") }),
                )
            }
            put(
                "results",
                buildJsonArray {
                    outcome.results.forEach { item ->
                        add(
                            buildJsonObject {
                                put("title", item.title)
                                put("url", item.url)
                                put("snippet", item.snippet)
                                item.published?.let { put("published", it) }
                            },
                        )
                    }
                },
            )
            if (outcome.results.isEmpty()) {
                put(
                    "providers_tried",
                    JsonArray(chain.map { JsonPrimitive(it.name.lowercase()) }),
                )
                put("note", "No search results were returned by any provider.")
            }
        }.toString()
    }

    /**
     * Dated world, market and AI items for the news digest, fetched in parallel.
     * The digest model receives these as its only source of facts, and the
     * realtime model falls back to them when the digest fails.
     * Repeated asks within [NEWS_CACHE_TTL_MS] reuse a section.
     */
    suspend fun newsReference(provider: SearchProvider): String {
        val fetched = coroutineScope {
            NewsSections.order.map { section ->
                async(Dispatchers.IO) { newsSection(section, provider) }
            }.awaitAll()
        }
        if (fetched.all { it.results.isEmpty() }) {
            return errorResult(
                "No news provider returned recent items. Check the Exa or Brave key, " +
                    "or ask again in a minute.",
            )
        }
        return buildJsonObject {
            put("as_of", LocalDate.now().toString())
            fetched.forEach { section ->
                putJsonObject(section.name) {
                    put("provider", section.provider)
                    putJsonArray("items") {
                        section.results.forEach { item ->
                            add(
                                buildJsonObject {
                                    put("title", item.title)
                                    put("source", sourceOf(item.url))
                                    item.published?.let { put("published", it.take(10)) }
                                    put("snippet", item.snippet.take(NEWS_SNIPPET_CHARS))
                                },
                            )
                        }
                    }
                }
            }
        }.toString()
    }

    /** Warms every news section in the background; cached hits cost nothing. */
    suspend fun warmNews(provider: SearchProvider) {
        coroutineScope {
            NewsSections.order.map { section ->
                async(Dispatchers.IO) {
                    runCatching { newsSection(section, provider) }
                }
            }.awaitAll()
        }
    }

    /**
     * Reads one public page as text for the `fetch_url` tool. Cached for
     * [NEWS_CACHE_TTL_MS] and fetched once at a time, so the same link costs one
     * request in a search, a tool call and a grounded handoff.
     */
    suspend fun fetchPage(rawUrl: String): String {
        val url = PageFetcher.resolveUrl(rawUrl)
            ?: return errorResult("Only public http or https links can be opened.")
        val text = fetchText(url)
        if (text.isBlank()) {
            return errorResult(
                "The page could not be read. Try another link or answer from the search results.",
            )
        }
        return buildJsonObject {
            put("ok", true)
            put("url", url)
            put("as_of", LocalDate.now().toString())
            put("content", text)
            put(
                "hint",
                "This is the page's current text. Answer from it, keep its dates and " +
                    "numbers, and say plainly when it does not contain what was asked.",
            )
        }.toString()
    }

    /**
     * Live material for a reasoning task that depends on current facts: the
     * app's own search plus the text of the most relevant pages. The reasoning
     * model sees none of this by itself, and its native search returned stale
     * index text for exactly these questions. "" means nothing was found.
     */
    suspend fun liveReference(task: String, provider: SearchProvider): String =
        withContext(Dispatchers.IO) {
            val query = task.replace(Regex("\\s+"), " ").trim().take(200)
            if (query.isBlank()) return@withContext ""
            val outcome = search(query, provider)
            if (outcome.results.isEmpty()) return@withContext ""
            val pages = coroutineScope {
                outcome.results.take(2).map { result ->
                    async(Dispatchers.IO) {
                        result.url.takeIf { it.isNotBlank() }?.let { fetchText(it) }.orEmpty()
                    }
                }.awaitAll()
            }
            buildJsonObject {
                put("as_of", LocalDate.now().toString())
                put("query", query)
                put("provider", outcome.provider ?: "none")
                putJsonArray("search_results") {
                    outcome.results.take(5).forEach { item ->
                        add(
                            buildJsonObject {
                                put("title", item.title)
                                put("url", item.url)
                                item.published?.let { put("published", it.take(10)) }
                                put("snippet", PageFetcher.clip(item.snippet, 900))
                            },
                        )
                    }
                }
                putJsonArray("pages") {
                    pages.forEachIndexed { index, text ->
                        if (text.isNotBlank()) {
                            add(
                                buildJsonObject {
                                    put("url", outcome.results[index].url)
                                    put("text", PageFetcher.clip(text, 2_500))
                                },
                            )
                        }
                    }
                }
            }.toString()
        }

    /** Reads a page, "" when it cannot be read. Never throws on HTTP failures. */
    private suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        val cached = pageCache[url]
        if (cached != null && System.currentTimeMillis() - cached.at < NEWS_CACHE_TTL_MS) {
            return@withContext cached.text
        }
        val flight = CompletableDeferred<String?>()
        val existing = pageFlights.putIfAbsent(url, flight)
        if (existing != null) return@withContext existing.await().orEmpty()
        try {
            val text = readPage(url)
            if (text.isNotBlank()) {
                pageCache[url] = CachedPage(System.currentTimeMillis(), text)
                AppLog.info(LogCategory.TOOLS, "Page fetched", "${url.take(160)} ${text.length} chars")
            }
            flight.complete(text.ifBlank { null })
            text
        } catch (error: CancellationException) {
            flight.completeExceptionally(error)
            throw error
        } catch (error: java.io.IOException) {
            flight.complete(null)
            AppLog.warn(LogCategory.TOOLS, "Page fetch failed", error.message)
            ""
        } catch (error: Exception) {
            // A waiter must never hang on an unexpected failure.
            flight.completeExceptionally(error)
            AppLog.warn(LogCategory.TOOLS, "Page processing failed", error.message)
            ""
        } finally {
            pageFlights.remove(url, flight)
        }
    }

    private fun readPage(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,text/plain;q=0.8")
            .header("Accept-Language", "en")
            .build()
        return httpClient.newCall(request).execute().use { response ->
            // Redirects are followed, so the final URL is checked again: a
            // public link must not redirect the model into the device or a LAN.
            if (PageFetcher.resolveUrl(response.request.url.toString()) == null) {
                AppLog.warn(LogCategory.TOOLS, "Page redirect left the public web", url.take(120))
                return ""
            }
            if (!response.isSuccessful) {
                AppLog.warn(LogCategory.TOOLS, "Page fetch rejected", "status=${response.code} ${url.take(120)}")
                return ""
            }
            val body = response.body ?: return ""
            val media = body.contentType()
            val type = media?.toString().orEmpty()
            // Only text comes back: a PDF or an image would reach the model as noise.
            if (type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("video/") ||
                type.contains("octet-stream") || type.contains("pdf") || type.contains("zip")
            ) {
                return ""
            }
            val charset = media?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            val source = body.source()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (out.size() < PageFetcher.MAX_BYTES) {
                val read = source.read(buffer, 0, minOf(buffer.size, PageFetcher.MAX_BYTES - out.size()))
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
            PageFetcher.text(String(out.toByteArray(), charset), type)
        }
    }

    /**
     * One section, fetched at most once at a time. The prefetch and the tool
     * call race on a news turn; without this the same Exa query ran twice,
     * doubled the wait and made both responses slower.
     */
    private suspend fun newsSection(name: String, provider: SearchProvider): NewsSection {
        val key = "${provider.name}:$name"
        val cached = newsCache[key]
        if (cached != null && System.currentTimeMillis() - cached.at < NEWS_CACHE_TTL_MS) {
            return cached.section
        }
        val flight = CompletableDeferred<NewsSection>()
        val existing = newsFlights.putIfAbsent(key, flight)
        if (existing != null) return existing.await()
        try {
            val section = fetchNewsSection(name, provider)
            if (section.results.isNotEmpty()) {
                newsCache[key] = CachedNews(System.currentTimeMillis(), section)
            }
            AppLog.info(
                LogCategory.TOOLS,
                "News section ${section.name}",
                "${section.results.size} items from ${section.provider}",
            )
            flight.complete(section)
            return section
        } catch (error: Throwable) {
            flight.completeExceptionally(error)
            throw error
        } finally {
            newsFlights.remove(key, flight)
        }
    }

    private fun fetchNewsSection(name: String, provider: SearchProvider): NewsSection {
        val query = NewsSections.queryFor(name)
        val wanted = NewsSections.itemsFor(name)
        val chain = searchFallbackChain(
            selected = provider,
            hasExaKey = exaApiKey.isNotBlank(),
            hasBraveKey = BuildConfig.BRAVE_SEARCH_API_KEY.isNotBlank(),
            rejected = rejectedProviders.toSet(),
        )
        chain.forEach { candidate ->
            val results = when (candidate) {
                SearchProvider.EXA -> searchExaNews(query, wanted)
                SearchProvider.BRAVE -> searchBraveNews(query, wanted)
                SearchProvider.DUCKDUCKGO -> searchDuckDuckGo(query, freshness = "d")
            }
            if (results.isNotEmpty()) {
                return NewsSection(name, candidate.name.lowercase(), results.take(wanted))
            }
        }
        return NewsSection(name, "none", emptyList())
    }

    /** Exa's news category: dated articles only, fetched live rather than cached. */
    private fun searchExaNews(query: String, wanted: Int): List<SearchResult> {
        val cutoff = ZonedDateTime.now().minusDays(NewsSections.WINDOW_DAYS).toInstant().toString()
        val body = buildJsonObject {
            put("query", query)
            put("type", "auto")
            put("category", "news")
            put("numResults", wanted + 1)
            put("startPublishedDate", cutoff)
            put("contents", buildJsonObject {
                put("highlights", true)
                put("text", false)
                put("livecrawl", "always")
            })
        }.toString()
        val request = Request.Builder()
            .url("https://api.exa.ai/search")
            .header("x-api-key", exaApiKey)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                AppLog.warn(LogCategory.TOOLS, "Exa news failed", "status=${response.code}")
                if (response.code == 401 || response.code == 403) {
                    rejectedProviders.add(SearchProvider.EXA)
                    reportRejected(SearchProvider.EXA)
                }
                return emptyList()
            }
            SearchResponseParser.exa(response.body?.string().orEmpty())
        }
    }

    /** Brave News endpoint with `freshness=pd` (past day), when the plan allows it. */
    private fun searchBraveNews(query: String, wanted: Int): List<SearchResult> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "https://api.search.brave.com/res/v1/news/search?q=$encoded&count=$wanted&freshness=pd"
        val request = Request.Builder()
            .url(url)
            .header("X-Subscription-Token", BuildConfig.BRAVE_SEARCH_API_KEY)
            .header("Accept", "application/json")
            .build()
        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                AppLog.warn(LogCategory.TOOLS, "Brave news failed", "status=${response.code}")
                if (response.code == 401 || response.code == 403) {
                    rejectedProviders.add(SearchProvider.BRAVE)
                    reportRejected(SearchProvider.BRAVE)
                }
                return emptyList()
            }
            SearchResponseParser.braveNews(response.body?.string().orEmpty())
        }
    }

    private fun sourceOf(url: String): String = runCatching {
        java.net.URI(url).host?.removePrefix("www.").orEmpty()
    }.getOrDefault("")

    private fun reportRejected(provider: SearchProvider) {        if (!reportedProviders.add(provider)) return
        AppLog.warn(
            LogCategory.TOOLS,
            "Search provider rejected its API key",
            provider.name.lowercase(),
        )
        val secret = when (provider) {
            SearchProvider.EXA -> "secrets/exa.key"
            SearchProvider.BRAVE -> "secrets/brave.key"
            SearchProvider.DUCKDUCKGO -> return
        }
        onSearchIssue?.invoke(
            "${provider.label} rejected its API key. Replace $secret and rebuild; " +
                "searches keep using another provider meanwhile.",
        )
    }

    private fun searchExa(query: String): SearchAttempt {
        val cutoff = SearchRecency.startPublishedDate(query)
        val body = buildJsonObject {
            put("query", query)
            put("type", "auto")
            put("numResults", 5)
            // Preference over the provider's cached crawl: a stale homepage
            // snapshot reads as today's news to the model.
            cutoff?.let { put("startPublishedDate", it) }
            put("contents", buildJsonObject {
                put("highlights", true)
                put("text", false)
                // Fetch the page now instead of answering from an index entry
                // that can be days or months old.
                put("livecrawl", "always")
            })
        }.toString()
        if (cutoff != null) {
            AppLog.debug(
                LogCategory.TOOLS,
                "Exa search limited to recent pages",
                "published since $cutoff",
            )
        }
        val request = Request.Builder()
            .url("https://api.exa.ai/search")
            .header("x-api-key", exaApiKey)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val response = httpClient.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) {
                AppLog.warn(LogCategory.TOOLS, "Exa search failed", "status=${it.code}")
                return SearchAttempt(emptyList(), rejected = it.code == 401 || it.code == 403)
            }
            return SearchAttempt(SearchResponseParser.exa(it.body?.string().orEmpty()))
        }
    }

    private fun searchBrave(query: String): SearchAttempt {
        val url = "https://api.search.brave.com/res/v1/web/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}&count=5"
        val request = Request.Builder()
            .url(url)
            .header("X-Subscription-Token", BuildConfig.BRAVE_SEARCH_API_KEY)
            .header("Accept", "application/json")
            .build()
        val response = httpClient.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) {
                AppLog.warn(LogCategory.TOOLS, "Brave search failed", "status=${it.code}")
                return SearchAttempt(emptyList(), rejected = it.code == 401 || it.code == 403)
            }
            return SearchAttempt(SearchResponseParser.brave(it.body?.string().orEmpty()))
        }
    }

    private fun searchDuckDuckGo(query: String, freshness: String? = null): List<SearchResult> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val window = freshness?.let { "&df=$it" }.orEmpty()
        val url = "https://html.duckduckgo.com/html/?q=$encoded$window"
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36",
            )
            .build()
        val html = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body?.string().orEmpty()
        }
        val titleRegex = Regex(
            "<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            RegexOption.DOT_MATCHES_ALL,
        )
        val snippetRegex = Regex(
            "<a[^>]+class=\"result__snippet\"[^>]*>(.*?)</a>",
            RegexOption.DOT_MATCHES_ALL,
        )
        val titles = titleRegex.findAll(html).toList()
        val snippets = snippetRegex.findAll(html).map { it.groupValues[1] }.toList()
        return titles.take(5).mapIndexed { index, match ->
            SearchResult(
                title = clean(match.groupValues[2]),
                url = decodeDuckDuckGoUrl(match.groupValues[1]),
                snippet = snippets.getOrNull(index)?.let(::clean).orEmpty(),
            )
        }
    }

    private fun decodeDuckDuckGoUrl(raw: String): String {
        val decoded = raw.replace("&amp;", "&")
        if (decoded.startsWith("//duckduckgo.com/l/?uddg=")) {
            val target = decoded.substringAfter("uddg=").substringBefore("&")
            return runCatching { URLDecoder.decode(target, "UTF-8") }.getOrDefault(decoded)
        }
        return decoded
    }

    private fun clean(html: String): String = html
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun errorResult(message: String): String = buildJsonObject {
        put("ok", false)
        put("error", message)
    }.toString()

}

/**
 * Providers to try for one search, in order. The selected provider goes first,
 * then the remaining ones that have credentials, so an invalid key or an empty
 * result never leaves the assistant claiming it cannot look something up.
 */
internal fun searchFallbackChain(
    selected: SearchProvider,
    hasExaKey: Boolean,
    hasBraveKey: Boolean,
    rejected: Set<SearchProvider> = emptySet(),
): List<SearchProvider> {
    val usable = SearchProvider.entries.filter { provider ->
        if (provider in rejected) return@filter false
        when (provider) {
            SearchProvider.EXA -> hasExaKey
            SearchProvider.BRAVE -> hasBraveKey
            SearchProvider.DUCKDUCKGO -> true
        }
    }
    val ordered = listOf(selected) + usable.filter { it != selected }
    return ordered.filter { it in usable }
}
