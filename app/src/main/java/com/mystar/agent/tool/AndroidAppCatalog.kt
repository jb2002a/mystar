package com.mystar.agent.tool

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * 런처에 보이는 설치 앱 목록을 "이름 | 패키지" 한 줄씩 반환하는 Android 구현체.
 * 자기 앱은 제외한다.
 */
class AndroidAppCatalog(context: Context) : AppCatalog {
    private val appContext = context.applicationContext

    override fun buildCatalog(): String {
        return try {
            val pm = appContext.packageManager
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            val entries = resolveInfos.map { info ->
                info.loadLabel(pm).toString() to info.activityInfo.packageName
            }
            formatCatalog(entries, appContext.packageName)
        } catch (e: Exception) {
            "(앱 목록 조회 실패: ${e.message})"
        }
    }

    companion object {
        const val EMPTY_CATALOG = "(설치된 런처 앱 없음)"

        fun formatCatalog(entries: List<Pair<String, String>>, selfPackage: String): String {
            val lines = entries
                .filter { (_, pkg) -> pkg != selfPackage }
                .map { (label, pkg) -> "$label | $pkg" }
                .distinct()
                .sorted()
            return if (lines.isEmpty()) EMPTY_CATALOG else lines.joinToString("\n")
        }
    }
}
