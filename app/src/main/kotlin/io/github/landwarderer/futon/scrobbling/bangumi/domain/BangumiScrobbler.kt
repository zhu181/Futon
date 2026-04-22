package io.github.landwarderer.futon.scrobbling.bangumi.domain

import io.github.landwarderer.futon.core.db.MangaDatabase
import io.github.landwarderer.futon.core.parser.MangaRepository
import io.github.landwarderer.futon.scrobbling.bangumi.data.BangumiRepository
import io.github.landwarderer.futon.scrobbling.common.domain.Scrobbler
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblerService
import io.github.landwarderer.futon.scrobbling.common.domain.model.ScrobblingStatus
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BangumiScrobbler @Inject constructor(
	private val repository: BangumiRepository,
	db: MangaDatabase,
	mangaRepositoryFactory: MangaRepository.Factory,
) : Scrobbler(db, ScrobblerService.BANGUMI, repository, mangaRepositoryFactory) {

	init {
		statuses[ScrobblingStatus.PLANNED] = "1"
		statuses[ScrobblingStatus.READING] = "3"
		statuses[ScrobblingStatus.RE_READING] = "3"
		statuses[ScrobblingStatus.COMPLETED] = "2"
		statuses[ScrobblingStatus.ON_HOLD] = "4"
		statuses[ScrobblingStatus.DROPPED] = "5"
	}

	override suspend fun updateScrobblingInfo(
		mangaId: Long,
		rating: Float,
		status: ScrobblingStatus?,
		comment: String?,
	) {
		val entity = db.getScrobblingDao().find(scrobblerService.id, mangaId)
		requireNotNull(entity) { "Scrobbling info for manga $mangaId not found" }
		repository.updateRate(
			rateId = entity.id,
			mangaId = entity.mangaId,
			rating = rating,
			status = statuses[status],
			comment = comment,
		)
	}
}

