package com.mystar.agent

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 8개 패키지 import 경계와 전역 싱글톤 부재를 정적 검증한다.
 */
class ArchitectureBoundaryTest {

    private fun resolveSourceRoot(): File {
        val candidates = listOf(
            File("src/main/java/com/mystar/agent"),
            File("app/src/main/java/com/mystar/agent"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("소스 루트를 찾을 수 없습니다. cwd=${File(".").absolutePath}")
    }

    private fun kotlinFilesUnder(root: File): List<File> =
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun packageImportBoundaries_areRespected() {
        val forbiddenByPackage = mapOf(
            "service" to setOf("tree", "tool", "llm", "core", "logging", "ui", "eval"),
            "tree" to setOf("tool", "llm", "core", "logging", "ui", "eval"),
            "tool" to setOf("llm", "core", "logging", "ui", "eval"),
            "llm" to setOf("service", "tree", "core", "logging", "ui", "eval"),
            "core" to setOf("service", "logging", "ui", "eval"),
            "logging" to setOf("service", "ui", "eval"),
            "ui" to setOf("llm", "eval"),
        )

        val root = resolveSourceRoot()
        val importRegex = Regex("""^\s*import\s+com\.mystar\.agent\.([a-zA-Z0-9_]+)\.""")
        val violations = mutableListOf<String>()

        for (file in kotlinFilesUnder(root)) {
            val rel = file.relativeTo(root).invariantSeparatorsPath
            val pkg = rel.substringBefore('/', missingDelimiterValue = "")
            val forbidden = forbiddenByPackage[pkg] ?: continue

            file.readLines(Charsets.UTF_8).forEachIndexed { index, line ->
                val match = importRegex.find(line) ?: return@forEachIndexed
                val importedPkg = match.groupValues[1]
                if (importedPkg in forbidden) {
                    violations.add("$rel:${index + 1} imports forbidden package '$importedPkg' -> ${line.trim()}")
                }
            }
        }

        assertTrue(
            "패키지 의존성 경계 위반:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun noLegacyGlobalSingletonsOrMutableTopLevelObjects() {
        val root = resolveSourceRoot()
        val forbiddenTokens = listOf(
            "ServiceStatus",
            "AgentTts",
            "LangSmithClient",
            "ToolRegistry",
            "object HitlSpeechRecognizer",
            "ReactAgent.shared",
            "AgentAccessibilityService.instance",
        )
        val topLevelObjectRegex = Regex("""^object\s+[A-Za-z0-9_]+""")
        val mutableVarRegex = Regex("""\bvar\s+""")
        val stringLiteralRegex = Regex(""""(?:\\.|[^"\\])*"""")
        val violations = mutableListOf<String>()

        for (file in kotlinFilesUnder(root)) {
            val rel = file.relativeTo(root).invariantSeparatorsPath
            val lines = file.readLines(Charsets.UTF_8)

            lines.forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
                val codeOnly = stringLiteralRegex.replace(line, "")
                for (token in forbiddenTokens) {
                    if (codeOnly.contains(token)) {
                        violations.add("$rel:${index + 1} contains forbidden singleton token '$token'")
                    }
                }
            }

            var i = 0
            while (i < lines.size) {
                if (topLevelObjectRegex.containsMatchIn(lines[i])) {
                    val declLine = i + 1
                    val header = lines[i]
                    if (header.contains("{")) {
                        var depth = header.count { it == '{' } - header.count { it == '}' }
                        var j = i + 1
                        while (j < lines.size && depth > 0) {
                            val bodyLine = lines[j]
                            val trimmed = bodyLine.trim()
                            // depth == 1 인 경우만 최상위 object의 직접 멤버 프로퍼티(함수 내부 지역 변수 제외)
                            if (depth == 1 && !trimmed.startsWith("//") && !trimmed.startsWith("*") && mutableVarRegex.containsMatchIn(trimmed)) {
                                violations.add("$rel:${j + 1} mutable var inside top-level object declared at line $declLine")
                            }
                            depth += bodyLine.count { it == '{' } - bodyLine.count { it == '}' }
                            j++
                        }
                        i = j
                        continue
                    }
                }
                i++
            }
        }

        assertTrue(
            "전역 싱글톤/가변 object 위반:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }
}
