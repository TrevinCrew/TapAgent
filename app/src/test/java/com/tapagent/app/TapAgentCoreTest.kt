package com.tapagent.app

import com.tapagent.app.agent.ActionParser
import com.tapagent.app.data.AgentAction
import com.tapagent.app.data.CoordinateMapper
import com.tapagent.app.data.KnowledgeJsonCodec
import com.tapagent.app.data.TaughtTarget
import com.tapagent.app.data.TaughtWorkflow
import com.tapagent.app.data.WorkflowStep
import com.tapagent.app.data.WorkflowStepType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TapAgentCoreTest {

    @Test
    fun coordinateMapper_roundTripAndClamping() {
        assertEquals(500, CoordinateMapper.toNormalized(540f, 1080))
        assertEquals(540f, CoordinateMapper.toPixel(500, 1080), 0.1f)
        assertEquals(0, CoordinateMapper.toNormalized(-50f, 1080))
        assertEquals(1000, CoordinateMapper.toNormalized(2000f, 1080))
        assertEquals(1080f, CoordinateMapper.toPixel(1500, 1080), 0.1f)
    }

    @Test
    fun actionParser_parsesTapWithMarkdownFences() {
        val raw = """
            ```json
            {"action": "tap", "x": 820, "y": 910, "reason": "Click the Claim button"}
            ```
        """.trimIndent()
        val action = ActionParser.parse(raw)
        assertTrue(action is AgentAction.Tap)
        val tap = action as AgentAction.Tap
        assertEquals(820, tap.normX)
        assertEquals(910, tap.normY)
        assertEquals("Click the Claim button", tap.reason)
    }

    @Test
    fun actionParser_parsesTapTargetAndRunWorkflowAndDone() {
        val t = ActionParser.parse("""{"action":"tap_target","target":"Collect Reward","reason":"Reward ready"}""")
        assertTrue(t is AgentAction.TapTarget)
        assertEquals("Collect Reward", (t as AgentAction.TapTarget).targetName)

        val w = ActionParser.parse("""{"action":"run_workflow","workflow":"Daily Loop","reason":"Run macro"}""")
        assertTrue(w is AgentAction.RunWorkflow)
        assertEquals("Daily Loop", (w as AgentAction.RunWorkflow).workflowName)

        val d = ActionParser.parse("""{"action":"done","summary":"All rewards collected","reason":"No badges left"}""")
        assertTrue(d is AgentAction.Done)
        assertEquals("All rewards collected", (d as AgentAction.Done).summary)

        val el = ActionParser.parse("""<thought>I should click Play</thought>{"action":"tap_element","id":4,"reason":"Tap Play"}""")
        assertTrue(el is AgentAction.TapElement)
        assertEquals(4, (el as AgentAction.TapElement).elementId)

        val floatTap = ActionParser.parse("""{"action":"tap","x":0.25,"y":0.8,"reason":"Bottom left"}""")
        assertTrue(floatTap is AgentAction.Tap)
        assertEquals(250, (floatTap as AgentAction.Tap).normX)
        assertEquals(800, floatTap.normY)

        val arrTap = ActionParser.parse("""{"action":"tap","point":[740,120],"reason":"Top right"}""")
        assertTrue(arrTap is AgentAction.Tap)
        assertEquals(740, (arrTap as AgentAction.Tap).normX)
        assertEquals(120, arrTap.normY)

        val missingCoords = ActionParser.parse("""{"action":"tap","reason":"forgot coords"}""")
        assertTrue(missingCoords is AgentAction.Wait)
    }

    @Test
    fun knowledgeJsonCodec_roundTripsTargetsAndWorkflows() {
        val targets = listOf(
            TaughtTarget(id = "t1", name = "Attack", description = "Bottom right sword", normX = 880, normY = 850)
        )
        val decodedTargets = KnowledgeJsonCodec.decodeTargets(KnowledgeJsonCodec.encodeTargets(targets))
        assertEquals(1, decodedTargets.size)
        assertEquals("Attack", decodedTargets[0].name)
        assertEquals(880, decodedTargets[0].normX)

        val workflows = listOf(
            TaughtWorkflow(
                id = "w1",
                name = "Upgrade Hero",
                description = "Opens hero menu and taps upgrade",
                steps = listOf(
                    WorkflowStep(type = WorkflowStepType.TAP, normX = 200, normY = 900, delayAfterMs = 400),
                    WorkflowStep(type = WorkflowStepType.SWIPE, normX = 500, normY = 800, endNormX = 500, endNormY = 300),
                    WorkflowStep(type = WorkflowStepType.WAIT, durationMs = 1000)
                )
            )
        )
        val decodedWorkflows = KnowledgeJsonCodec.decodeWorkflows(KnowledgeJsonCodec.encodeWorkflows(workflows))
        assertEquals(1, decodedWorkflows.size)
        assertEquals("Upgrade Hero", decodedWorkflows[0].name)
        assertEquals(3, decodedWorkflows[0].steps.size)
        assertEquals(WorkflowStepType.SWIPE, decodedWorkflows[0].steps[1].type)
    }
}
