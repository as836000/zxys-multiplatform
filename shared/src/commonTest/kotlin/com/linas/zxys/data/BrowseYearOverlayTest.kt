package com.linas.zxys.data

import com.linas.zxys.ui.VodModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Lin 2026-12-24：分类+年份双状态叠加筛选。 */
class BrowseYearOverlayTest {

    @Test
    fun paramsOverlay() {
        val p = VodClient.browseParams("2", 1, "2026")
        assertEquals("2", p["t"])
        assertEquals("2026", p["year"])
        assertEquals("1", p["pg"])
    }

    @Test
    fun paramsNoYear() {
        val p = VodClient.browseParams("2", 3)
        assertFalse(p.containsKey("year"))
        assertEquals("3", p["pg"])
    }

    @Test
    fun paramsYearOnly() {
        val p = VodClient.browseParams("", 1, "2025")
        assertFalse(p.containsKey("t"))
        assertEquals("2025", p["year"])
    }

    @Test
    fun yearOfTypeId() {
        assertEquals("2026", VodModel.yearOfTypeId("12026"))
        assertEquals("", VodModel.yearOfTypeId("2"))
        assertEquals("", VodModel.yearOfTypeId(""))
        assertEquals("", VodModel.yearOfTypeId("abc"))
    }
}
