package jp.co.translacat.languagelearning.features.growth.application

import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthActivityPage
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthSnapshot
import jp.co.translacat.languagelearning.features.growth.domain.policy.GrowthPolicy
import java.time.LocalDate

/** 현재 LL 트랜잭션에 커밋된 성장 자료만 조회한다. 조회는 학습자를 생성하지 않는다. */
internal class QueryGrowth(private val work: GrowthUnitOfWork) {
    /** 호출자 계정의 프로필·요청 키워드와 신호를 한 읽기 트랜잭션에서 조회한다. 키워드 필터는 최대 500개를 받는다. */
    suspend fun snapshot(userId: Long, keys: List<String>?): GrowthSnapshot {
        require(userId > 0 && (keys == null || keys.size <= 500))

        return work.read {
            requireActiveIfPresent(userId)
            // 계정 접근 상태를 확인한 뒤 그 읽기 시점의 프로필과 관련 자료만 한 응답에 담는다.
            GrowthSnapshot(
                userId, records.profile(userId), records.masteries(userId, keys, if (keys == null) 100 else 500),
                GrowthPolicy.signalTypes.associateWith { records.signals(userId, it, 100) },
            )
        }
    }

    /** 날짜·출처 범위에서 커서 이후 활동과 지표를 최대 25개 반환한다. 같은 읽기 시점의 변경 revision을 포함한다. */
    suspend fun activities(
        userId: Long,
        source: String?,
        from: LocalDate,
        to: LocalDate,
        after: Long,
    ): GrowthActivityPage {
        require(userId > 0 && (source == null || source in GrowthPolicy.sources))
        require(!to.isBefore(from) && after >= 0)

        // 페이지와 버전을 같은 읽기 트랜잭션에서 구해 페이지 사이의 변경을 감지한다.
        return work.read {
            requireActiveIfPresent(userId)
            val revision = records.activityRevision(userId)
            val values = records.activities(userId, source, from, to, after, 26)

            // 한 건 더 읽은 결과는 다음 커서 판단에만 쓰고 실제 페이지의 활동과 지표를 조립한다.
            val page = values.take(25)
            GrowthActivityPage(
                userId, page.map { it to records.metrics(it.id) },
                if (values.size > 25) page.last().id else null, revision.toString(),
            )
        }
    }
}
