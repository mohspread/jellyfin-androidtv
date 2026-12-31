package org.jellyfin.androidtv.data.repository

import android.content.Context
import androidx.core.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.auth.repository.Session
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.auth.repository.SessionRepositoryState
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import java.io.File
import java.util.UUID

class RecommendationRepository(
	private val context: Context,
	private val api: ApiClient,
	private val sessions: SessionRepository,
) {
	private val settings by lazy { context.getSharedPreferences("tmdb", Context.MODE_PRIVATE) }
	private val tmdb = Tmdb()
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

	suspend fun configured() = withContext(Dispatchers.IO) { !settings.getString("key", null).isNullOrBlank() }

	suspend fun save(input: String) = withContext(Dispatchers.IO) {
		val key = input.trim()
		if (key != settings.getString("key", "")) {
			settings.edit().putString("key", key).putString("revision", UUID.randomUUID().toString()).apply()
			revision.update { it + 1 }
		}
	}

	fun libraryChanged() {
		libraryChanges.update { it + 1 }
	}

	private fun name(owner: Session) = cacheName(owner.serverId, owner.userId, settings.getString("revision", "").orEmpty())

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
		read(name(owner))?.items?.find { it.series == series && it.tmdb == id }
	}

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

	private suspend fun refresh(owner: Session, key: String): ResultList = coroutineScope {
		val movies = async { trakt(owner, false) }
		val shows = trakt(owner, true)
		val films = movies.await()
		val items = interleave(films.items, shows.items)
		if (items.isEmpty()) {
			val problems = listOf(films.problem, shows.problem)
			return@coroutineScope ResultList(problem = listOf(Problem.PLUGIN, Problem.LINK, Problem.FAILURE).firstOrNull { it in problems })
		}
		tmdb.load(items, key)
	}

	// Only a new home collection can retry a failed or rate-limited refresh.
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
			if (cache.fresh(now)) return@flow
		}
		val previous = lastAttempt
		if (previous?.name == name && now - previous.time in 0L..300_000L) {
			emit(previous.result)
			return@flow
		}
		val result = refresh(owner, key)
		currentCoroutineContext().ensureActive()
		if (!active(owner) || name != name(owner)) return@flow
		val display = when {
			result.problem == Problem.KEY -> ResultList(problem = Problem.KEY)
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

	internal suspend fun missing(owner: Session, item: Recommendation) = withContext(Dispatchers.IO) {
		val snapshot = indexed
		val index = if (snapshot?.name == name(owner) && snapshot.version == libraryChanges.value) snapshot.index else index(owner)
		index != null && index.find(item) == null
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
				enableImages = false, enableUserData = false, enableTotalRecordCount = false,
				startIndex = offset, limit = 500,
			).content.items
			for (item in page) index.add(item.type == BaseItemKind.SERIES, item.id, item.providerIds.orEmpty())
			offset += page.size
		} while (page.size == 500)
		index
	} catch (e: CancellationException) {
		throw e
	} catch (_: Exception) {
		null
	}

	@OptIn(ExperimentalCoroutinesApi::class)
	internal fun rows(owner: Session) = recommendations(owner).flatMapLatest { result ->
		if (result.items.isEmpty()) return@flatMapLatest flowOf<Pair<ResultList, LibraryIndex?>>(result to null)
		val name = name(owner)
		libraryChanges.transformLatest { version ->
			val snapshot = indexed
			if (snapshot?.name == name && snapshot.version == version) {
				emit(result to snapshot.index)
			} else {
				emit(result to null)
				if (version > 0) delay(1000)
				val updated = index(owner)
				currentCoroutineContext().ensureActive()
				indexed = updated?.let { Indexed(name, version, it) }
				emit(result to updated)
			}
		}
	}.flowOn(Dispatchers.IO)
}
