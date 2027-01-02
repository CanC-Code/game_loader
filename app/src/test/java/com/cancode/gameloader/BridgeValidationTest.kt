package com.cancode.gameloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeValidationTest {
    @Test fun nanAndInfFallBackToDefault() {
        assertEquals(62f, bridgeFiniteF(Double.NaN, 62f, 40f, 90f), 0f)
        assertEquals(62f, bridgeFiniteF(Double.POSITIVE_INFINITY, 62f, 40f, 90f), 0f)
        assertEquals(62f, bridgeFiniteF(Double.NEGATIVE_INFINITY, 62f, 40f, 90f), 0f)
    }
    @Test fun finiteValuesClampToRange() {
        assertEquals(90f, bridgeFiniteF(1e9, 62f, 40f, 90f), 0f)
        assertEquals(40f, bridgeFiniteF(-1e9, 62f, 40f, 90f), 0f)
        assertEquals(1f, bridgeFiniteF(7.5, 1f, 0f, 1f), 0f)
    }
    @Test fun inRangeValuesPassThrough() {
        assertEquals(0.016f, bridgeFiniteF(0.016, 0.016f, 0f, 0.2f), 1e-6f)
        assertEquals(999f, bridgeFiniteF(999.0, 999f, -10000f, 10000f), 0f)
    }
    @Test fun sqlStatementsAreBounded() {
        assertEquals(true, bridgeSqlOk("SELECT 1", 0))
        assertEquals(true, bridgeSqlOk("INSERT INTO t VALUES (?)", 1))
        assertEquals(false, bridgeSqlOk("", 0))
        assertEquals(false, bridgeSqlOk("   ", 0))
        assertEquals(false, bridgeSqlOk("x".repeat(4097), 0))
        assertEquals(false, bridgeSqlOk("SELECT 1", 33))
        assertEquals(false, bridgeSqlOk("SELECT 1", -1))
    }
    @Test fun sqlArgsAreCapped() {
        assertEquals(512, bridgeSqlArg("x".repeat(600)).length)
        assertEquals("abc", bridgeSqlArg("abc"))
    }
    @Test fun kvEntriesAreBounded() {
        assertEquals(true, bridgeKvOk("save", 100, true, 0))
        assertEquals(true, bridgeKvOk("save", 1_000_000, false, 512))
        assertEquals(false, bridgeKvOk("", 1, true, 0))
        assertEquals(false, bridgeKvOk("k".repeat(129), 1, true, 0))
        assertEquals(false, bridgeKvOk("save", 1_000_001, false, 1))
        assertEquals(false, bridgeKvOk("new", 1, true, 512))
    }
    @Test fun streamRequestsAreBounded() {
        assertEquals(true, bridgeStreamOk("stream_dynamics", 16))
        assertEquals(true, bridgeStreamOk("s", 65_536))
        assertEquals(false, bridgeStreamOk("", 0))
        assertEquals(false, bridgeStreamOk("s".repeat(65), 0))
        assertEquals(false, bridgeStreamOk("s", 65_537))
        assertEquals(false, bridgeStreamOk("s", -1))
    }
    @Test fun luaLinesForwardAsProduced() {
        val sink = java.io.ByteArrayOutputStream()
        val chunks = mutableListOf<String>()
        val fwd = LuaLineForwarder(sink) { chunks.add(it) }
        fwd.write("{\"a\":1}\npart".toByteArray())
        assertEquals(listOf("{\"a\":1}\n"), chunks)
        fwd.write("ial\n".toByteArray())
        fwd.write("tail".toByteArray())
        fwd.flushPending()
        assertEquals(listOf("{\"a\":1}\n", "partial\n", "tail"), chunks)
        assertEquals("{\"a\":1}\npartial\ntail", sink.toString("UTF-8"))
    }
    @Test fun cStdinGuardMacroOnlyWhenQueued() {
        assertEquals("int main(){}", cStdinSource("int main(){}", ""))
        assertEquals("#define __STDIN_QUEUED 1\nint main(){}",
            cStdinSource("int main(){}", "seed=7\n"))
    }
    @Test fun rustFnsAreAllowlisted() {
        assertEquals(true, bridgeRustOk("version", 0))
        assertEquals(true, bridgeRustOk("bomb_damage", 2))
        assertEquals(true, bridgeRustOk("landing_grade", 2))
        assertEquals(false, bridgeRustOk("bomb_damage", 3))
        assertEquals(false, bridgeRustOk("bomb_damage", -1))
        assertEquals(false, bridgeRustOk("", 0))
        assertEquals(false, bridgeRustOk("gl_bomb_damage", 2))
        assertEquals(false, bridgeRustOk("x".repeat(500), 0))
    }
    @Test fun glFpsHonoursStoredCap() {
        assertEquals(60, bridgeGlFps(60, 0))       // uncapped: request stands
        assertEquals(120, bridgeGlFps(120, 0))     // high-refresh request
        assertEquals(0, bridgeGlFps(0, 0))         // both uncapped
        assertEquals(30, bridgeGlFps(60, 30))      // cap below request wins
        assertEquals(30, bridgeGlFps(0, 30))       // uncapped request capped
        assertEquals(90, bridgeGlFps(90, 120))     // request under cap stands
        assertEquals(240, bridgeGlFps(9999, 0))    // request clamped
        assertEquals(240, bridgeGlFps(0, 9999))    // cap clamped
        assertEquals(0, bridgeGlFps(-5, -5))       // negatives -> uncapped
    }
    @Test fun storedFpsCapDefaultsTo60NotUncapped() {
        assertEquals(60, bridgeStoredFpsCap(false, 0))    // unset -> 60
        assertEquals(60, bridgeStoredFpsCap(false, 120))  // unset ignores value
        assertEquals(0, bridgeStoredFpsCap(true, 0))      // explicit uncapped
        assertEquals(120, bridgeStoredFpsCap(true, 120))
        assertEquals(240, bridgeStoredFpsCap(true, 9999)) // clamped
        assertEquals(0, bridgeStoredFpsCap(true, -5))
    }
    @Test fun textIsCapped() {
        assertEquals("abc", bridgeCapText("abcdef", 3))
        assertEquals("ab", bridgeCapText("ab", 3))
    }
    @Test fun streamEmitterForwardsChunksInOrder() {
        val got = mutableListOf<String>()
        val e = BridgeStreamEmitter { got.add(it) }
        e.emit("{\"id\":\"c_elements\"}\n")
        e.emit("tail")
        assertEquals(listOf("{\"id\":\"c_elements\"}\n", "tail"), got)
    }
    @Test fun legacyHudButtonsUniqueAndPortraitOverlapFree() {
        // Compat shim layout (pre-5.34 cartridges) keeps its geometry.
        val btns = legacyHudButtons()
        val names = btns.map { it.id }
        assertEquals(names.size, names.toSet().size)
        assertTrue("pause" in names)
        assertTrue("rollL" in names && "rollR" in names && "dodge" in names)
        assertTrue("stress" in names && "fleet" in names && "bench" in names)
        for ((w, h) in listOf(720f to 1600f, 1080f to 2400f)) {
            val m = minOf(w, h)
            for (i in btns.indices) for (j in i + 1 until btns.size) {
                val a = btns[i]; val b = btns[j]
                val d = kotlin.math.hypot((a.fx - b.fx) * w, (a.fy - b.fy) * h)
                assertTrue("${a.id}/${b.id} overlap at ${w}x$h", d >= (a.fr + b.fr) * m)
            }
        }
        // Legacy context rules now live in declared show/hide sets.
        val byId = btns.associateBy { it.id }
        assertEquals(false, hudBtnVisible(byId["stress"]!!, "descent", false))
        assertEquals(true, hudBtnVisible(byId["stress"]!!, "space", false))
        assertEquals(false, hudBtnVisible(byId["stress"]!!, "space", true))
        assertEquals(false, hudBtnVisible(byId["bomb"]!!, "landed", false))
        assertEquals(true, hudBtnVisible(byId["bomb"]!!, "descent", false))
        assertEquals(false, hudBtnVisible(byId["wing"]!!, "space", false))
    }
    @Test fun genericHudVisibilityIsCartridgeDeclared() {
        val b = HudBtn("jump", "JUMP", 0.5f, 0.5f, 0.05f, 0,
            show = setOf("air"), hideOnPanel = true)
        assertEquals(true, hudBtnVisible(b, "air", false))
        assertEquals(false, hudBtnVisible(b, "ground", false))
        assertEquals(false, hudBtnVisible(b, "air", true))
        assertEquals("abc_1", bridgeHudId("a b!c_1"))
    }
    @Test fun legacyInstanceMaterialMapsTintCodes() {
        assertEquals(3f, legacyInstanceMaterial(9f)[3], 0f) // cloud kind
        assertEquals(0.5f, legacyInstanceMaterial(9f)[4], 0f)
        assertEquals(4f, legacyInstanceMaterial(10f)[3], 0f) // planet kind
        assertEquals(1f, legacyInstanceMaterial(8f)[3], 0f) // terrain kind
        assertEquals(2f, legacyInstanceMaterial(3f)[3], 0f) // emissive
        assertEquals(0f, legacyInstanceMaterial(0f)[3], 0f)
    }
    @Test fun rustGenericAndLegacyNamesAllowed() {
        assertEquals(true, bridgeRustOk("falloff_curve", 2))
        assertEquals(true, bridgeRustOk("bomb_damage", 2))
        assertEquals(true, bridgeRustOk("grade_curve", 2))
        assertEquals(false, bridgeRustOk("rm_rf", 1))
        assertEquals(false, bridgeRustOk("falloff_curve", 3))
    }
    @Test fun panelTapLineHitTest() {
        assertEquals(0, panelTapLine(47f, 8))    // title area: no line
        assertEquals(1, panelTapLine(48f, 8))    // first line top
        assertEquals(1, panelTapLine(87f, 8))
        assertEquals(2, panelTapLine(88f, 8))
        assertEquals(8, panelTapLine(48f + 7 * 40f, 8))
        assertEquals(0, panelTapLine(48f + 8 * 40f, 8)) // below panel
        assertEquals(0, panelTapLine(100f, 0))   // no panel
    }
}
