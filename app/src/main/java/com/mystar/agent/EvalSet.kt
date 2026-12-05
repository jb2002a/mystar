package com.mystar.agent

import android.content.Context
import java.io.IOException

/**
 * 시나리오 데이터베이스 원본. 원본 파일은 docs/evaluation/scenario_database.md 하나이며,
 * 빌드 시 assets로 복사된다(app/build.gradle.kts의 copyEvalSet).
 *
 * HTML 마커 없이 비어 있지 않은 각 줄을 순서대로 태스크로 읽는다 (`1. ` 접두사 선택적 제거).
 * 목록 순서가 task_index (1-based).
 */
object EvalSet {
    const val ASSET_PATH = "eval/scenario_database.md"

    private val ITEM_REGEX = Regex("""^\d+\.\s+(.+)$""")

    fun load(context: Context): List<String> {
        val text = try {
            context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
        } catch (e: IOException) {
            ServiceStatus.appendLog("골든셋 읽기 실패 ($ASSET_PATH) — ${e.message}")
            return emptyList()
        }
        return parse(text)
    }

    fun parse(markdown: String): List<String> {
        return markdown.lines()
            .map { line ->
                val trimmed = line.trim()
                ITEM_REGEX.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed
            }
            .filter { it.isNotEmpty() }
    }
}
