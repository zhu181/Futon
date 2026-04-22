package io.github.landwarderer.futon.scrobbling.bangumi.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.db.MangaDatabase
import io.github.landwarderer.futon.core.network.CommonHeaders
import io.github.landwarderer.futon.scrobbling.common.data.ScrobblingEntity
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.urlEncoded
import io.github.landwarderer.futon.scrobbling.common.data.ScrobblerRepository
import io.github.landwarderer.futon.scrobbling.common.data.ScrobblerStorage
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblerManga
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblerMangaInfo
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblerService
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblerType
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblerUser
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.math.roundToInt
import javax.inject.Inject
import javax.inject.Singleton

private const val REDIRECT_URI = "futon://bangumi-auth"
private const val BASE_WEB_URL = "https://bgm.tv"
private const val BASE_API_URL = "https://api.bgm.tv/v0"
private const val JSON = "application/json"
private const val SUBJECT_TYPE_BOOK = 1
private const val COLLECTION_WISH = 1
private const val COLLECTION_DONE = 2
private const val COLLECTION_DOING = 3
private const val COLLECTION_ON_HOLD = 4
private const val COLLECTION_DROPPED = 5

private const val MANGA_PAGE_SIZE = 20
private val JSON_MEDIA = JSON.toMediaType()
@Singleton
class BangumiRepository @Inject constructor(
	@ApplicationContext context: Context,
	@ScrobblerType(ScrobblerService.BANGUMI) private val okHttp: OkHttpClient,
	@ScrobblerType(ScrobblerService.BANGUMI) private val storage: ScrobblerStorage,
	private val db: MangaDatabase,
) : ScrobblerRepository {

	private val clientId = context.getString(R.string.bangumi_clientId)
	private val clientSecret = context.getString(R.string.bangumi_clientSecret)

	override val oauthUrl: String
		get() {
			return "$BASE_WEB_URL/oauth/authorize?client_id=$clientId" +
				"&response_type=code" +
				"&redirect_uri=${REDIRECT_URI.urlEncoded()}"
		}

	override val isAuthorized: Boolean
		get() = storage.accessToken != null

	override val cachedUser: ScrobblerUser?
		get() {
			return storage.user
		}

	override suspend fun authorize(code: String?) {
		val body = JSONObject().apply {
			put("client_id", clientId)
			put("client_secret", clientSecret)
			if (code != null) {
				put("grant_type", "authorization_code")
				put("code", code)
				put("redirect_uri", REDIRECT_URI)
			} else {
				put("grant_type", "refresh_token")
				put("refresh_token", checkNotNull(storage.refreshToken))
			}
		}
		val request = Request.Builder()
			.post(body.toRequestBody())
			.url("$BASE_WEB_URL/oauth/access_token")
		val response = okHttp.newCall(request.build()).await().parseJson()
		val accessToken = response.optString("access_token").ifEmpty {
			val errorMessage = response.optString("error_description").ifEmpty {
				response.optString("error").ifEmpty { response.optString("message") }
			}
			throw IOException("Bangumi OAuth token exchange failed: $errorMessage")
		}
		storage.accessToken = accessToken
		storage.refreshToken = response.optString("refresh_token").ifEmpty { storage.refreshToken }
	}

	override suspend fun loadUser(): ScrobblerUser {
		val request = Request.Builder()
			.get()
			.url("$BASE_API_URL/me")
		val response = okHttp.newCall(request.build()).await().parseJson()
		val id = response.optLong("id", response.optString("id").toLongOrNull() ?: 0L)
		val nickname = response.optString("nickname").ifEmpty { response.optString("nickname", "Bangumi") }
		val avatar = response.optJSONObject("avatar")?.optString("small")
		return ScrobblerUser(
			id = id,
			nickname = nickname,
			avatar = avatar,
			service = ScrobblerService.BANGUMI,
		).also { storage.user = it }
	}

	override fun logout() {
		storage.clear()
	}

	override suspend fun unregister(mangaId: Long) {
		return db.getScrobblingDao().delete(ScrobblerService.BANGUMI.id, mangaId)
	}

	override suspend fun findManga(query: String, offset: Int): List<ScrobblerManga> {
		val url = "$BASE_API_URL/search/subjects".toHttpUrl().newBuilder()
			.addQueryParameter("limit", MANGA_PAGE_SIZE.toString())
			.addQueryParameter("offset", offset.toString())
			.build()
		val payload = JSONObject().apply {
			put("keyword", query)
			put("sort", "match")

			put("filter", JSONObject().apply {
                put("type", JSONArray().apply {
                    put(SUBJECT_TYPE_BOOK)
                })

            })

		}
		val request = Request.Builder()
			.url(url)
			.post(payload.toRequestBody())
			.build()
		val response = okHttp.newCall(request).await().parseJson()
		val data = response.optJSONArray("data") ?: return emptyList()
		return data.mapJSON { subject ->
			ScrobblerManga(
				id = subject.getLong("id"),
				name = subject.primaryName(),
				altName = subject.secondaryName(),
				cover = subject.pickImageUrl(),
				url = "$BASE_WEB_URL/subject/${subject.getLong("id")}",
				isBestMatch = subject.matches(query),
			)
		}.filter { it.id > 0L }
	}

	override suspend fun getMangaInfo(id: Long): ScrobblerMangaInfo {
		val request = Request.Builder()
			.get()
			.url("$BASE_API_URL/subjects/$id")
			.build()
		val response = okHttp.newCall(request).await().parseJson()
		if (response.optInt("type") != SUBJECT_TYPE_BOOK) {
			throw IOException("Bangumi subject $id is not a book/manga subject")
		}
		return ScrobblerMangaInfo(
			id = response.getLong("id"),
			name = response.primaryName(),
			cover = response.pickImageUrl(),
			url = "$BASE_WEB_URL/subject/$id",
			descriptionHtml = response.optString("summary").replace("\n", "<br>"),
		)
	}

	override suspend fun createRate(mangaId: Long, scrobblerMangaId: Long) {
		postCollectionPatch(
			subjectId = scrobblerMangaId,
			payload = JSONObject().apply {
				put("type", COLLECTION_DOING)
				put("ep_status", 0)
			},
			isCreate = true,
		)
		db.getScrobblingDao().upsert(
			ScrobblingEntity(
				scrobbler = ScrobblerService.BANGUMI.id,
				id = scrobblerMangaId.toInt(),
				mangaId = mangaId,
				targetId = scrobblerMangaId,
				status = COLLECTION_DOING.toString(),
				chapter = 0,
				comment = null,
				rating = 0f,
			),
		)
	}

	override suspend fun updateRate(rateId: Int, mangaId: Long, chapter: Int, volume: Int) {
		val normalizedChapter = chapter.coerceAtLeast(0)
		val normalizedVolume = volume.coerceAtLeast(0)
		postCollectionPatch(
			subjectId = rateId.toLong(),
			payload = JSONObject().apply {
				put("ep_status", normalizedChapter)
				if (normalizedVolume > 0) {
					put("vol_status", normalizedVolume)
				}
			},
			isCreate = false,
		)
		val old = checkNotNull(db.getScrobblingDao().find(ScrobblerService.BANGUMI.id, mangaId))
		db.getScrobblingDao().upsert(
			ScrobblingEntity(
				scrobbler = old.scrobbler,
				id = old.id,
				mangaId = old.mangaId,
				targetId = old.targetId,
				status = old.status,
				chapter = normalizedChapter,
				comment = old.comment,
				rating = old.rating,
			),
		)
	}

	override suspend fun updateRate(rateId: Int, mangaId: Long, rating: Float, status: String?, comment: String?) {
		val old = checkNotNull(db.getScrobblingDao().find(ScrobblerService.BANGUMI.id, mangaId))
		val payload = JSONObject().apply {
			status?.toIntOrNull()?.takeIf(::isCollectionTypeValid)?.let {
				put("type", it)
			}
			put("rate", (rating * 10f).roundToInt().coerceIn(0, 10))
			if (comment != null) {
				put("comment", comment)
			}
		}
		postCollectionPatch(subjectId = rateId.toLong(), payload = payload, isCreate = false)
		db.getScrobblingDao().upsert(
			ScrobblingEntity(
				scrobbler = old.scrobbler,
				id = old.id,
				mangaId = old.mangaId,
				targetId = old.targetId,
				status = status?.takeIf { it.toIntOrNull()?.let(::isCollectionTypeValid) == true } ?: old.status,
				chapter = old.chapter,
				comment = comment ?: old.comment,
				rating = rating.coerceIn(0f, 1f),
			),
		)
	}

	private suspend fun postCollectionPatch(subjectId: Long, payload: JSONObject, isCreate: Boolean) {
		val method = if (isCreate) "POST" else "PATCH"
		val requestBuilder = Request.Builder()
			.url("$BASE_API_URL/users/-/collections/$subjectId")
			.header(CommonHeaders.CONTENT_TYPE, JSON)
		if (isCreate) {
			requestBuilder.post(payload.toRequestBody())
		} else {
			requestBuilder.patch(payload.toRequestBody())
		}
		okHttp.newCall(requestBuilder.build()).await().use { response ->
			if (response.isSuccessful) {
				return
			}
			val errorBody = response.body.string()
			throw IOException("Bangumi collection $method failed (${response.code}): $errorBody")
		}
	}

	private fun isCollectionTypeValid(type: Int): Boolean {
		return type == COLLECTION_WISH ||
			type == COLLECTION_DONE ||
			type == COLLECTION_DOING ||
			type == COLLECTION_ON_HOLD ||
			type == COLLECTION_DROPPED
	}

	private fun JSONObject.primaryName(): String {
		return optString("name_cn").ifEmpty {
			optString("name").ifEmpty { "Bangumi #${optLong("id")}" }
		}
	}

	private fun JSONObject.secondaryName(): String? {
		val cn = optString("name_cn").ifEmpty { null }
		val raw = optString("name").ifEmpty { null }
		return if (raw == null || raw == cn) null else raw
	}

	private fun JSONObject.matches(query: String): Boolean {
		val q = query.trim()
		return optString("name", "").equals(q, ignoreCase = true) ||
			optString("name_cn", "").equals(q, ignoreCase = true)
	}

	private fun JSONObject.pickImageUrl(): String {
		val images = optJSONObject("images") ?: return ""
		return images.optString("large").ifEmpty {
			images.optString("common").ifEmpty {
				images.optString("medium").ifEmpty {
					images.optString("grid").ifEmpty { images.optString("small") }
				}
			}
		}
	}

	private fun JSONObject.toRequestBody() = toString().toRequestBody(JSON_MEDIA)
}


