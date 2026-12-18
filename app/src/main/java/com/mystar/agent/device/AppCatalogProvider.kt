package com.mystar.agent.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * 런처에 노출된 설치 앱 목록을 "이름 | 패키지" 형식으로 조회한다.
 * 라운드 1 LLM 컨텍스트에 실행 가능한 앱 목록을 주입할 때 자기 앱(호스트)을 제외하기 위해 사용한다.
 */
class AppCatalogProvider(
    private val context: Context,
) {

    /**
     * 설치된 런처 앱 목록을 정렬된 줄바꿈 문자열로 반환한다.
     */
    fun listInstalledApps(): String {
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            if (resolveInfos.isEmpty()) {
                return "(설치된 런처 앱 없음)"
            }

            val selfPackage = context.packageName
            val lines = resolveInfos
                .filter { it.activityInfo.packageName != selfPackage }
                .map { info ->
                    val label = info.loadLabel(pm).toString()
                    val pkg = info.activityInfo.packageName
                    "$label | $pkg"
                }
                .distinct()
                .sorted()

            if (lines.isEmpty()) {
                "(설치된 런처 앱 없음)"
            } else {
                lines.joinToString("\n")
            }
        } catch (e: Exception) {
            "(앱 목록 조회 실패: ${e.message})"
        }
    }
}
