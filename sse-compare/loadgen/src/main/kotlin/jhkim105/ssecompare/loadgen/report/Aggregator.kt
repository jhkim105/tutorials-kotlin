package jhkim105.ssecompare.loadgen.report

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.oshai.kotlinlogging.KotlinLogging
import jhkim105.ssecompare.loadgen.BenchmarkRunResult
import java.io.File
import kotlin.math.abs

private val logger = KotlinLogging.logger {}

data class AggregatedRow(
    val combination: String,
    val scenario: String,
    val stageName: String,
    val runs: Int,
    val medianTtfbP95: Double,
    val medianGapP50: Double,
    val medianGapP95: Double,
    val medianGapP99: Double,
    val medianErrorRatePct: Double,
    val medianThroughputEvPerSec: Double,
    val maxP95DeviationPct: Double,
    val maxThroughputDeviationPct: Double,
    val deviationWarning: Boolean,
    val limitReached: Boolean,
    val medianThreads: Double?,
    val medianHeapMb: Double?,
)

object Aggregator {
    private val objectMapper = jacksonObjectMapper()

    fun aggregate(resultsDir: File): List<AggregatedRow> {
        val jsonFiles = resultsDir.walkTopDown()
            .filter { it.isFile && it.extension == "json" && it.name != "combinations.json" }
            .toList()

        if (jsonFiles.isEmpty()) {
            logger.warn { "No benchmark result JSON files found under ${resultsDir.absolutePath}" }
            return emptyList()
        }

        val runs = jsonFiles.mapNotNull { file ->
            runCatching { objectMapper.readValue<BenchmarkRunResult>(file) }
                .onFailure { logger.warn { "Skipping unreadable result file ${file.name}: ${it.message}" } }
                .getOrNull()
        }

        data class GroupKey(val combo: String, val scenario: String, val stage: String)

        val grouped = runs.flatMap { run ->
            run.stages.map { st -> GroupKey(run.combination, run.scenario, st.stageName) to st }
        }.groupBy({ it.first }, { it.second })

        return grouped.entries
            .sortedWith(compareBy({ it.key.scenario }, { it.key.combo }, { it.value.first().targetConnections }))
            .map { (key, stages) ->
                val ttfbP95s = stages.map { it.client.ttfbMs.p95 }
                val gapP50s = stages.map { it.client.eventGapMs.p50 }
                val gapP95s = stages.map { it.client.eventGapMs.p95 }
                val gapP99s = stages.map { it.client.eventGapMs.p99 }
                val errPcts = stages.map { it.client.errorRate * 100.0 }
                val tps = stages.map { it.client.throughputEventsPerSec }
                val threads = stages.mapNotNull { it.server.liveThreads }
                val heaps = stages.mapNotNull { it.server.heapMb }

                val medP95 = median(gapP95s)
                val medTp = median(tps)
                val p95Dev = maxDeviationPct(gapP95s, medP95)
                val tpDev = maxDeviationPct(tps, medTp)

                AggregatedRow(
                    combination = key.combo,
                    scenario = key.scenario,
                    stageName = key.stage,
                    runs = stages.size,
                    medianTtfbP95 = median(ttfbP95s),
                    medianGapP50 = median(gapP50s),
                    medianGapP95 = medP95,
                    medianGapP99 = median(gapP99s),
                    medianErrorRatePct = median(errPcts),
                    medianThroughputEvPerSec = medTp,
                    maxP95DeviationPct = p95Dev,
                    maxThroughputDeviationPct = tpDev,
                    deviationWarning = stages.size >= 2 && (p95Dev > 15.0 || tpDev > 15.0),
                    limitReached = stages.any { it.limitReached },
                    medianThreads = if (threads.isEmpty()) null else median(threads),
                    medianHeapMb = if (heaps.isEmpty()) null else median(heaps),
                )
            }
    }

    fun writeCsvAndReport(resultsDir: File) {
        val rows = aggregate(resultsDir)
        val csvFile = File(resultsDir, "summary.csv")
        csvFile.writeText(buildCsv(rows))
        logger.info { "Wrote CSV summary to ${csvFile.absolutePath}" }

        val mdFile = File(resultsDir, "RESULTS.md")
        mdFile.writeText(buildMarkdown(rows))
        logger.info { "Wrote Markdown report to ${mdFile.absolutePath}" }
    }

    private fun buildCsv(rows: List<AggregatedRow>): String = buildString {
        appendLine("combination,scenario,stage,runs,ttfb_p95_ms,gap_p50_ms,gap_p95_ms,gap_p99_ms,error_rate_pct,events_per_sec,p95_dev_pct,tp_dev_pct,dev_warning,limit_reached,threads,heap_mb")
        rows.forEach { r ->
            appendLine(
                listOf(
                    r.combination,
                    r.scenario,
                    r.stageName,
                    r.runs,
                    "%.1f".format(r.medianTtfbP95),
                    "%.1f".format(r.medianGapP50),
                    "%.1f".format(r.medianGapP95),
                    "%.1f".format(r.medianGapP99),
                    "%.2f".format(r.medianErrorRatePct),
                    "%.1f".format(r.medianThroughputEvPerSec),
                    "%.1f".format(r.maxP95DeviationPct),
                    "%.1f".format(r.maxThroughputDeviationPct),
                    r.deviationWarning,
                    r.limitReached,
                    r.medianThreads?.let { "%.0f".format(it) } ?: "",
                    r.medianHeapMb?.let { "%.1f".format(it) } ?: "",
                ).joinToString(","),
            )
        }
    }

    private fun buildMarkdown(rows: List<AggregatedRow>): String = buildString {
        appendLine("# SSE Compare 베스트 아키텍처 벤치마크 결과 보고서")
        appendLine()
        appendLine("## 1. 실행 환경 및 공통 설정 (FR-013, FR-017)")
        appendLine()
        appendLine("| 항목 | 설정값 |")
        appendLine("|------|--------|")
        appendLine("| 런타임 | Java 21, Kotlin 1.9.25, Spring Boot 3.4.4 |")
        appendLine("| 컨테이너 제한 | `cpus: 2.0`, `memory: 1g` |")
        appendLine("| JVM 옵션 | `-Xmx512m -Xms512m -XX:+UseG1GC` |")
        appendLine("| Tomcat 설정 (`mvc-vt`) | `threads.virtual.enabled: true`, `max-connections: 20000`, `accept-count: 1000` |")
        appendLine("| DB 커넥션 풀 (S2) | HikariCP `maximum-pool-size: 10`, R2DBC `max-size: 10` (획득 타임아웃 5s) |")
        appendLine("| 한계 판정 기준 (SC-002) | 에러율 > 1% 또는 이벤트 간 지연 p99 > 2 × `intervalMs` |")
        appendLine("| 해석 주의 | 로컬 macOS Docker Desktop 결과는 절대 수치가 아닌 **아키텍처 간 상대 비교용** |")
        appendLine()
        appendLine("## 2. 시나리오별 측정 비교표")
        appendLine()
        if (rows.isEmpty()) {
            appendLine("_아직 수집된 벤치마크 결과가 없습니다. `./scripts/run-benchmark.sh <arch> <scenario>` 실행 후 `--report`로 재생성하세요._")
        } else {
            appendLine("| 시나리오 | 아키텍처 | 단계 | 반복 | TTFB p95(ms) | Gap p50/p95/p99(ms) | 에러율(%) | 처리량(ev/s) | 편차 경고(±15%) | 한계 | 스레드 | Heap(MB) |")
            appendLine("|----------|----------|------|------|--------------|---------------------|-----------|--------------|-----------------|------|--------|----------|")
            rows.forEach { r ->
                val warn = if (r.deviationWarning) "⚠️ p95:${"%.1f".format(r.maxP95DeviationPct)}% tp:${"%.1f".format(r.maxThroughputDeviationPct)}%" else "OK"
                val lim = if (r.limitReached) "LIMIT" else "-"
                appendLine(
                    "| ${r.scenario} | ${r.combination} | ${r.stageName} | ${r.runs} | " +
                        "${"%.1f".format(r.medianTtfbP95)} | " +
                        "${"%.1f".format(r.medianGapP50)} / ${"%.1f".format(r.medianGapP95)} / ${"%.1f".format(r.medianGapP99)} | " +
                        "${"%.2f".format(r.medianErrorRatePct)} | " +
                        "${"%.1f".format(r.medianThroughputEvPerSec)} | $warn | $lim | " +
                        "${r.medianThreads?.let { "%.0f".format(it) } ?: "-"} | " +
                        "${r.medianHeapMb?.let { "%.1f".format(it) } ?: "-"} |",
                )
            }
        }
        appendLine()
        appendLine("## 3. 실무 도입 선택 가이드 (SC-007)")
        appendLine()
        appendLine("| 워크로드 / 팀 상황 | 추천 아키텍처 | 근거 및 트레이드오프 |")
        appendLine("|-------------------|---------------|----------------------|")
        appendLine("| **기존 Spring MVC + JPA 기반 서비스** | **`mvc-vt`** (MVC + `SseEmitter` + Virtual Thread + JPA) | `spring.threads.virtual.enabled=true`로 기존 플랫폼 스레드 고갈 한계를 돌파하며 JPA·QueryDSL·서블릿 생태계를 그대로 유지한다. 코드 복잡도와 마이그레이션 비용이 가장 낮다. |")
        appendLine("| **WebFlux 도입 + 기존 JPA/JDBC 유지 필요** | **`webflux-jdbc`** (WebFlux + `Flow` + JDBC `Dispatchers.IO` 격리) | R2DBC 전환 없이 Netty 기반 SSE 확장성을 얻는 절충안이다. 다만 DB 구간은 `Dispatchers.IO`와 커넥션 풀에 묶이므로 `mvc-vt` 대비 실익을 측정 수치로 반드시 비교해야 한다. |")
        appendLine("| **신규 고동시성 I/O 중심 서비스 (LLM 프록시 등)** | **`webflux-r2dbc`** (WebFlux + `Flow` + R2DBC) | Netty 논블로킹 이벤트 루프와 코루틴 `Flow`, R2DBC로 엔드투엔드 논블로킹을 완성해 연결당 메모리·스레드 오버헤드가 가장 적다. 단, R2DBC 학습·운영 비용과 JPA 미지원 트레이드오프가 있다. |")
    }

    internal fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2.0 else sorted[mid]
    }

    internal fun maxDeviationPct(values: List<Double>, center: Double): Double {
        if (values.size < 2 || center == 0.0) return 0.0
        return values.maxOf { abs(it - center) / abs(center) * 100.0 }
    }
}
