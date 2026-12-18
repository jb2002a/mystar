package com.mystar.agent.device

import android.graphics.Point
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * 직렬화 단계에서 수집한 단일 노드의 좌표·라벨·스크롤 노드 복사본.
 * ScreenTreeSerializer가 생성해 반환하고, ScreenNodeStore가 소유권을 넘겨받아 보관 및 recycle()한다.
 */
data class NodeRecord(
    val nodeId: String,
    val center: Point,
    val label: String,
    val scrollableNode: AccessibilityNodeInfo? = null,
)

/**
 * 마지막 화면 스냅샷에서 발급된 nodeId별 중심 좌표, 라벨, 스크롤 노드 참조를 보관한다.
 * 접근성 노드의 네이티브 메모리 누수를 막기 위해 새 스냅샷 전후와 서비스 종료 시 clear()로 recycle()을 보장한다.
 */
class ScreenNodeStore {

    private val coords = ConcurrentHashMap<String, Point>()
    private val labels = ConcurrentHashMap<String, String>()
    private val scrollRefs = ConcurrentHashMap<String, AccessibilityNodeInfo>()

    /** 보관 중인 모든 스크롤 노드 참조를 recycle()하고 매핑을 초기화한다. */
    fun clear() {
        for ((_, node) in scrollRefs) {
            node.recycle()
        }
        scrollRefs.clear()
        coords.clear()
        labels.clear()
    }

    /** LLM이 `[n3]`처럼 대괄호를 포함해 전달한 nodeId를 `n3` 형태로 정규화한다. */
    fun normalizeId(rawId: String): String =
        rawId.replace("[", "").replace("]", "").trim()

    /**
     * 기존 매핑을 모두 정리하고 새 캡처에서 수집한 노드 목록으로 한 번에 교체한다.
     * 전달된 scrollableNode의 소유권을 넘겨받으므로 호출자는 이후 해당 노드를 recycle()하지 않아야 한다.
     */
    fun replaceAll(records: List<NodeRecord>) {
        clear()
        for (record in records) {
            coords[record.nodeId] = record.center
            if (record.label.isNotEmpty()) {
                labels[record.nodeId] = record.label
            }
            if (record.scrollableNode != null) {
                scrollRefs[record.nodeId] = record.scrollableNode
            }
        }
    }

    /** 직렬화 중 수집한 노드 좌표, 라벨, 스크롤 가능 노드 복사본을 저장한다. */
    fun record(
        nodeId: String,
        center: Point,
        label: String,
        scrollableNode: AccessibilityNodeInfo? = null,
    ) {
        coords[nodeId] = center
        if (label.isNotEmpty()) {
            labels[nodeId] = label
        }
        if (scrollableNode != null) {
            scrollRefs[nodeId] = AccessibilityNodeInfo.obtain(scrollableNode)
        }
    }

    fun getCoordinates(nodeId: String): Point? = coords[normalizeId(nodeId)]

    fun getScrollRef(nodeId: String): AccessibilityNodeInfo? = scrollRefs[normalizeId(nodeId)]

    /** 로그 출력용으로 `n12 "라벨"` 형식을 반환하고, 라벨이 없으면 id만 반환한다. */
    fun describeNode(nodeId: String): String {
        val id = normalizeId(nodeId)
        val label = labels[id]
        return if (label.isNullOrEmpty()) id else "$id \"$label\""
    }

    /**
     * 마지막 스냅샷에서 후보 라벨을 부분 포함하는 첫 번째 nodeId를 찾는다.
     * 공백과 대소문자는 무시해 "모두 닫기, 버튼" 같은 접근성 라벨 표기 차이를 흡수한다.
     */
    fun findNodeIdByLabel(candidates: List<String>): String? {
        val wanted = candidates.map { normalizeLabel(it) }
        return labels.entries.firstOrNull { entry ->
            val label = normalizeLabel(entry.value)
            wanted.any { it.isNotEmpty() && label.contains(it) }
        }?.key
    }

    private fun normalizeLabel(raw: String): String =
        raw.filterNot { it.isWhitespace() }.lowercase()
}
