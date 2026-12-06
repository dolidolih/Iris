package party.qwer.iris.ex

/**
 * QueryGuard — `/query` 를 읽기 전용으로 묶는다.
 *
 * `/query` 는 실제 KakaoTalk DB 가 ATTACH 된 연결에서 임의 SQL 을 돌린다. 봇은 조회만
 * 하므로 기본은 SELECT 계열만 허용하고, 쓰기가 꼭 필요한 운영자만 `IRIS_QUERY_WRITE=on`
 * 으로 연다.
 */
object QueryGuard {
    /** `IRIS_QUERY_WRITE=on` 인가 — /ex/info 진단용. */
    val writeAllowed: Boolean get() = writeEnabled

    private val writeEnabled: Boolean = parseWriteEnabled(System.getenv("IRIS_QUERY_WRITE"))

    private val WORD = Regex("[A-Za-z_]+")

    /** `IRIS_QUERY_WRITE` — `on` 일 때만 쓰기를 연다. */
    fun parseWriteEnabled(value: String?): Boolean =
        value.orEmpty().trim().equals("on", ignoreCase = true)

    fun isAllowed(sql: String, write: Boolean = writeEnabled): Boolean = write || isReadOnly(sql)

    /** 허용되지 않으면 예외 — `/query` 는 이 메시지를 `error` 필드로 돌려준다. */
    fun check(sql: String, write: Boolean = writeEnabled) {
        if (!isAllowed(sql, write)) {
            throw IllegalArgumentException(
                "write statements are disabled on /query (set IRIS_QUERY_WRITE=on to allow)"
            )
        }
    }

    /** 문자열 리터럴·주석을 걷어낸 뒤 첫 키워드로 판정한다. */
    fun isReadOnly(sql: String): Boolean {
        val words = WORD.findAll(strip(sql)).map { it.value.uppercase() }.toList()
        return when (words.firstOrNull()) {
            "SELECT", "VALUES" -> true
            // WITH 절 뒤에는 INSERT/UPDATE/DELETE 가 올 수 있다. EXPLAIN 도 같은 규칙으로 본다.
            "WITH", "EXPLAIN" -> {
                val tail = words.drop(1)
                if (tail.any { it == "INSERT" || it == "UPDATE" || it == "DELETE" }) return false
                // replace() 함수는 허용하고 `REPLACE INTO` 만 막는다.
                tail.zipWithNext().none { (a, b) -> a == "REPLACE" && b == "INTO" }
            }
            else -> false
        }
    }

    /** '...' "..." `...` [...] 리터럴/식별자와 -- , C 스타일 주석을 공백으로 바꾼다. */
    internal fun strip(sql: String): String {
        val out = StringBuilder(sql.length)
        var i = 0
        val n = sql.length
        while (i < n) {
            val c = sql[i]
            when {
                c == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    while (i < n && sql[i] != '\n') i++
                    out.append(' ')
                }
                c == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    val end = sql.indexOf("*/", i + 2)
                    i = if (end < 0) n else end + 2
                    out.append(' ')
                }
                c == '\'' || c == '"' || c == '`' -> {
                    i++
                    while (i < n) {
                        if (sql[i] == c) {
                            if (i + 1 < n && sql[i + 1] == c) { i += 2; continue }
                            break
                        }
                        i++
                    }
                    i++
                    out.append(' ')
                }
                c == '[' -> {
                    val end = sql.indexOf(']', i + 1)
                    i = if (end < 0) n else end + 1
                    out.append(' ')
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
