package org.jellyfin.androidtv.data.repository

import android.content.Context
import androidx.core.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.auth.repository.Session
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.auth.repository.SessionRepositoryState
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import java.io.File
import java.util.UUID

class RecommendationRepository(
	private val context: Context,
	private val api: ApiClient,
	private val sessions: SessionRepository,
	private val preferences: UserPreferences,
) {
	private val settings by lazy { context.getSharedPreferences("tmdb", Context.MODE_PRIVATE) }
	private val accounts = java.util.concurrent.ConcurrentHashMap<String, TraktAccount>()
	internal fun account(owner: Session): TraktAccount {
		val id = "trakt-${owner.serverId}-${owner.userId}"
		return accounts.getOrPut(id) {
			TraktAccount({ settings.getString(id, null) }, { record ->
				val changed = record.isNullOrEmpty() || settings.getString(id, null).isNullOrEmpty()
				val edit = settings.edit().putString(id, record)
				if (changed) edit.putString("$id-generation", UUID.randomUUID().toString())
				check(edit.commit())
				if (changed) revision.update { it + 1 }
			})
		}
	}

	private val tmdb = Tmdb()
	private val omdb = Omdb()
	private val ratingsRevision = MutableStateFlow(0)
	private val revision = MutableStateFlow(0)
	internal val keyRevision = revision.asStateFlow()
	private val libraryChanges = MutableStateFlow(0)
	private val disk = Mutex()
	private var memory: Pair<String, RecommendationCache>? = null
	private data class Attempt(val name: String, val time: Long, val result: ResultList)
	private data class Indexed(val name: String, val version: Int, val index: LibraryIndex)
	@Volatile private var lastAttempt: Attempt? = null
	@Volatile private var indexed: Indexed? = null

	internal val session = combine(sessions.currentSession, sessions.state) { owner, state ->
		owner.takeIf { state == SessionRepositoryState.READY }
	}.distinctUntilChanged()

	internal fun active(owner: Session) = sessions.state.value == SessionRepositoryState.READY &&
		sessions.currentSession.value == owner

	suspend fun configured(omdb: Boolean = false) = withContext(Dispatchers.IO) {
		!settings.getString(if (omdb) "omdb" else "key", null).isNullOrBlank()
	}

	suspend fun save(input: String) = withContext(Dispatchers.IO) {
		val key = input.trim()
		if (key != settings.getString("key", "")) {
			settings.edit().putString("key", key).putString("revision", UUID.randomUUID().toString()).apply()
			revision.update { it + 1 }
		}
	}

	suspend fun saveOmdb(input: String) = withContext(Dispatchers.IO) {
		settings.edit().putString("omdb", input.trim()).apply()
		ratingsRevision.update { it + 1 }
	}

	@OptIn(ExperimentalCoroutinesApi::class)
	internal fun ratings(ids: List<String>) = ratingsRevision.flatMapLatest {
		omdb.load(context.cacheDir, ids, settings.getString("omdb", null).orEmpty())
			.scan(emptyMap<String, Ratings>()) { values, entry -> values + entry }
	}.catch { /* Optional ratings must never interrupt navigation or recommendations. */ }.flowOn(Dispatchers.IO)

	internal fun unmarked() {
		val owner = sessions.currentSession.value ?: return
		removals.restore(preference(owner, "watch-"))
	}

	fun libraryChanged() {
		libraryChanges.update { it + 1 }
	}

	private fun name(owner: Session): String {
		val generation = settings.getString("trakt-${owner.serverId}-${owner.userId}-generation", "").orEmpty()
		return cacheName(owner.serverId, owner.userId, settings.getString("revision", "").orEmpty() + generation)
	}

	private suspend fun read(name: String): RecommendationCache? = disk.withLock {
		memory?.takeIf { it.first == name }?.let { return it.second }
		try {
			val bytes = AtomicFile(File(context.cacheDir, name)).readFully()
			Json.decodeFromString<RecommendationCache>(bytes.decodeToString()).also {
				require(it.items.size in 1..20 && it.items.all { item -> item.tmdb > 0 && item.title.isNotBlank() })
				memory = name to it
			}
		} catch (_: Exception) {
			null
		}
	}

	private suspend fun write(name: String, cache: RecommendationCache) = disk.withLock {
		memory = name to cache
		val file = AtomicFile(File(context.cacheDir, name))
		try {
			val bytes = Json.encodeToString(cache).encodeToByteArray()
			val stream = file.startWrite()
			try {
				stream.write(bytes)
				file.finishWrite(stream)
			} catch (_: Exception) {
				file.failWrite(stream)
			}
		} catch (_: Exception) {
			// The in-memory copy is still usable if storage is full.
		}
	}

	internal suspend fun details(owner: Session, series: Boolean, id: Int) = withContext(Dispatchers.IO) {
		read(name(owner))?.items?.find { it.series == series && it.tmdb == id }?.let { return@withContext it }
		// Opened from the search page
		val item = searched[series to id] ?: return@withContext null
		val key = settings.getString("key", null)
		if (item.genres != null || key.isNullOrBlank()) item else tmdb.load(listOf(item), key).items.firstOrNull() ?: item
	}

	@Volatile private var searched = emptyMap<Pair<Boolean, Int>, Recommendation>()

	internal val owner get() = sessions.currentSession.value?.takeIf(::active)

	/**
	 * Movies and series that are not in the library. Emits the results and then again with the details of each title.
	 * Emits an empty list when they are turned off, or when TMDB or the library could not be read.
	 */
	internal fun search(query: String) = flow {
		val key = settings.getString("key", null)
		val owner = owner
		if (!preferences[UserPreferences.searchOutsideLibrary] || key.isNullOrBlank() || owner == null) return@flow emit(emptyList())
		val (pages, library) = coroutineScope {
			val pages = async { tmdb.search(query, key) }
			val library = library(owner)
			pages.await() to library
		}
		val items = if (library == null) emptyList() else outsideLibrary(pages, library)
		suspend fun show(items: List<Recommendation>) {
			if (!active(owner)) return
			searched = items.associateBy { it.series to it.tmdb }
			emit(items)
		}
		show(items)
		if (items.isEmpty() || library == null) return@flow
		// Every title needs its own request, so wait until the user is done typing.
		delay(1000)
		// The details include other ids, which can reveal that a title is in the library after all.
		show(outsideLibrary(listOf(tmdb.load(items, key).items), library))
	}.flowOn(Dispatchers.IO)

	private suspend fun trakt(owner: Session, series: Boolean): ResultList {
		val endpoint = if (series) "RecommendedShows" else "RecommendedMovies"
		return try {
			val response = api.request(
				method = HttpMethod.POST,
				pathTemplate = "/Trakt/Users/{userId}/$endpoint",
				pathParameters = mapOf("userId" to owner.userId),
			)
			parseTrakt(series, response.status, response.body.decodeToString())
		} catch (e: CancellationException) {
			throw e
		} catch (e: InvalidStatusException) {
			parseTrakt(series, e.status, null)
		} catch (_: Exception) {
			ResultList(problem = Problem.FAILURE)
		}
	}

	private val refreshLock = Mutex()
	private val settingsLock = Mutex()
	private val updates = MutableStateFlow(0)
	private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private var scheduled: Job? = null

	private fun preference(owner: Session, field: String) = "$field-${owner.serverId}-${owner.userId}"
	private fun values(owner: Session, field: String) = settings.getStringSet(preference(owner, field), null).orEmpty()

	internal suspend fun languages(owner: Session) = withContext(Dispatchers.IO) { values(owner, "languages") }

	internal suspend fun configure(owner: Session, field: String, values: Set<String>): Boolean =
		settingsLock.withLock {
			withContext(Dispatchers.IO) { store(owner, field, values) }
		}

	private fun store(owner: Session, field: String, values: Set<String>): Boolean {
		if (!active(owner)) return false
		val key = preference(owner, field)
		val previous = settings.getStringSet(key, null)
		if (!settings.edit().putStringSet(key, values).commit()) {
			settings.edit().putStringSet(key, previous).apply()
			return false
		}
		if (field == "hidden" && values.isEmpty()) removals.restore(preference(owner, "hide-"))
		refreshNow()
		return true
	}

	@Synchronized
	fun refreshNow() {
		val owner = sessions.currentSession.value ?: return
		scheduled?.cancel()
		scheduled = background.launch {
			delay(800)
			if (!active(owner)) return@launch
			libraryChanged()
			refreshLock.withLock {
				lastAttempt = null
				val name = name(owner)
				read(name)?.let { write(name, it.copy(time = 0)) }
				if (preferences[UserPreferences.showRecommendations]) recommendations(owner).collect()
			}
			updates.update { it + 1 }
		}
	}

	private suspend fun refresh(owner: Session, key: String, cached: RecommendationCache?): ResultList = coroutineScope {
		val excluded = values(owner, "hidden").toMutableSet()
		val languages = values(owner, "languages")
		val version = libraryChanges.value
		val library = index(owner)
		indexed = library?.let { Indexed(name(owner), version, it) }
		fun eligible(item: Recommendation) = item.identity !in excluded && item.language !in languages && library?.played(item) != true
		val account = account(owner)
		var ranked = emptyList<Recommendation>()
		if (account.state() == LoginState.ON) {
			try {
				ranked = Taste(account, context.cacheDir).load(excluded, languages, library)
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				if (cached != null && account.state() == LoginState.ON)
					return@coroutineScope ResultList(cached.items.filter(::eligible), Problem.FAILURE)
			}
		}
		if (ranked.size >= 20) {
			val enriched = tmdb.load(ranked, key)
			return@coroutineScope enriched.copy(items = enriched.items.filter(::eligible))
		}
		val movies = async { trakt(owner, false) }
		val shows = trakt(owner, true)
		val films = movies.await()
		if (cached != null && (films.problem == Problem.FAILURE || shows.problem == Problem.FAILURE))
			return@coroutineScope ResultList(cached.items.filter(::eligible), Problem.FAILURE)
		val items = interleave(
			(ranked.filterNot { it.series } + films.items.filter(::eligible)).distinctBy { it.identity },
			(ranked.filter { it.series } + shows.items.filter(::eligible)).distinctBy { it.identity },
		)
		if (items.isEmpty()) {
			val problems = listOf(films.problem, shows.problem)
			return@coroutineScope ResultList(problem = listOf(Problem.PLUGIN, Problem.LINK, Problem.FAILURE).firstOrNull { it in problems })
		}
		val enriched = tmdb.load(items, key)
		enriched.copy(items = enriched.items.filter(::eligible))
	}

	// Throttle failed attempts unless a user change explicitly invalidates them.
	private fun recommendations(owner: Session) = flow {
		val key = settings.getString("key", null)
		if (key.isNullOrBlank()) {
			emit(ResultList(problem = Problem.KEY))
			return@flow
		}
		val name = name(owner)
		val cache = read(name)
		val now = System.currentTimeMillis()
		if (cache != null) {
			emit(ResultList(cache.items))
			// Lists saved by older versions have no genres. Load them once.
			if (cache.fresh(now) && cache.items.none { it.genres == null }) return@flow
		}
		val previous = lastAttempt
		if (previous?.name == name && now - previous.time in 0L..300_000L) {
			emit(previous.result)
			return@flow
		}
		val result = refresh(owner, key, cache)
		currentCoroutineContext().ensureActive()
		if (!active(owner) || name != name(owner)) return@flow
		val display = when {
			result.problem == Problem.KEY -> ResultList(problem = Problem.KEY)
			result.problem == Problem.LIMITED && cache != null -> ResultList(cache.items)
			result.items.isNotEmpty() -> {
				// Keep previous artwork and trailers if the refresh only completed in part.
				val items = if (result.problem == null) result.items else result.items.map { item ->
					if (item.poster != null || item.overview != null || item.trailer != null) item
					else cache?.items?.find { it.series == item.series && it.tmdb == item.tmdb } ?: item
				}
				val time = if (result.problem == null) System.currentTimeMillis() else 0L
				write(name, RecommendationCache(time, items))
				result.copy(items = items)
			}
			result.problem == Problem.FAILURE && cache != null -> ResultList(cache.items)
			else -> result
		}
		lastAttempt = Attempt(name, System.currentTimeMillis(), display)
		emit(display)
	}

	private val removals = OptimisticRemoval()
	private fun removalId(owner: Session, item: Recommendation, watched: Boolean) =
		preference(owner, if (watched) "watch-" else "hide-") + item.identity

	internal suspend fun act(owner: Session, item: Recommendation, watched: Boolean, action: suspend () -> Boolean) =
		removals.save(removalId(owner, item, watched)) {
			if (!active(owner)) return@save false
			action().also { if (it) refreshNow() }
		}

	internal suspend fun hide(owner: Session, item: Recommendation) = withContext(Dispatchers.IO) {
		settingsLock.withLock { store(owner, "hidden", values(owner, "hidden") + item.identity) }
	}

	internal suspend fun sync(owner: Session, item: Recommendation, rating: Int? = null) = withContext(Dispatchers.IO) {
		if (!active(owner)) return@withContext RatingResult.FAILURE
		val account = account(owner)
		if (account.state() != LoginState.ON) return@withContext RatingResult.ACCOUNT_NOT_LINKED
		try {
			if (account.sync(item, rating)) {
				refreshNow()
				RatingResult.SUCCESS
			} else RatingResult.FAILURE
		} catch (e: CancellationException) {
			throw e
		} catch (_: Exception) {
			RatingResult.FAILURE
		}
	}

	/** Where the server keeps the video of an owned movie, when it says. */
	internal suspend fun videoPath(owner: Session, id: UUID) = withContext(Dispatchers.IO) {
		if (!active(owner)) return@withContext null
		try {
			api.userLibraryApi.getItem(itemId = id, userId = owner.userId).content.mediaSources?.firstOrNull()?.path
		} catch (e: CancellationException) {
			throw e
		} catch (_: Exception) {
			null
		}
	}

	internal suspend fun match(owner: Session, item: Recommendation) = withContext(Dispatchers.IO) {
		if (!active(owner)) return@withContext null
		library(owner).match(item)
	}

	private suspend fun library(owner: Session): LibraryIndex? {
		val name = name(owner)
		val version = libraryChanges.value
		indexed?.takeIf { it.name == name && it.version == version }?.let { return it.index }
		return index(owner)?.also { indexed = Indexed(name, version, it) }
	}

	private suspend fun index(owner: Session): LibraryIndex? = try {
		val index = LibraryIndex()
		var offset = 0
		do {
			currentCoroutineContext().ensureActive()
			if (!active(owner)) throw CancellationException()
			val page = api.itemsApi.getItems(
				userId = owner.userId,
				includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
				recursive = true, fields = listOf(ItemFields.PROVIDER_IDS),
				enableImages = false, enableUserData = true, enableTotalRecordCount = false,
				startIndex = offset, limit = 500,
			).content.items
			for (item in page) {
				val series = item.type == BaseItemKind.SERIES
				val data = item.userData
				val played = if (series && data?.unplayedItemCount != null) data.unplayedItemCount == 0 else data?.played == true
				index.add(series, item.id, item.providerIds.orEmpty(), played)
			}
			offset += page.size
		} while (page.size == 500)
		index
	} catch (e: CancellationException) {
		throw e
	} catch (_: Exception) {
		null
	}

	@OptIn(ExperimentalCoroutinesApi::class)
	internal fun rows(owner: Session) = updates.flatMapLatest {
		flow {
			while (currentCoroutineContext().isActive) {
				refreshLock.withLock { recommendations(owner).collect { emit(it) } }
				val age = System.currentTimeMillis() - (read(name(owner))?.time ?: 0)
				delay((12 * 60 * 60 * 1000L - age).coerceIn(300_001L, 12 * 60 * 60 * 1000L))
			}
		}
	}.flatMapLatest { raw ->
		val hidden = values(owner, "hidden")
		val languages = values(owner, "languages")
		val result = raw.copy(items = raw.items.filter { it.identity !in hidden && it.language !in languages })
		if (result.items.isEmpty()) return@flatMapLatest flowOf<Pair<ResultList, LibraryIndex?>>(result to null)
		val name = name(owner)
		libraryChanges.transformLatest { version ->
			val snapshot = indexed
			if (snapshot?.name == name && snapshot.version == version) {
				emit(result.copy(items = result.items.filterNot(snapshot.index::played)) to snapshot.index)
			} else {
				// Show the previous library state while it updates, so tags and cards do not flicker.
				val previous = snapshot?.takeIf { it.name == name }?.index
				emit(result.copy(items = result.items.filterNot { previous?.played(it) == true }) to previous)
				if (version > 0) delay(1000)
				val updated = index(owner)
				currentCoroutineContext().ensureActive()
				indexed = updated?.let { Indexed(name, version, it) }
				val current = updated ?: previous
				emit(result.copy(items = result.items.filterNot { current?.played(it) == true }) to current)
			}
		}
	}.combine(removals.removed) { (result, library), removed ->
		result.copy(items = result.items.filterNot {
			removalId(owner, it, true) in removed || removalId(owner, it, false) in removed
		}) to library
	}.flowOn(Dispatchers.IO)
}
