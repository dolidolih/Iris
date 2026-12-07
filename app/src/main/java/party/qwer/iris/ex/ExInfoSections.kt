package party.qwer.iris.ex

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * `/ex/info` 에 붙는 추가 구역.
 *
 * 기능마다 자기 구역을 여기에 등록하면 `/ex/info` 응답의 최상위 키로 붙는다
 * (`sender`, `kakao`, `logs` …). [ExInfoResponse] 에 필드를 계속 더하지 않으므로, 여러 기능을 따로
 * 만들어도 같은 줄을 고치지 않는다. 기본 필드(`name`, `version`, `auth` …)와 이름이 겹치면 기본 필드가 이긴다.
 */
object ExInfoSections {
    private val providers = LinkedHashMap<String, () -> JsonElement>()

    @Synchronized
    fun register(name: String, provider: () -> JsonElement) {
        providers[name] = provider
    }

    @Synchronized
    fun unregister(name: String) {
        providers.remove(name)
    }

    /** 구역마다 지금 값을 만든다. 한 구역이 실패해도 `/ex/info` 는 응답한다 — 그 구역에 `error` 만 남긴다. */
    fun snapshot(): Map<String, JsonElement> {
        val current = synchronized(this) { providers.toList() }
        return current.associate { (name, provider) ->
            name to runCatching { provider() }.getOrElse { e ->
                buildJsonObject { put("error", JsonPrimitive(e.toString())) }
            }
        }
    }
}
