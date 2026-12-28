package com.mystar.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSchemasAndParserTest {

    @Test
    fun definitions_containsExactNineExpectedTools() {
        val names = ToolSchemas.definitions.map { it.name }.toSet()

        assertEquals(
            setOf("open_app", "tap_node", "input_text", "back", "scroll", "set_slider", "wait", "ask_user", "finish"),
            names,
        )
        assertEquals(9, ToolSchemas.definitions.size)
    }

    @Test
    fun allTools_includeRequiredReasonLast() {
        for (def in ToolSchemas.definitions) {
            val lastParam = def.parameters.lastOrNull()
            assertNotNull("도구 ${def.name}에 파라미터가 있어야 함", lastParam)
            assertEquals("도구 ${def.name}의 마지막 파라미터는 reason이어야 함", "reason", lastParam!!.name)
            assertTrue("도구 ${def.name}의 reason은 필수여야 함", lastParam.required)
            assertEquals(
                "도구 ${def.name}의 reason 설명이 일치해야 함",
                "툴 선택의 간단한 근거를 한 문장으로 작성한다.",
                lastParam.description,
            )
            assertTrue("도구 ${def.name}에 thought 파라미터가 남아있으면 안 됨", def.parameters.none { it.name == "thought" })
        }
    }

    @Test
    fun openAppSchema_usesPackageParameter() {
        val openApp = ToolSchemas.findByName("open_app")!!
        val paramNames = openApp.parameters.map { it.name }
        val required = openApp.parameters.filter { it.required }.map { it.name }

        assertTrue("package" in paramNames)
        assertEquals(listOf("package", "reason"), required)
    }

    @Test
    fun scrollSchema_supportsFourDirectionsAndOptionalNodeId() {
        val scroll = ToolSchemas.findByName("scroll")!!
        val byName = scroll.parameters.associateBy { it.name }
        val required = scroll.parameters.filter { it.required }.map { it.name }

        assertEquals(listOf("up", "down", "left", "right"), byName["direction"]!!.enumValues)
        assertTrue("node_id" in byName)
        assertEquals(listOf("direction", "reason"), required)
    }

    @Test
    fun parseObject_handlesBlankValidAndInvalidJson() {
        val blank = ToolArgParser.parseObject("   ")
        assertTrue(blank is ArgsParseResult.Ok)
        assertTrue((blank as ArgsParseResult.Ok).args.isEmpty())

        val valid = ToolArgParser.parseObject("""{"node_id":"n3","reason":"버튼 탭"}""")
        assertTrue(valid is ArgsParseResult.Ok)
        val args = (valid as ArgsParseResult.Ok).args
        assertEquals("n3", ToolArgParser.requireString(args, "node_id"))
        assertEquals("버튼 탭", ToolArgParser.optionalString(args, "reason"))

        assertTrue(ToolArgParser.parseObject("[1, 2, 3]") is ArgsParseResult.Error)
        assertTrue(ToolArgParser.parseObject("{broken") is ArgsParseResult.Error)
    }

    @Test
    fun parseNodeId_normalizesSupportedFormatsAndRejectsInvalid() {
        assertEquals(3, ToolArgParser.parseNodeId("n3"))
        assertEquals(12, ToolArgParser.parseNodeId(" [N12] "))
        assertEquals(7, ToolArgParser.parseNodeId("7"))

        assertNull(ToolArgParser.parseNodeId(""))
        assertNull(ToolArgParser.parseNodeId("n0"))
        assertNull(ToolArgParser.parseNodeId("-5"))
        assertNull(ToolArgParser.parseNodeId("abc"))
    }

    @Test
    fun setSliderSchema_requiresNodeIdPercentAndReason() {
        val setSlider = ToolSchemas.findByName("set_slider")!!
        val required = setSlider.parameters.filter { it.required }.map { it.name }

        assertEquals(listOf("node_id", "percent", "reason"), required)
    }

    @Test
    fun waitSchema_requiresOnlyReason() {
        val wait = ToolSchemas.findByName("wait")!!
        val required = wait.parameters.filter { it.required }.map { it.name }

        assertEquals(listOf("reason"), required)
    }

    @Test
    fun requireFloat_parsesStringAndNumericJson() {
        val fromStr = (ToolArgParser.parseObject("""{"percent":"100"}""") as ArgsParseResult.Ok).args
        assertEquals(100f, ToolArgParser.requireFloat(fromStr, "percent"))

        val fromNum = (ToolArgParser.parseObject("""{"percent":50.5}""") as ArgsParseResult.Ok).args
        assertEquals(50.5f, ToolArgParser.requireFloat(fromNum, "percent"))

        val invalid = (ToolArgParser.parseObject("""{"percent":"abc"}""") as ArgsParseResult.Ok).args
        assertNull(ToolArgParser.requireFloat(invalid, "percent"))
    }

    @Test
    fun extractReason_returnsTrimmedReasonOrNull() {
        assertEquals("확인", ToolArgParser.extractReason("""{"reason":"  확인  "}"""))
        assertNull(ToolArgParser.extractReason("""{"reason":"   "}"""))
        assertNull(ToolArgParser.extractReason("invalid"))
        assertNotNull(ToolSchemas.findByName("finish"))
    }
}
