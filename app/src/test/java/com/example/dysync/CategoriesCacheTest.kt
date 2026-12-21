package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CategoriesCacheTest {

    @Test
    fun encodeDecodeRoundTrip() {
        val result = CategoriesResult(
            items = listOf(StyleCategory("舞蹈", 12345), StyleCategory("美食", 678)),
            total = 55988,
            categorized = 47280
        )
        val decoded = CategoriesCacheCodec.decode(
            CategoriesCacheCodec.encode(result, savedAtMs = 1_700_000_000_000L)
        )
        assertEquals(result, decoded)
    }

    @Test
    fun decodeRejectsBlankAndBroken() {
        assertNull(CategoriesCacheCodec.decode(null))
        assertNull(CategoriesCacheCodec.decode(""))
        assertNull(CategoriesCacheCodec.decode("not json"))
        assertNull(CategoriesCacheCodec.decode("""{"v":99,"items":[{"name":"舞蹈","count":1}]}"""))
        assertNull(CategoriesCacheCodec.decode("""{"v":1,"items":[]}"""))
        assertNull(CategoriesCacheCodec.decode("""{"v":1}"""))
    }

    @Test
    fun decodeFiltersBlankNamesAndClampsCounts() {
        val decoded = CategoriesCacheCodec.decode(
            """{"v":1,"total":-5,"categorized":10,"items":[
                {"name":" 舞蹈 ","count":3},
                {"name":"","count":9},
                {"name":"美食","count":-2}
            ]}"""
        )
        assertEquals(
            CategoriesResult(
                items = listOf(StyleCategory("舞蹈", 3), StyleCategory("美食", 0)),
                total = 0,
                categorized = 10
            ),
            decoded
        )
    }
}
