package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Safety regression: level replacement is a proposal, never an exchange mutation. */
class WilliamsFractalReanchorTest {
    private val now=1_800_000_000_000L
    private fun pending(side:String, price:Double) = JSONObject()
        .put("intent_role","ENTRY").put("kind","STOP").put("campaign_status","ENTRY_PENDING")
        .put("order_status","NEW").put("exchange_status","NEW")
        .put("direction",side).put("strategy_profile",williamsTc2Profile)
        .put("signal_type",if(side=="LONG") "FRACTAL" else "SHORT_FRACTAL")
        .put("signal_id","old").put("signal_bar_time_ms",now-9_000_000L)
        .put("setup_context",JSONObject().put("fractal_center_time_ms",now-16_200_000L).toString())
        .put("entry_price",price.toString()).put("client_id","old-client")
    private fun signal(side:String,trigger:Double,stop:Double)=JSONObject()
        .put("signal_id","new-h1-fractal").put("type",if(side=="LONG") "FRACTAL" else "SHORT_FRACTAL")
        .put("role","ENTRY").put("strategy_profile",williamsTc2Profile)
        .put("execution_semantics","STOP_ENTRY")
        .put("signal_bar_time_ms",now-4_000_000L)
        .put("formation_at_ms",now-11_200_000L)
        .put("trigger_price",trigger).put("protective_price",stop)
    private fun find(p:JSONObject,s:JSONObject,mark:Double)=
        confirmedBetterFractal(p,JSONArray().put(s),mark,0.1,now)

    @Test fun lowerConfirmedLongFractalCanSupersedeHigherUnfilledLongEntry() {
        val result=find(pending("LONG",105.0),signal("LONG",101.0,96.0),98.0)
        assertEquals("new-h1-fractal",requireNotNull(result).getString("signal_id"))
        assertEquals(101.0,result.getDouble("trigger_price"),0.0)
    }
    @Test fun higherConfirmedShortFractalCanSupersedeLowerUnfilledShortEntry() {
        assertNotNull(find(pending("SHORT",95.0),signal("SHORT",97.0,105.0),100.0))
    }
    @Test fun newerCrossedLevelRevokesOldStopButNeverGrantsReentry() {
        // A mark below the new SHORT (or above the new LONG) means the
        // trigger has already happened. Return a CANCEL candidate for the old
        // order; the independent raw-H1 consumption gate refuses late reentry.
        assertNull(find(pending("LONG",105.0),signal("LONG",106.0,96.0),98.0))
        val longCrossed=find(pending("LONG",105.0),signal("LONG",97.0,96.0),98.0)
        assertTrue(requireNotNull(longCrossed).getBoolean("new_trigger_already_crossed_at_quote"))
        assertNull(find(pending("SHORT",95.0),signal("SHORT",94.0,105.0),100.0))
        val shortCrossed=find(pending("SHORT",95.0),signal("SHORT",101.0,105.0),100.0)
        assertTrue(requireNotNull(shortCrossed).getBoolean("new_trigger_already_crossed_at_quote"))
        assertFalse(requireNotNull(find(pending("SHORT",95.0),signal("SHORT",97.0,105.0),100.0))
            .getBoolean("new_trigger_already_crossed_at_quote"))
    }

    @Test fun bnbDiag13AlwaysPrefersNewConfirmedWm3NotOld67053() {
        val t=1_794_461_023_512L
        val signals=JSONArray()
            .put(JSONObject().put("signal_id","BNB_OLD_670_53")
                .put("type","SHORT_FRACTAL").put("strategy_profile",williamsTc2Profile)
                .put("role","ENTRY").put("execution_semantics","STOP_ENTRY")
                .put("signal_bar_time_ms",1_794_337_200_000L)
                .put("formation_at_ms",1_794_330_000_000L)
                .put("trigger_price",670.53).put("protective_price",690.69))
            .put(JSONObject().put("signal_id","BNB_NEW_677_80")
                .put("type","SHORT_FRACTAL").put("strategy_profile",williamsTc2Profile)
                .put("role","ENTRY").put("execution_semantics","STOP_ENTRY")
                .put("signal_bar_time_ms",1_794_445_200_000L)
                .put("formation_at_ms",1_794_438_000_000L)
                .put("trigger_price",677.80).put("protective_price",688.04))
        assertEquals("BNB_NEW_677_80",latestConfirmedTc2FractalId("SHORT",
            1_794_337_200_000L,signals,t))
        assertNull(latestConfirmedTc2FractalId("LONG",1_794_337_200_000L,signals,t))
        assertNull(latestConfirmedTc2FractalId("SHORT",1_794_337_200_000L,
            JSONArray().put(signals.getJSONObject(0)),t))
    }

    @Test fun newerFractalMustBeKnownFromClosedRightHandBarsAndCorrectSource() {
        val source=signal("SHORT",97.0,105.0)
        val arr=JSONArray().put(source)
        val base=now-9_000_000L
        assertEquals("new-h1-fractal",latestConfirmedTc2FractalId("SHORT",base,arr,now))
        assertNull(latestConfirmedTc2FractalId("SHORT",base,arr,now-1_000_000L))
        assertNull(latestConfirmedTc2FractalId("SHORT",base,
            JSONArray().put(JSONObject(source.toString()).put("strategy_profile",williamsCourseProfile)),now))
        assertNull(latestConfirmedTc2FractalId("SHORT",base,
            JSONArray().put(JSONObject(source.toString()).put("protective_price",91.0)),now))
        assertNull(latestConfirmedTc2FractalId("SHORT",base,
            JSONArray().put(JSONObject(source.toString()).put("formation_at_ms",now+1L)),now))
    }
    @Test fun incompleteOrLookAheadFractalNeverPasses() {
        val unconfirmed=signal("LONG",101.0,96.0).put("signal_bar_time_ms",now-500L)
        assertNull(find(pending("LONG",105.0),unconfirmed,98.0))
        val noFractalCenter=signal("LONG",101.0,96.0).put("formation_at_ms",now-500L)
        assertNull(find(pending("LONG",105.0),noFractalCenter,98.0))
        val expired=signal("LONG",101.0,96.0).put("signal_bar_time_ms",now-20_000_000L)
        assertNull(find(pending("LONG",105.0),expired,98.0))
    }
    @Test fun aLaterConfirmationOfAnOlderPivotCannotReplaceTheEntry() {
        val earlierPivot=signal("LONG",101.0,96.0)
            .put("formation_at_ms",now-17_000_000L)
        assertNull(find(pending("LONG",105.0),earlierPivot,98.0))
        assertNull(find(pending("LONG",105.0).put("signal_type","REVERSAL"),
            signal("LONG",101.0,96.0),98.0))
    }
    @Test fun missingOldSourceOrLaterConfirmationOfEarlierExtendedPivotRetainsRestingOrder() {
        for (side in listOf("LONG","SHORT")) {
            val long=side=="LONG"
            val p=pending(side,if(long)105.0 else 95.0)
            val s=signal(side,if(long)101.0 else 97.0,if(long)96.0 else 105.0)
            val mark=if(long)98.0 else 100.0
            assertNotNull(find(p,s,mark))
            assertNull(find(JSONObject(p.toString()).apply { remove("setup_context") },s,mark))
            assertNull(find(JSONObject(p.toString()).put("setup_context",JSONObject().put("fractal_center_time_ms",(now-16_200_000L).toString()).toString()),s,mark))
            assertNull(find(p,JSONObject(s.toString()).put("formation_at_ms",now-18_400_000L),mark))
            assertNull(find(p,JSONObject(s.toString()).put("formation_at_ms",now-7_600_000L),mark))
        }
    }

    @Test fun missingConfirmationOrWrongSourceOrSideNeverPasses() {
        assertNull(find(pending("LONG",105.0),signal("LONG",101.0,96.0).put("strategy_profile",williamsNtdProfile),98.0))
        assertNull(find(pending("LONG",105.0),signal("SHORT",101.0,110.0),98.0))
        assertNull(find(pending("LONG",105.0),signal("LONG",101.0,110.0),98.0))
        assertNull(find(pending("LONG",105.0),signal("LONG",101.0,96.0).put("signal_id","old"),98.0))
    }
    @Test fun ambiguousOrFilledOrdersCannotBeRepriced() {
        for (status in listOf("SUBMISSION_UNKNOWN","CANCEL_SUBMISSION_UNKNOWN","PARTIALLY_FILLED","TRIGGERED","FILLED")) {
            assertNull(status,find(pending("LONG",105.0).put("order_status",status)
                .put("exchange_status",status),signal("LONG",101.0,96.0),98.0))
        }
        assertNull(find(pending("LONG",105.0).put("kind","MARKET"),signal("LONG",101.0,96.0),98.0))
        assertNull(find(pending("LONG",105.0).put("campaign_status","OPEN_PROTECTED"),signal("LONG",101.0,96.0),98.0))
        assertNull(find(pending("LONG",105.0).put("intent_role","ADD_ON"),signal("LONG",101.0,96.0),98.0))
    }

    private fun reanchorHistory(nowMs:Long,signalAt:Long, invalidation:Boolean=false,triggered:Boolean=false):List<WilliamsWaveBar> {
        val last=nowMs/WILLIAMS_H1_MS*WILLIAMS_H1_MS-WILLIAMS_H1_MS
        return (0 until 60).map { index ->
            val t=last-(59-index)*WILLIAMS_H1_MS
            val afterSignal=t>=signalAt+WILLIAMS_H1_MS
            WilliamsWaveBar(
                t,100.0,
                if(triggered && afterSignal && index==55) 106.0 else 100.1,
                if(invalidation && afterSignal && index==55) 94.0 else 99.9,
                100.0,1.0
            )
        }
    }

    @Test fun validTc2ReanchorTargetDoesNotExpireAfterFiveHours() {
        val last=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS-WILLIAMS_H1_MS
        val signalAt=last-8*WILLIAMS_H1_MS
        val history=reanchorHistory(now,signalAt)
        assertNull(tc2ReanchorTargetRetirementReason(
            "LONG","locked-wm3",signalAt,105.0,95.0,history,now
        ))
    }

    @Test fun plannedStopTouchAloneDoesNotRetireUnfilledWm3ReanchorTarget() {
        val last=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS-WILLIAMS_H1_MS
        val signalAt=last-8*WILLIAMS_H1_MS
        val history=reanchorHistory(now,signalAt,invalidation=true)
        assertNull(tc2ReanchorTargetRetirementReason(
            "LONG","locked-wm3",signalAt,105.0,95.0,history,now
        ))
    }

    @Test fun consumedReanchorTriggerIsRetiredAndCannotBeReused() {
        val last=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS-WILLIAMS_H1_MS
        val signalAt=last-8*WILLIAMS_H1_MS
        val history=reanchorHistory(now,signalAt,triggered=true)
        assertEquals("REANCHOR_TARGET_TRIGGER_ALREADY_CONSUMED",
            tc2ReanchorTargetRetirementReason(
                "LONG","locked-wm3",signalAt,105.0,95.0,history,now
            ))
    }

    @Test fun newerConfirmedWm3SupersedesOldReanchorTarget() {
        assertEquals("REANCHOR_TARGET_SUPERSEDED_BY_NEWER_CONFIRMED_WM3",
            tc2ReanchorTargetRetirementReason(
                "LONG","old-wm3",now-8*WILLIAMS_H1_MS,105.0,95.0,
                emptyList(),now,"new-wm3"
            ))
    }

    @Test fun unverifiedHistoryNeverRetiresReanchorTarget() {
        assertNull(tc2ReanchorTargetRetirementReason(
            "LONG","locked-wm3",now-8*WILLIAMS_H1_MS,105.0,95.0,
            emptyList(),now
        ))
    }

    @Test fun replacementRequiresActionableNewLevelAndUncrossedOldLevelBeforeCancel() {
        val gateNow=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS+1000L
        val last=gateNow/WILLIAMS_H1_MS*WILLIAMS_H1_MS-WILLIAMS_H1_MS
        val bars=(0 until 60).map { i ->
            WilliamsWaveBar(last-(59-i)*WILLIAMS_H1_MS,100.0,100.1,99.9,100.0,1.0)
        }
        val current=WilliamsWaveBar(last+WILLIAMS_H1_MS,100.0,100.1,99.9,100.0,1.0)
        val recent=listOf(bars.last(),current)
        for(side in listOf("LONG","SHORT")) {
            val long=side=="LONG"
            val old=pending(side,if(long) 110.0 else 90.0)
                .put("signal_bar_time_ms",last-5*WILLIAMS_H1_MS)
            val candidate=signal(side,if(long) 105.0 else 95.0,if(long) 90.0 else 110.0)
                .put("signal_bar_time_ms",last-2*WILLIAMS_H1_MS)
            assertNull(tc2ReanchorMarketBlocker(old,candidate,100.0,bars,recent,0.1,gateNow))
            assertEquals("REANCHOR_NEW_LEVEL_NOT_ACTIONABLE",
                tc2ReanchorMarketBlocker(old,candidate,if(long) 106.0 else 94.0,bars,recent,0.1,gateNow))
            assertEquals("REANCHOR_OLD_ORDER_TRIGGER_CROSSED_RECONCILE",
                tc2ReanchorMarketBlocker(old,candidate,if(long) 111.0 else 89.0,bars,recent,0.1,gateNow))
            assertNotNull(tc2ReanchorMarketBlocker(old,candidate,100.0,bars,emptyList(),0.1,gateNow))
            assertNotNull(tc2ReanchorMarketBlocker(old,candidate,100.0,bars.drop(1).filterIndexed { i,_ -> i!=10 },recent,0.1,gateNow))
        }
    }
}
