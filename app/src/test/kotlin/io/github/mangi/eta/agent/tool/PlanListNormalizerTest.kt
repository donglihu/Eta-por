package io.github.mangi.eta.agent.tool

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 清单归一：步数封顶、去重、状态归一，且丢弃量必须回告（不能静默截断）。 */
class PlanListNormalizerTest {

    private fun steps(count: Int): JSONArray = JSONArray().also { array ->
        repeat(count) { index ->
            array.put(JSONObject().put("text", "步骤 $index").put("status", "pending"))
        }
    }

    @Test
    fun planStepsAreCappedAtFortyWithTruncationNotice() {
        val result = PlanListNormalizer.normalize(
            array = steps(55),
            maxItems = PlanModePolicy.MAX_PLAN_STEPS,
            maxTextChars = 300,
            textKeys = listOf("text", "step"),
        )
        assertEquals(40, PlanModePolicy.MAX_PLAN_STEPS)
        assertEquals(40, result.items.length())
        assertEquals(55, result.submitted)
        assertEquals(15, result.truncated)
        assertTrue(result.notice!!.contains("截断 15 条"))
    }

    @Test
    fun duplicateStepsAreMergedAndDoneStatusWins() {
        val array = JSONArray()
            .put(JSONObject().put("text", "写报告").put("status", "pending"))
            .put(JSONObject().put("text", " 写报告 ").put("status", "done"))
            .put(JSONObject().put("text", "发邮件").put("status", "not_done"))
        val result = PlanListNormalizer.normalize(array, 40, 300, listOf("text", "step"))
        assertEquals(2, result.items.length())
        assertEquals(1, result.duplicatesDropped)
        assertEquals(PlanStepStatus.DONE, result.items.getJSONObject(0).getString("status"))
        // not_done 不能被 contains 误判成 done。
        assertEquals(PlanStepStatus.PENDING, result.items.getJSONObject(1).getString("status"))
        assertTrue(result.notice!!.contains("重复"))
    }

    @Test
    fun criteriaDedupeAndCapUseSamePath() {
        val array = JSONArray().also { criteria ->
            repeat(35) { index ->
                criteria.put(JSONObject().put("text", "判据 $index").put("status", "blocked"))
            }
            criteria.put(JSONObject().put("text", "判据 0").put("status", "done"))
        }
        val result = PlanListNormalizer.normalize(
            array = array,
            maxItems = GoalModePolicy.MAX_GOAL_CRITERIA,
            maxTextChars = GoalModePolicy.MAX_GOAL_CRITERION_CHARS,
            textKeys = listOf("text", "criterion"),
        )
        assertEquals(GoalModePolicy.MAX_GOAL_CRITERIA, result.items.length())
        assertEquals(1, result.duplicatesDropped)
        assertEquals(5, result.truncated)
        assertEquals(PlanStepStatus.DONE, result.items.getJSONObject(0).getString("status"))
    }

    @Test
    fun cleanListHasNoNoticeAndBlankItemsAreIgnored() {
        val array = JSONArray()
            .put(JSONObject().put("text", "  ").put("status", "pending"))
            .put(JSONObject().put("step", "唯一一步").put("status", "skipped"))
        val result = PlanListNormalizer.normalize(array, 40, 300, listOf("text", "step"))
        assertEquals(1, result.items.length())
        assertEquals(1, result.submitted)
        assertEquals(PlanStepStatus.SKIPPED, result.items.getJSONObject(0).getString("status"))
        assertNull(result.notice)
    }

    @Test
    fun nullArrayNormalizesToEmpty() {
        val result = PlanListNormalizer.normalize(null, 40, 300, listOf("text"))
        assertEquals(0, result.items.length())
        assertNull(result.notice)
    }
}
