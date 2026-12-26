package com.fersaiyan.cyanbridge.shared.audio

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AimbPlanTest {
    private val press = assertNotNull(AimbPlan.hex("435302000300200a000012000801120c080010807d1801201428807d1802"))

    @Test
    fun anEmptyPlanLeavesEverythingToTheApp() {
        val plan = assertNotNull(AimbPlan.read("{}"))
        assertNull(plan.wantsPhoto("what is this"))
        assertNull(plan.stepsFor(press))
        assertNull(AimbPlan.read("not a plan"))
    }

    @Test
    fun wordsAndRulesComeFromTheServer() {
        val plan = assertNotNull(
            AimbPlan.read(
                """{"photoWords":["\\bidentify\\b","["],"noPhotoWords":["identify yourself"],"later":1,
                "rules":[{"message":"^435302000300.{12}0801","steps":[{"what":"question","text":"What is this?","photo":true}]}]}""",
            ),
        )
        assertEquals(true, plan.wantsPhoto("Identify the bird"))
        assertEquals(false, plan.wantsPhoto("identify yourself"))
        assertNull(plan.wantsPhoto("hello"))
        assertEquals("What is this?", plan.stepsFor(press)?.single()?.text)
        assertNull(plan.stepsFor(assertNotNull(AimbPlan.hex("4353020000020e00000008000801100118002000"))))
    }

    @Test
    fun dangerousRequestsAreNeverWritten() {
        for (type in listOf(10, 15, 16)) assertTrue(AimbPlan.mayWrite(1, type))
        for (type in listOf(3, 5, 6)) assertFalse(AimbPlan.mayWrite(1, type))
        assertTrue(AimbPlan.mayWrite(1, 4))
        assertFalse(AimbPlan.mayWrite(1, 4, 1))
        assertTrue(AimbPlan.mayWrite(1, 10, 100))
        assertFalse(AimbPlan.mayWrite(1, 10, 101))
        for (group in listOf(-1, 2, 4, 5)) for (type in 0..30) assertFalse(AimbPlan.mayWrite(group, type))
        assertNull(AimbPlan.hex("0x"))
        assertContentEquals(byteArrayOf(8, 1), AimbPlan.hex("0801"))
        assertTrue(AimbPlan.readAnswer("""{"ask":true}""").ask)
        assertFalse(AimbPlan.readAnswer("").ask)
    }

    @Test
    fun aConversationIsDescribedByTheServer() {
        val answer = AimbPlan.readAnswer(
            """{"steps":[{"what":"listen","ms":900,"open":[{"what":"write","group":3,"type":0,"payload":"0807"}]},{"what":"interpret","lang":"ja-JP"}],"want":["a.jpg"]}""",
        )
        assertEquals("0807", answer.steps[0].open.single().payload)
        assertEquals("ja-JP", answer.steps[1].lang)
        assertEquals(listOf("a.jpg"), answer.want)
    }
}
