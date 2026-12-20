package com.mystar.agent.tool

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSchemasAndParserTest {

    @Test
    fun definitions_containsExactSevenExpectedTools() {
        val names = ToolSchemas.definitions.map { it.name }.toSet()

        assertEquals(
            setOf("open_app", "tap_node", "input_text", "back", "scroll", "ask_user", "finish"),
            names,
        )
        assertEquals(7, ToolSchemas.definitions.size)
    }

    @Test
    fun openAppSchema_usesPackageParameter() {
        val openApp = ToolSchemas.findByName("open_app")!!
        val props = openApp.parameters["properties"]!!.jsonObject
        val required = openApp.parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content }

        assertTrue("package" in props)
        assertEquals(listOf("package", "reason"), required)
    }

    @Test
    fun scrollSchema_supportsFourDirectionsAndOptionalNodeId() {
        val scroll = ToolSchemas.findByName("scroll")!!
        val props = scroll.parameters["properties"]!!.jsonObject
        val directionEnum = props["direction"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        val required = scroll.parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content }

        assertEquals(listOf("up", "down", "left", "right"), directionEnum)
        assertTrue("node_id" in props)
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
    fun extractReason_returnsTrimmedReasonOrNull() {
        assertEquals("확인", ToolArgParser.extractReason("""{"reason":"  확인  "}"""))
        assertNull(ToolArgParser.extractReason("""{"reason":"   "}"""))
        assertNull(ToolArgParser.extractReason("invalid"))
        assertNotNull(ToolSchemas.findByName("finish"))
    }
}
